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
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.airlift.regulator.Re2BenchmarkRunner.compileProg;
import static org.assertj.core.api.Assertions.assertThat;

public class TestCaptureWorkspacePool
{
    // Unicode word classes make a program whose first-match DFA does not fit its share, too large
    // for BitState, so findResult captures on the NFA with a workspace from the program's pool.
    private static final Slice NFA_PATTERN = Slices.utf8Slice("\\b(\\w{0,30})favicon(\\w{0,30})\\b");
    // No word run of at most 30 characters ends before the literal, so this does not match. It ends
    // with the first byte of a three-byte word character, where the DFA quits, so the NFA searches it.
    private static final Slice NFA_MISS = Slices.utf8Slice("x".repeat(40) + "favicon本").slice(0, 48);

    @Test
    public void testSearchesOneAfterAnotherReuseOneWorkspace()
            throws ReflectiveOperationException
    {
        RustRegexp pattern = RustRegexp.compile(NFA_PATTERN);
        Prog program = pattern.forwardProgramForDiagnostics();
        Slice hit = Slices.utf8Slice("GET /favicon.ico");
        assertThat(pattern.findResult(hit)).isNotNull();
        CaptureWorkspacePool pool = program.captureWorkspacePoolForDiagnostics();
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isOne();
        Nfa.Workspace pooled = pool.borrowNfaWorkspace();
        assertThat(nfaWorkspaceField("program").get(pooled)).isSameAs(program);

        // With the pooled workspace held out, the miss builds a workspace and gives it back.
        assertThat(pattern.findResult(NFA_MISS)).isNull();
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isOne();
        assertThat(pool.borrowNfaWorkspace()).isNotSameAs(pooled);

        // A search that matches and one that does not each take the pooled workspace and give it back.
        for (Slice text : List.of(hit, NFA_MISS)) {
            pool.giveBackNfaWorkspace(pooled);
            pattern.findResult(text);
            assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isOne();
            assertThat(pool.borrowNfaWorkspace()).isSameAs(pooled);
        }
    }

    @Test
    public void testSharedPatternCapturesOnNfaFromManyThreads()
            throws Exception
    {
        RustRegexp pattern = RustRegexp.compile(NFA_PATTERN);
        assertCapturesFromManyThreads(pattern, List.of(
                Slices.utf8Slice("GET /favicon.ico"),
                Slices.utf8Slice("YandexFavicons/1.0 (yandexfaviconbot)"),
                Slices.utf8Slice("Mozilla/5.0 " + "x".repeat(2_000) + " grand_faviconé_fetcher"),
                NFA_MISS));
        assertThat(pattern.forwardProgramForDiagnostics().captureWorkspacePoolForDiagnostics().pooledNfaWorkspaceCountForDiagnostics()).isPositive();
    }

    @Test
    public void testSharedPatternCapturesOnBitStateFromManyThreads()
            throws Exception
    {
        // A word run split in two is not one-pass, so findResult captures on BitState over the span
        // the DFAs find, with a workspace from the program's pool.
        Re2 pattern = Re2.compile(Slices.utf8Slice("(\\w+)(\\w*)@(\\w+)"));
        assertCapturesFromManyThreads(pattern, List.of(
                Slices.utf8Slice("mail alice@example"),
                Slices.utf8Slice("x@y and " + "z".repeat(500) + "@w"),
                Slices.utf8Slice(" ".repeat(1_000) + "bob@host"),
                Slices.utf8Slice("no at sign " + "word ".repeat(300))));
        CaptureWorkspacePool pool = pattern.forwardProgramForDiagnostics().captureWorkspacePoolForDiagnostics();
        assertThat(pool.pooledBitStateWorkspaceCountForDiagnostics()).isPositive();
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isZero();
    }

    @Test
    public void testEnginesShareThePoolByteLimit()
    {
        Prog program = compileProg("(a+)(b)?");
        Slice input = Slices.utf8Slice("aaab");
        BitState.PooledWorkspace bitState = new BitState.PooledWorkspace();
        assertThat(BitState.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, new int[6], bitState)).isTrue();
        Nfa.Workspace nfa = new Nfa.Workspace();
        assertThat(Nfa.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, new int[6], nfa)).isTrue();

        // One workspace of each engine fits, but not both.
        CaptureWorkspacePool pool = new CaptureWorkspacePool(bitState.estimatedRetainedSize() + nfa.estimatedRetainedSize() - 1);
        long emptySize = pool.estimatedRetainedSize();
        pool.giveBackBitStateWorkspace(bitState);
        assertThat(pool.estimatedRetainedSize()).isEqualTo(emptySize + bitState.estimatedRetainedSize());
        pool.giveBackNfaWorkspace(nfa);
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isZero();
        assertThat(pool.estimatedRetainedSize()).isEqualTo(emptySize + bitState.estimatedRetainedSize());

        // Once a search takes the BitState workspace, the NFA's fits.
        assertThat(pool.borrowBitStateWorkspace()).isSameAs(bitState);
        assertThat(pool.estimatedRetainedSize()).isEqualTo(emptySize);
        pool.giveBackNfaWorkspace(nfa);
        assertThat(pool.estimatedRetainedSize()).isEqualTo(emptySize + nfa.estimatedRetainedSize());
        assertThat(pool.borrowNfaWorkspace()).isSameAs(nfa);
    }

    @Test
    public void testPooledNfaWorkspaceStaysWithinAllowance()
            throws ReflectiveOperationException
    {
        // Twenty groups and group zero take 42 slots, more than one pass's slots under this
        // budget, so the capture search runs bounded passes, whose plan leaves no room for
        // group-zero queues beside its tables. A group-zero search that reuses the workspace drops
        // those tables first, so the workspace still fits the pool when given back.
        Re2 pattern = Re2.compile(Slices.utf8Slice("(a?)".repeat(20)), Re2.Options.defaults().setMaxMemory(24_750));
        Prog program = pattern.forwardProgramForDiagnostics();
        assertThat(program.singlePassCaptureSlots()).isLessThan(42);
        Slice input = Slices.utf8Slice("a".repeat(20));
        assertThat(pattern.matchesInto(input, new int[42])).isTrue();
        CaptureWorkspacePool pool = program.captureWorkspacePoolForDiagnostics();
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isOne();

        int[] groups = new int[2];
        assertThat(pattern.matchesInto(input, groups)).isTrue();
        assertThat(groups).containsExactly(0, 20);
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isOne();
        Nfa.Workspace pooled = pool.borrowNfaWorkspace();
        assertThat(nfaWorkspaceField("program").get(pooled)).isNull();
        assertThat(nfaWorkspaceField("groupZeroProgram").get(pooled)).isSameAs(program);
    }

    @Test
    public void testFullPoolDropsWorkspaceAndReleasesItsBytes()
    {
        Prog program = compileProg("(a+)(b)?");
        Slice input = Slices.utf8Slice("aaab");
        List<Nfa.Workspace> workspaces = new ArrayList<>();
        for (int workspace = 0; workspace <= CaptureWorkspacePool.SLOTS; workspace++) {
            Nfa.Workspace searched = new Nfa.Workspace();
            assertThat(Nfa.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, new int[6], searched)).isTrue();
            workspaces.add(searched);
        }
        long workspaceBytes = workspaces.getFirst().estimatedRetainedSize();
        assertThat(workspaces).allSatisfy(workspace -> assertThat(workspace.estimatedRetainedSize()).isEqualTo(workspaceBytes));

        // The last workspace finds every slot full, so the pool drops it and releases the bytes it
        // reserved, and counts only the workspaces its slots hold.
        CaptureWorkspacePool pool = new CaptureWorkspacePool(Long.MAX_VALUE);
        long emptySize = pool.estimatedRetainedSize();
        workspaces.forEach(pool::giveBackNfaWorkspace);
        assertThat(pool.pooledNfaWorkspaceCountForDiagnostics()).isEqualTo(CaptureWorkspacePool.SLOTS);
        assertThat(pool.estimatedRetainedSize()).isEqualTo(emptySize + CaptureWorkspacePool.SLOTS * workspaceBytes);
    }

    // Eight threads each run findResult over the texts, the last of which does not match, and
    // check every result against a matcher's.
    private static void assertCapturesFromManyThreads(CompiledPattern pattern, List<Slice> texts)
            throws Exception
    {
        List<MatchResult> expected = texts.stream()
                .map(text -> {
                    RegexpMatcher matcher = pattern.matcher(text);
                    return matcher.find() ? matcher.toMatchResult() : null;
                })
                .toList();
        assertThat(expected.subList(0, texts.size() - 1)).doesNotContainNull();
        assertThat(expected.getLast()).isNull();

        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                futures.add(executor.submit(() -> {
                    for (int iteration = 0; iteration < 50; iteration++) {
                        for (int index = 0; index < texts.size(); index++) {
                            assertSameMatch(texts.get(index), pattern.findResult(texts.get(index)), expected.get(index));
                        }
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }
    }

    private static void assertSameMatch(Slice text, MatchResult actual, MatchResult expected)
    {
        if (expected == null) {
            assertThat(actual).as("text %s", text.toStringUtf8()).isNull();
            return;
        }
        assertThat(actual).as("text %s", text.toStringUtf8()).isNotNull();
        for (int group = 0; group <= expected.groupCount(); group++) {
            assertThat(actual.start(group)).as("text %s group %s", text.toStringUtf8(), group).isEqualTo(expected.start(group));
            assertThat(actual.end(group)).as("text %s group %s", text.toStringUtf8(), group).isEqualTo(expected.end(group));
        }
    }

    private static Field nfaWorkspaceField(String name)
            throws ReflectiveOperationException
    {
        Field field = Nfa.Workspace.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
