/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.regulator;

import io.airlift.slice.Slice;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.regulator.Dfa.DfaInstance.Kind.FIRST_MATCH;
import static io.airlift.regulator.Dfa.DfaInstance.Kind.LONGEST_MATCH;
import static io.airlift.regulator.Dfa.DfaInstance.Kind.MANY_MATCH;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.EXCLUSIVE_ADMISSION;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.EXCLUSIVE_TEARDOWN;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.SELF_LOOP_ARRAY_GROWTH;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.STATE_CACHE_INSERTION;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.STATE_DATA_ARRAY_GROWTH;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.STATE_REFERENCE_ARRAY_GROWTH;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.STATE_REFERENCE_ROW_ALLOCATION;
import static io.airlift.regulator.Dfa.DfaInstance.TestingFailurePoint.TRANSITION_ARRAY_GROWTH;
import static io.airlift.regulator.TestDfaCountMatches.stateExplosionInput;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestDfaFailureRecovery
{
    // `(?i)` keeps the pattern off the fixed-width matcher, which would answer it without the DFA.
    private static final String STATE_GROWTH = "(?i)[a-q][^u-z]{80}x";
    // The budget of the state-growth cases, unless a case needs a smaller one.
    private static final long STATE_GROWTH_MAX_MEMORY = 4L << 20;

    @Test
    public void testFailedExclusiveAdmissionReleasesCacheMutationLock()
            throws Exception
    {
        Fixture fixture = simpleFixture();
        long cacheVersion = fixture.dfa().cacheVersion();
        fixture.dfa().failNextForTesting(EXCLUSIVE_ADMISSION);

        assertThatThrownBy(() -> fixture.dfa().beginSearch(true))
                .isInstanceOf(Error.class);

        assertThat(fixture.dfa().cacheVersion()).isEqualTo(cacheVersion);
        assertThat(fixture.dfa().cacheMutationLockedForTesting()).isFalse();
        assertReusable(fixture);
    }

    @Test
    public void testFailedExclusiveTeardownReleasesCacheMutationLock()
            throws Exception
    {
        Fixture fixture = simpleFixture();
        long cacheVersion = fixture.dfa().cacheVersion();
        fixture.dfa().beginSearch(true);
        fixture.dfa().failNextForTesting(EXCLUSIVE_TEARDOWN);

        assertThatThrownBy(() -> fixture.dfa().endSearch(true))
                .isInstanceOf(Error.class);

        assertThat(fixture.dfa().cacheVersion()).isEqualTo(cacheVersion + 1);
        assertThat(fixture.dfa().cacheMutationLockedForTesting()).isFalse();
        assertReusable(fixture);
    }

    @Test
    public void testExclusiveVersionAdvancesOnlyAfterAdmission()
    {
        Fixture fixture = simpleFixture();
        long initialVersion = fixture.dfa().cacheVersion();

        fixture.dfa().beginSearch(true);
        fixture.dfa().cancelExclusiveSearch();
        assertThat(fixture.dfa().cacheVersion()).isEqualTo(initialVersion);

        fixture.dfa().beginSearch(true);
        fixture.dfa().endSearch(true);
        assertThat(fixture.dfa().cacheVersion()).isEqualTo(initialVersion + 1);
        assertThat(fixture.dfa().cacheMutationLockedForTesting()).isFalse();
    }

    @Test
    public void testFailedStateArrayGrowthIsAtomic()
            throws Exception
    {
        for (Dfa.DfaInstance.TestingFailurePoint failurePoint : new Dfa.DfaInstance.TestingFailurePoint[] {
                TRANSITION_ARRAY_GROWTH,
                STATE_DATA_ARRAY_GROWTH,
                STATE_REFERENCE_ARRAY_GROWTH,
                SELF_LOOP_ARRAY_GROWTH,
        }) {
            assertStateAllocationFailureIsAtomic(failurePoint, STATE_GROWTH_MAX_MEMORY, false);
        }

        // This budget funds fewer rows than doubling the tables would add. The failure strikes the
        // growth from the starting capacity, and the retried find leaves tables grown past that
        // capacity but short of twice it.
        assertStateAllocationFailureIsAtomic(TRANSITION_ARRAY_GROWTH, 400_000, true);
    }

    @Test
    public void testFailedStateReferenceRowAllocationIsAtomic()
            throws Exception
    {
        assertStateAllocationFailureIsAtomic(STATE_REFERENCE_ROW_ALLOCATION, STATE_GROWTH_MAX_MEMORY, false);
    }

    @Test
    public void testFailedStateCacheInsertionIsAtomic()
            throws Exception
    {
        assertStateAllocationFailureIsAtomic(STATE_CACHE_INSERTION, STATE_GROWTH_MAX_MEMORY, false);
        assertWarmCacheInsertionFailureIsAtomic();
    }

    // The failure strikes the first state allocation that reaches `failurePoint`, while the
    // tables are at their starting capacity. With `growthShortOfDoubling`, the tables the retried
    // find leaves are larger than that capacity but less than twice it.
    private static void assertStateAllocationFailureIsAtomic(Dfa.DfaInstance.TestingFailurePoint failurePoint, long maxMemory, boolean growthShortOfDoubling)
            throws Exception
    {
        Re2 pattern = Re2.compile(utf8Slice(STATE_GROWTH), Re2.Options.latin1().setMaxMemory(maxMemory));
        Slice input = wrappedBuffer(stateExplosionInput(16 * 1024));
        Dfa.DfaInstance dfa = pattern.forwardProgramForDiagnostics().getCachedDfa(FIRST_MATCH);
        int startingCapacity = dfa.cacheSnapshot().stateCapacity();
        dfa.failNextForTesting(failurePoint);

        assertThatThrownBy(() -> pattern.matcher(input).find())
                .as(failurePoint.name())
                .isInstanceOf(Error.class);

        assertThat(dfa.testingSnapshotBeforeFailure())
                .as(failurePoint.name())
                .isNotNull()
                .isEqualTo(dfa.failureAtomicitySnapshot());
        assertThat(dfa.testingSnapshotBeforeFailure().stateCapacity())
                .as("%s state capacity before the failure", failurePoint)
                .isEqualTo(startingCapacity);
        assertThat(dfa.cacheMutationLockedForTesting()).isFalse();

        assertCompletes(() -> assertThat(pattern.matcher(input).find()).isTrue());
        if (growthShortOfDoubling) {
            assertThat(dfa.cacheSnapshot().stateCapacity())
                    .as("%s state capacity after the retry", failurePoint)
                    .isBetween(startingCapacity + 1, 2 * startingCapacity - 1);
        }
        assertCompletes(dfa::resetCacheExternal);
    }

    private static void assertWarmCacheInsertionFailureIsAtomic()
            throws Exception
    {
        Re2 pattern = Re2.compile(utf8Slice(STATE_GROWTH), Re2.Options.latin1().setMaxMemory(STATE_GROWTH_MAX_MEMORY));
        Slice warmupInput = wrappedBuffer(stateExplosionInput(1_538));
        Slice input = wrappedBuffer(stateExplosionInput(16 * 1024));
        pattern.matcher(warmupInput).find();
        Dfa.DfaInstance dfa = pattern.forwardProgramForDiagnostics().getCachedDfa(FIRST_MATCH);
        Dfa.FailureAtomicitySnapshot warmed = dfa.failureAtomicitySnapshot();
        assertThat(warmed.cacheEntries()).isEqualTo((warmed.cacheTableCapacity() * 3) / 4);
        dfa.failNextForTesting(STATE_CACHE_INSERTION);

        assertThatThrownBy(() -> pattern.matcher(input).find())
                .isInstanceOf(Error.class);

        assertThat(dfa.testingSnapshotBeforeFailure())
                .isNotNull()
                .isEqualTo(dfa.failureAtomicitySnapshot());
        assertCompletes(() -> assertThat(pattern.matcher(input).find()).isTrue());
    }

    @Test
    public void testSingleStartStateFailureResetsAndRetriesEveryContext()
    {
        for (boolean latin1 : new boolean[] {false, true}) {
            for (boolean anchored : new boolean[] {true, false}) {
                assertContextRetries(latin1, false, anchored, utf8Slice("a"), 0, 1);
                assertContextRetries(latin1, false, anchored, utf8Slice("\na"), 1, 2);
                assertContextRetries(latin1, false, anchored, utf8Slice("xa"), 1, 2);
                assertContextRetries(latin1, false, anchored, utf8Slice(".a"), 1, 2);

                assertContextRetries(latin1, true, anchored, utf8Slice("a"), 0, 1);
                assertContextRetries(latin1, true, anchored, utf8Slice("a\n"), 0, 1);
                assertContextRetries(latin1, true, anchored, utf8Slice("ax"), 0, 1);
                assertContextRetries(latin1, true, anchored, utf8Slice("a."), 0, 1);
            }
        }
    }

    @Test
    public void testSecondStartStateFailureUsesGeneralFallback()
    {
        Prog program = compile("a", false, false);
        Dfa.DfaInstance dfa = program.getCachedDfa(FIRST_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(Dfa.search(program, utf8Slice("a"), true, Prog.MatchKind.FIRST_MATCH, true))
                .isEqualTo(Dfa.SEARCH_FAILED);
        assertDfaReusable(program, dfa, utf8Slice("a"));
    }

    @Test
    public void testSecondStartStateFailureUsesCountFallback()
    {
        Prog program = compile("[a-z]+", false, false);
        Dfa.DfaInstance dfa = program.getCachedDfa(FIRST_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(Dfa.countMatches(program, utf8Slice("abc"), Prog.MatchKind.FIRST_MATCH))
                .isEqualTo(Dfa.COUNT_UNSUPPORTED);
        assertDfaReusable(program, dfa, utf8Slice("abc"));
    }

    @Test
    public void testSecondStartStateFailureUsesInnerLiteralCountFallback()
    {
        // The count searches for the first hyphen, which lies far from the start. Its neighboring
        // digits pass the byte gates, but no prefix match ends at it, so no forward DFA runs. The
        // hyphen after 2ab1111 would make the reverse search read back to the first one, so the
        // search falls back, and both start-state failures reach the ordinary count. The inner
        // literal route passes that count's result through, and a start-state failure is not a
        // bail, so the count reports the DFA unsupported rather than bailed, and the next count
        // succeeds.
        Re2 pattern = Re2.compile(utf8Slice("[a-z0-9]{6}[0-9]-[0-9]+"));
        Slice input = utf8Slice(".".repeat(68) + "1111-2ab1111-12" + ".".repeat(100));
        Dfa.DfaInstance dfa = pattern.forwardProgramForDiagnostics().getCachedDfa(FIRST_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(pattern.countMatches(input)).isEqualTo(Dfa.COUNT_UNSUPPORTED);
        assertThat(pattern.countMatches(input)).isEqualTo(1);
    }

    @Test
    public void testSecondStartStateFailureUsesGroupZeroFallback()
    {
        // The optional suffix keeps the pattern off the class counter.
        Re2 pattern = Re2.compile(utf8Slice("[a-z]+0?"));
        Dfa.GroupZeroForwardCursor cursor = pattern.createGroupZeroForwardCursor();
        Dfa.DfaInstance dfa = pattern.forwardProgramForDiagnostics().getCachedDfa(FIRST_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(Dfa.searchGroupZeroForward(cursor, utf8Slice("abc"), 0, 3, 0))
                .isEqualTo(Dfa.SEARCH_FAILED);
        RegexpMatcher matcher = pattern.matcher(utf8Slice("abc"));
        assertThat(matcher.groupZeroForwardCursorEnabledForDiagnostics()).isTrue();
        dfa.failStateAllocationsForTesting(2);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.end()).isEqualTo(3);
    }

    @Test
    public void testSecondStartStateFailureUsesCandidateFallback()
    {
        Re2 pattern = Re2.compile(utf8Slice("a+z|b+"));
        Dfa.CandidateStartCursor cursor = pattern.createCandidateStartCursor();
        Slice input = utf8Slice("xxaaaz");
        cursor.reset(input.length());
        Dfa.DfaInstance dfa = pattern.forwardProgramForDiagnostics().getCachedDfa(FIRST_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(Dfa.searchCandidateBoundary(cursor, input, 0, input.length(), 0))
                .isEqualTo(Dfa.CANDIDATE_SEARCH_FALLBACK);
        assertThat(cursor.enabled()).isFalse();
        assertThat(pattern.matcher(input).find()).isTrue();
    }

    @Test
    public void testSecondStartStateFailureUsesManyMatchFallback()
    {
        Re2Set.Builder builder = Re2Set.builder(Re2.Options.defaults().setMaxMemory(16L << 20), Re2Set.MatchMode.FIND);
        builder.add(utf8Slice("a"));
        builder.add(utf8Slice("b"));
        Re2Set set = builder.build();
        Dfa.DfaInstance dfa = set.dfaForDiagnostics();
        dfa.failStateAllocationsForTesting(2);

        assertThatThrownBy(() -> set.matchesAny(utf8Slice("a")))
                .isInstanceOfSatisfying(RegexpMatchMemoryLimitException.class, exception ->
                        assertThat(exception.maxMemoryBytes()).isEqualTo(16L << 20));
        assertThat(dfa.cacheMutationLockedForTesting()).isFalse();
        assertThat(set.matchesAny(utf8Slice("a"))).isTrue();
    }

    @Test
    public void testSecondStartStateFailureUsesResultCollectingManyMatchFallback()
    {
        Re2Set.Builder builder = Re2Set.builder(Re2.Options.defaults(), Re2Set.MatchMode.FIND);
        builder.add(utf8Slice("a"));
        builder.add(utf8Slice("b"));
        Re2Set set = builder.build();
        Dfa.DfaInstance dfa = set.dfaForDiagnostics();
        dfa.failStateAllocationsForTesting(2);

        assertThatThrownBy(() -> set.matchingPatternIds(utf8Slice("ab")))
                .isInstanceOf(RegexpMatchMemoryLimitException.class);
        assertThat(dfa.cacheMutationLockedForTesting()).isFalse();
        assertThat(set.matchingPatternIds(utf8Slice("ab"))).containsExactlyInAnyOrder(0, 1);
    }

    @Test
    public void testResetWaitsForStartStateRetry()
            throws Exception
    {
        Prog program = compile("a", false, false);
        Dfa.DfaInstance dfa = program.getCachedDfa(FIRST_MATCH);
        Slice input = utf8Slice("a");
        CountDownLatch resetStarted = new CountDownLatch(1);
        FutureTask<Void> reset = new FutureTask<>(() -> {
            resetStarted.countDown();
            dfa.resetCacheExternal();
            return null;
        });
        dfa.beginSearch(true);
        try {
            Thread.ofPlatform().daemon().start(reset);
            assertThat(resetStarted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(reset.isDone()).isFalse();

            dfa.failStateAllocationsForTesting(1);
            Dfa.StateData start = dfa.analyzeStart(dfa.cacheTablesForTesting(), input, 0, input.length(), true, true);
            assertThat(start.offset()).isPositive();
            assertThat(reset.isDone()).isFalse();
        }
        finally {
            // Release before waiting for the reset worker, including on an assertion failure.
            dfa.endSearch(true);
        }
        reset.get(10, TimeUnit.SECONDS);

        assertThat(Dfa.search(program, input, true, Prog.MatchKind.FIRST_MATCH, true)).isEqualTo(1);
    }

    @Test
    public void testSecondStartStateFailureUsesTaggedAlternationFallback()
    {
        Re2 pattern = Re2.compile(utf8Slice(largeAlternation("a", "ab", ".")));
        Prog taggedProgram = pattern.taggedAlternationProgramForDiagnostics();
        Dfa.DfaInstance dfa = taggedProgram.cachedDfaIfPresent(MANY_MATCH);
        dfa.failStateAllocationsForTesting(2);

        assertThat(Dfa.searchManyFull(taggedProgram, utf8Slice("a"), 0, 1, 0, 1)).isEqualTo(-1);
        RegexpMatcher matcher = pattern.matcher(utf8Slice("a"));
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isZero();
        assertThat(matcher.end()).isEqualTo(1);
    }

    private static Fixture simpleFixture()
    {
        Prog program = Re2BenchmarkRunner.compileProg("a.*z");
        program.setDfaMemory(64L << 20);
        Slice input = utf8Slice("abcdez");
        Dfa.DfaInstance dfa = program.getCachedDfa(FIRST_MATCH);
        return new Fixture(program, dfa, input);
    }

    private static void assertReusable(Fixture fixture)
            throws Exception
    {
        assertCompletes(() -> assertThat(Dfa.search(
                fixture.program(),
                fixture.input(),
                false,
                Prog.MatchKind.FIRST_MATCH,
                true)).isEqualTo(fixture.input().length()));
        assertCompletes(fixture.dfa()::resetCacheExternal);
    }

    private static void assertCompletes(CheckedRunnable runnable)
            throws Exception
    {
        FutureTask<Void> task = new FutureTask<>(() -> {
            runnable.run();
            return null;
        });
        // A broken lock may ignore interruption. Do not wait indefinitely for executor cleanup.
        Thread.ofPlatform().daemon().start(task);
        try {
            task.get(10, TimeUnit.SECONDS);
        }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception exception) {
                throw exception;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
        finally {
            task.cancel(false);
        }
    }

    // A forward search finds the match end at 1, and a reverse one its start at 0.
    private static void assertContextRetries(boolean latin1, boolean reversed, boolean anchored, Slice context, int start, int end)
    {
        Prog program = compile("a", latin1, reversed);
        Dfa.DfaInstance dfa = program.getCachedDfa(reversed ? LONGEST_MATCH : FIRST_MATCH);
        dfa.failStateAllocationsForTesting(1);
        int resetCount = dfa.resetCount();

        Prog.MatchKind matchKind = reversed ? Prog.MatchKind.LONGEST_MATCH : Prog.MatchKind.FIRST_MATCH;
        assertThat(Dfa.search(program, context, 0, context.length(), start, end, anchored, matchKind, true))
                .isEqualTo(reversed ? 0 : 1);
        assertThat(dfa.resetCount()).isEqualTo(resetCount + 1);
    }

    private static void assertDfaReusable(Prog program, Dfa.DfaInstance dfa, Slice input)
    {
        assertThat(Dfa.search(program, input, true, Prog.MatchKind.FIRST_MATCH, true)).isPositive();
        dfa.resetCacheExternal();
        assertThat(Dfa.search(program, input, true, Prog.MatchKind.FIRST_MATCH, true)).isPositive();
    }

    private static Prog compile(String pattern, boolean latin1, boolean reversed)
    {
        int flags = Regexp.LIKE_PERL | (latin1 ? Regexp.LATIN1 : 0);
        ParseResult parsed = RegexpParser.parse(utf8Slice(pattern), flags);
        Prog program = Compiler.compile(parsed.regexp(), reversed, 0);
        program.setDfaMemory(64L << 20);
        return program;
    }

    private static String largeAlternation(String... leadingBranches)
    {
        return Stream.concat(
                        Arrays.stream(leadingBranches),
                        IntStream.range(0, 90).mapToObj(index -> "unreachable" + index + "z"))
                .map(branch -> "(" + branch + ")")
                .collect(joining("|"));
    }

    private record Fixture(Prog program, Dfa.DfaInstance dfa, Slice input) {}

    @FunctionalInterface
    private interface CheckedRunnable
    {
        void run()
                throws Exception;
    }
}
