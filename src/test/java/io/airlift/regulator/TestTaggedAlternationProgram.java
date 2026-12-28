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

import io.airlift.jcodings.specific.NonStrictUTF8Encoding;
import io.airlift.joni.Matcher;
import io.airlift.joni.Option;
import io.airlift.joni.Regex;
import io.airlift.joni.Syntax;
import io.airlift.slice.Slice;
import io.airlift.slice.SliceUtf8;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.regulator.Dfa.DfaInstance.Kind.MANY_MATCH;
import static io.airlift.regulator.TestSpecializedMatcherAgreement.assertJavaMatches;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

public class TestTaggedAlternationProgram
{
    @Test
    public void testWordBoundaryAlternationRunsOnDfaUntilItQuits()
    {
        // Java and Trino word boundaries run on the DFA between ASCII bytes, so over ASCII text the
        // group-zero forward cursor finds each match and the tagged DFA picks its branch.
        Slice expression = utf8Slice(largeAlternation("\\bfoo\\b", "foo", "."));
        CompiledPattern java = JavaRegexp.compile(expression);
        CompiledPattern trino = TrinoRegexp.compile(expression).re2();
        for (CompiledPattern pattern : List.of(java, trino)) {
            assertThat(pattern.createGroupZeroForwardCursor()).isNotNull();
            RegexpMatcher matcher = pattern.matcher(utf8Slice("foo foo"));
            assertThat(winningBranches(matcher)).containsExactly("0-3:1", "3-4:3", "4-7:1");
            assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
        }

        // Next to é the DFA decides each language's boundary from the text. Java's \b reads é as
        // a non-word character and Joni's as a word character, so they pick different branches.
        Slice accented = utf8Slice("éfoo foo");
        RegexpMatcher javaMatcher = java.matcher(accented);
        assertThat(winningBranches(javaMatcher)).containsExactly("0-2:3", "2-5:1", "5-6:3", "6-9:1");
        assertThat(javaMatcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
        RegexpMatcher trinoMatcher = trino.matcher(accented);
        assertThat(winningBranches(trinoMatcher)).containsExactly("0-2:3", "2-5:2", "5-6:3", "6-9:1");
        assertThat(trinoMatcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();

        // A lead byte that no continuation byte finishes quits the first find's DFA, and an
        // engine that decodes the text finds its match. This shape has one participating branch,
        // so no per-thread capture array is needed.
        Slice truncated = wrappedBuffer(new byte[] {(byte) 0xD0, 'f', 'o', 'o', ' ', 'f', 'o', 'o'});
        for (CompiledPattern pattern : List.of(java, trino)) {
            RegexpMatcher matcher = pattern.matcher(truncated);
            assertThat(matcher.find()).isTrue();
            assertThat(matcher.dfaQuitStreak()).isEqualTo(1);
            assertThat(matcher.nfaWorkspaceInitializedForDiagnostics() || matcher.bitStateWorkspaceInitializedForDiagnostics() || matcher.onePassWorkspaceInitializedForDiagnostics()).isTrue();
            assertThat(winningBranches(pattern.matcher(truncated))).containsExactly("1-4:1", "4-5:3", "5-8:1");
        }
    }

    @Test
    public void testOrderedBranchCaptureUsesTaggedRoute()
    {
        // Pinned re2_golden reports 0:1,0:1,-1:-1,-1:-1 for the first match.
        Re2 pattern = Re2.compile(utf8Slice(largeAlternation("a", "ab", ".")));
        RegexpMatcher matcher = pattern.matcher(utf8Slice("ab"));

        assertThat(pattern.usesTaggedAlternationForDiagnostics()).isTrue();
        assertThat(matcher.find()).isTrue();
        assertMatch(matcher, 0, 1, 1);
        assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();

        assertThat(matcher.find()).isTrue();
        assertMatch(matcher, 1, 2, 3);
        assertThat(matcher.find()).isFalse();

        // A program within upstream's 512-instruction BitState cutoff takes the tagged route too.
        Re2 smallPattern = Re2.compile(utf8Slice("(a)|(ab)|(.)"));
        assertThat(smallPattern.forwardProgramForDiagnostics().size()).isLessThanOrEqualTo(512);
        assertThat(smallPattern.taggedAlternationProgramForDiagnostics()).isNotNull();
        assertThat(smallPattern.usesTaggedAlternationForDiagnostics()).isTrue();
        RegexpMatcher smallMatcher = smallPattern.matcher(utf8Slice("ab"));
        assertThat(smallMatcher.find()).isTrue();
        assertMatch(smallMatcher, 0, 1, 1);
        assertThat(smallMatcher.find()).isTrue();
        assertMatch(smallMatcher, 1, 2, 3);
        assertThat(smallMatcher.find()).isFalse();
        assertThat(smallMatcher.bitStateWorkspaceInitializedForDiagnostics()).isFalse();
        assertThat(smallMatcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
    }

    @Test
    public void testDuplicateAndEmptyBranchPrecedence()
    {
        // Pinned re2_golden chooses the first duplicate branch and the first empty branch.
        Re2 duplicatePattern = Re2.compile(utf8Slice(largeAlternation("a", "a")));
        RegexpMatcher duplicateMatcher = duplicatePattern.matcher(utf8Slice("a"));
        assertThat(duplicateMatcher.find()).isTrue();
        assertMatch(duplicateMatcher, 0, 1, 1);

        Re2 emptyPattern = Re2.compile(utf8Slice(largeAlternation("", "a")));
        RegexpMatcher emptyMatcher = emptyPattern.matcher(utf8Slice("a"));
        assertThat(emptyMatcher.find()).isTrue();
        assertMatch(emptyMatcher, 0, 0, 1);
    }

    @Test
    public void testUtf8AndLatin1()
    {
        // Pinned re2_golden reports group 1 at 0:4 for the two UTF-8 delta code points.
        Re2 utf8Pattern = Re2.compile(utf8Slice(largeAlternation("δ+", ".")));
        RegexpMatcher utf8Matcher = utf8Pattern.matcher(utf8Slice("δδ!"));
        assertThat(utf8Matcher.find()).isTrue();
        assertMatch(utf8Matcher, 0, 4, 1);

        // Pinned re2_golden reports group 1 at 0:1 for the Latin-1 byte FF.
        Re2 latin1Pattern = Re2.compile(
                utf8Slice(largeAlternation("\\xFF", ".")),
                Re2.Options.latin1());
        RegexpMatcher latin1Matcher = latin1Pattern.matcher(wrappedBuffer(new byte[] {(byte) 0xFF}));
        assertThat(latin1Matcher.find()).isTrue();
        assertMatch(latin1Matcher, 0, 1, 1);
    }

    @Test
    public void testNonzeroRegionAndRetainedCapturePrefix()
    {
        // Pinned re2_golden reports group 1 at 1:2 for this range; this assertion-free pattern
        // gives the same result for the matcher region.
        Re2 pattern = Re2.compile(utf8Slice(largeAlternation("a", ".")));
        RegexpMatcher matcher = pattern.matcher(utf8Slice("!a?"), 1)
                .reset(utf8Slice("!a?"), 1, 2);

        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isEqualTo(1);
        assertThat(matcher.end()).isEqualTo(2);
        assertThat(matcher.matched(1)).isTrue();
        assertThat(matcher.group(1).toStringUtf8()).isEqualTo("a");
    }

    @Test
    public void testWordBoundaryUsesContextOutsideExactMatch()
    {
        Re2 pattern = Re2.compile(utf8Slice(largeAlternation("\\bfoo\\b", "foo", ".")));
        assertThat(pattern.usesTaggedAlternationForDiagnostics()).isTrue();

        // The region holds exactly foo, so both word boundaries hold and the first branch wins.
        RegexpMatcher accepted = pattern.matcher(utf8Slice("!foo?"))
                .reset(utf8Slice("!foo?"), 1, 4);
        assertThat(accepted.find()).isTrue();
        assertMatch(accepted, 1, 4, 1);
        assertThat(accepted.nfaWorkspaceInitializedForDiagnostics()).isFalse();

        // The byte after the exact match is a word byte inside the region, so the first branch's
        // trailing word boundary fails and the second branch wins.
        RegexpMatcher rejected = pattern.matcher(utf8Slice("!fooa?"))
                .reset(utf8Slice("!fooa?"), 1, 5);
        assertThat(rejected.find()).isTrue();
        assertMatch(rejected, 1, 4, 2);
        assertThat(rejected.nfaWorkspaceInitializedForDiagnostics()).isFalse();
    }

    @Test
    public void testMatcherRegionBoundsAreAssertionContext()
    {
        // A matcher region reads as a Slice view of its bytes. In the region [0, 1) of "ab", the
        // first branch's word boundary sees the end of the region, as it does on the Slice view,
        // not the b after it.
        Re2 shortPattern = Re2.compile(utf8Slice("(.\\b)|(\\w)|(\\p{L})"));
        assertThat(shortPattern.usesTaggedAlternationForDiagnostics()).isTrue();
        Slice shortInput = utf8Slice("ab");
        RegexpMatcher shortRegion = shortPattern.matcher(shortInput)
                .reset(shortInput, 0, 1);
        assertThat(shortRegion.find()).isTrue();
        assertMatch(shortRegion, 0, 1, 1);
        assertThat(shortRegion.nfaWorkspaceInitializedForDiagnostics()).isFalse();
        RegexpMatcher shortView = shortPattern.matcher(shortInput.slice(0, 1));
        assertThat(shortView.find()).isTrue();
        assertMatch(shortView, 0, 1, 1);

        // A ranged call, unlike a matcher region, keeps the whole input as context, as upstream
        // RE2's Match does. So the b after the range fails the word boundary and the second
        // branch wins.
        int[] rangedGroups = new int[8];
        assertThat(shortPattern.findInto(shortInput, 0, 1, rangedGroups)).isTrue();
        assertThat(rangedGroups).containsExactly(0, 1, -1, -1, 0, 1, -1, -1);

        // In the region [1, 2) of "ab", the first branch's word boundary sees the start of the
        // region, as it does on the Slice view, not the a before it.
        Re2 startPattern = Re2.compile(utf8Slice("(\\b)|(\\B)|(\\p{L})"));
        assertThat(startPattern.usesTaggedAlternationForDiagnostics()).isTrue();
        RegexpMatcher startRegion = startPattern.matcher(shortInput)
                .reset(shortInput, 1, 2);
        assertThat(startRegion.find()).isTrue();
        assertMatch(startRegion, 1, 1, 1);
        assertThat(startRegion.nfaWorkspaceInitializedForDiagnostics()).isFalse();
        RegexpMatcher startView = startPattern.matcher(shortInput.slice(1, 1));
        assertThat(startView.find()).isTrue();
        assertMatch(startView, 0, 0, 1);
    }

    @Test
    public void testUnsupportedShapesRetainCaptureEngineFallback()
    {
        assertFallback(largeAlternation("(a)", "."), utf8Slice("a"));
        assertFallback(largeAlternation("^foo$", "."), utf8Slice("foo!"));

        Re2 longestPattern = Re2.compile(
                utf8Slice(largeAlternation("a", "ab", ".")),
                Re2.Options.defaults().setLongestMatch(true));
        assertThat(longestPattern.usesTaggedAlternationForDiagnostics()).isFalse();
        RegexpMatcher longestMatcher = longestPattern.matcher(utf8Slice("ab"));
        assertThat(longestMatcher.find()).isTrue();
        assertThat(longestMatcher.bitStateWorkspaceInitializedForDiagnostics()).isTrue();
    }

    @Test
    public void testExhaustedForwardMemoryLeavesNoAuxiliaryProgram()
    {
        // Each budget's forward share is exactly 2,728 bytes plus 49 per flattened semantic
        // instruction, so the semantic program leaves no DFA memory. The auxiliary program must
        // not read that zero as an unlimited budget.
        assertNoAuxiliaryProgram("((?:(?:a?)*?){150})|(z)", 70_903);
        assertNoAuxiliaryProgram("((?:(?:(?:a?)*?){64})*?)|(z)", 33_197);
    }

    @Test
    public void testAuxiliaryProgramSharesForwardMemoryBudgetAndFallsBack()
    {
        Slice patternText = utf8Slice(largeAlternation("a", "ab", "."));
        Re2 pattern = Re2.compile(patternText);
        Prog semanticProgram = pattern.forwardProgramForDiagnostics();
        Prog taggedProgram = pattern.taggedAlternationProgramForDiagnostics();
        long forwardMemory = Re2.Options.DEFAULT_MAX_MEMORY - (Re2.Options.DEFAULT_MAX_MEMORY / 3);

        assertThat(taggedProgram).isNotNull();
        assertThat(taggedProgram.cachedDfaIfPresent(MANY_MATCH)).isNotNull();
        assertThat(Compiler.estimatedProgramMemory(semanticProgram) +
                Compiler.estimatedProgramMemory(taggedProgram) +
                semanticProgram.dfaMemory() +
                taggedProgram.dfaMemory())
                .isEqualTo(forwardMemory);

        Re2 memoryFallback = null;
        Re2 memoryAccepted = null;
        for (long maxMemory = 64L << 10; maxMemory <= 16L << 20; maxMemory *= 2) {
            try {
                Re2 candidate = Re2.compile(patternText, Re2.Options.defaults().setMaxMemory(maxMemory));
                if (candidate.usesTaggedAlternationForDiagnostics()) {
                    memoryAccepted = candidate;
                }
                else {
                    memoryFallback = candidate;
                }
            }
            catch (RegexpCompileMemoryLimitException ignored) {
                // The semantic program itself does not fit at this budget.
            }
        }

        assertThat(memoryFallback).isNotNull();
        assertThat(memoryAccepted).isNotNull();
        RegexpMatcher fallbackMatcher = memoryFallback.matcher(utf8Slice("ab"));
        assertThat(fallbackMatcher.find()).isTrue();
        assertMatch(fallbackMatcher, 0, 1, 1);
        assertThat(fallbackMatcher.bitStateWorkspaceInitializedForDiagnostics()).isTrue();
    }

    @Test
    public void testConcurrentMatchingAndCacheReset()
            throws Exception
    {
        Re2 pattern = Re2.compile(utf8Slice(largeAlternation("a", "ab", ".")));
        Dfa.DfaInstance taggedDfa = pattern.taggedAlternationProgramForDiagnostics().cachedDfaIfPresent(MANY_MATCH);
        ExecutorService executor = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int task = 0; task < 5; task++) {
                tasks.add(() -> {
                    int result = 0;
                    RegexpMatcher matcher = pattern.matcher(utf8Slice("ab"));
                    for (int iteration = 0; iteration < 200; iteration++) {
                        matcher.reset(utf8Slice("ab"));
                        while (matcher.find()) {
                            result += matcher.matched(1) || matcher.matched(3) ? 1 : 0;
                        }
                    }
                    return result;
                });
            }
            tasks.add(() -> {
                for (int iteration = 0; iteration < 200; iteration++) {
                    taggedDfa.resetCacheExternal();
                }
                return 0;
            });

            List<Future<Integer>> results = executor.invokeAll(tasks);
            for (int task = 0; task < 5; task++) {
                assertThat(results.get(task).get()).isEqualTo(400);
            }
            assertThat(results.getLast().get()).isZero();
        }
        finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testCacheResetInsideOneSearch()
    {
        // A small budget, 4.5 MiB, fills the many-match cache within one long match, so the search
        // resets it in the byte loop and must go on with the fresh tables, choosing the branches a
        // default budget chooses. At 4 MiB the resets come often enough that the search gives the
        // rest of the text to the NFA.
        Slice patternText = utf8Slice(largeAlternation("[ab]*a[ab]{12}c", "[ab]*b[ab]{12}d", "[ab]*a[ab]{11}", "[ab]+", "x*"));
        Re2 reference = Re2.compile(patternText);
        Re2 small = Re2.compile(patternText, Re2.Options.defaults().setMaxMemory(9L << 19));
        assertThat(small.usesTaggedAlternationForDiagnostics()).isTrue();
        Dfa.DfaInstance taggedDfa = small.taggedAlternationProgramForDiagnostics().cachedDfaIfPresent(MANY_MATCH);

        Random random = new Random(1);
        StringBuilder text = new StringBuilder();
        while (text.length() < 40_000) {
            for (int run = 20 + random.nextInt(2_000); run > 0; run--) {
                text.append(random.nextBoolean() ? 'a' : 'b');
            }
            text.append("cd ".charAt(random.nextInt(3)));
        }
        Slice input = utf8Slice(text.toString());

        assertThat(winningBranches(small.matcher(input))).isEqualTo(winningBranches(reference.matcher(input)));

        // Each search reads a long span between resets, but fewer than ten bytes for each state,
        // so a matcher's later searches skip the DFA once two resets in a row are slow. Searched
        // on the DFA alone, every match chooses its branch there, across its resets.
        int resets = taggedDfa.resetCount();
        Prog taggedProgram = small.taggedAlternationProgramForDiagnostics();
        RegexpMatcher matcher = reference.matcher(input);
        while (matcher.find()) {
            int group = 1;
            while (!matcher.matched(group)) {
                group++;
            }
            assertThat(Dfa.searchManyFull(taggedProgram, input, 0, input.length(), matcher.start(), matcher.end())).isEqualTo(group - 1);
        }
        assertThat(taggedDfa.resetCount()).isGreaterThan(resets);
    }

    @Test
    public void testThrashingManyMatchDfaIsSkipped()
    {
        // At 256 KiB the many-match cache holds too few states for words of a and b, so without
        // the skip each pass over this text resets it about 260 times, after a few matches each.
        // The first reset has no allowance to judge, so the window opens at the third, and the
        // matches after it take the ordinary capture engines, choosing the branches a default
        // budget chooses.
        Slice patternText = utf8Slice("([ab]*a[ab]{10})|([ab]*b[ab]{10}c)|([ab]+)");
        Re2 reference = Re2.compile(patternText);
        Re2 small = Re2.compile(patternText, Re2.Options.defaults().setMaxMemory(256L << 10));
        assertThat(small.usesTaggedAlternationForDiagnostics()).isTrue();
        Dfa.DfaInstance taggedDfa = small.taggedAlternationProgramForDiagnostics().cachedDfaIfPresent(MANY_MATCH);

        Random random = new Random(1);
        StringBuilder text = new StringBuilder();
        while (text.length() < 64 << 10) {
            for (int letters = 10 + random.nextInt(71); letters > 0; letters--) {
                text.append(random.nextBoolean() ? 'a' : 'b');
            }
            text.append(' ');
        }
        Slice input = utf8Slice(text.toString());

        int resets = taggedDfa.resetCount();
        RegexpMatcher matcher = small.matcher(input);
        List<String> matches = winningBranches(matcher);
        assertThat(matches).hasSizeGreaterThan(2000).isEqualTo(winningBranches(reference.matcher(input)));
        assertThat(taggedDfa.resetCount() - resets).isEqualTo(3);
        assertThat(taggedDfa.manyMatchSearchSkipsRemaining()).isBetween((1 << 16) - matches.size(), (1 << 16) - 1);
        assertThat(matcher.bitStateWorkspaceInitializedForDiagnostics()).isTrue();
    }

    @Test
    public void testTaggedBranchPriorityAndCaptures()
    {
        String padding = IntStream.range(0, 90).mapToObj(index -> "(long_keyword_" + index + ")").collect(joining("|"));
        for (String branches : List.of("(\\bfoo\\b)|(foo)|(.+)", "(\\bfoo\\b)|(foobar)|(.)", "(\\bfoo\\b)|()|(foo)")) {
            for (String text : List.of("", "foo", "foobar", "éfoo", "foo\u0301", "!foo!", "💰foo\n", "long_keyword_89")) {
                assertJavaMatches(branches + "|" + padding, text);
            }
        }
    }

    @Test
    public void testTrinoTaggedCapturesMatchPinnedJoni()
    {
        String padding = IntStream.range(0, 90).mapToObj(index -> "(long_keyword_" + index + ")").collect(joining("|"));
        for (String branches : List.of("(\\bfoo\\b)|(foo)|(.+)", "(\\bfoo\\b)|(foobar)|(.)", "(\\bfoo\\b)|()|(foo)", "(\\bfoo\\b)|((?s).*)")) {
            Slice expression = utf8Slice(branches + "|" + padding);
            byte[] patternBytes = expression.getBytes();
            Regex comparator = new Regex(patternBytes, 0, patternBytes.length, Option.DEFAULT, NonStrictUTF8Encoding.INSTANCE, Syntax.Java);
            TrinoRegexp pattern = TrinoRegexp.compile(expression);
            for (String text : List.of("", "foo", "foobar", "éfoo", "foo\u0301", "!foo!", "💰foo\n", "long_keyword_89")) {
                Slice padded = utf8Slice("!" + text + "?");
                Slice input = padded.slice(1, padded.length() - 2);
                int base = input.byteArrayOffset();
                Matcher expected = comparator.matcher(input.byteArray(), base, base + input.length());
                TrinoRegexpMatcher actual = pattern.matcher(input);
                int next = 0;
                while (next <= input.length() && expected.search(base + next, base + input.length(), Option.DEFAULT) >= 0) {
                    assertThat(actual.find()).as("%s on %s", expression, text).isTrue();
                    var region = expected.getEagerRegion();
                    for (int group = 0; group <= actual.groupCount(); group++) {
                        assertThat(actual.start(group)).isEqualTo(region.beg[group]);
                        assertThat(actual.end(group)).isEqualTo(region.end[group]);
                    }
                    next = expected.getEnd();
                    if (expected.getBegin() == next) {
                        next += next == input.length() ? 1 : SliceUtf8.lengthOfCodePointSafe(input.byteArray(), base, input.length(), next);
                    }
                }
                assertThat(actual.find()).isFalse();
            }
        }
    }

    private static List<String> winningBranches(RegexpMatcher matcher)
    {
        List<String> matches = new ArrayList<>();
        while (matcher.find()) {
            int group = 1;
            while (!matcher.matched(group)) {
                group++;
            }
            matches.add(matcher.start() + "-" + matcher.end() + ":" + group);
        }
        return matches;
    }

    private static void assertNoAuxiliaryProgram(String patternText, long maxMemory)
    {
        Re2 pattern = Re2.compile(utf8Slice(patternText), Re2.Options.defaults().setMaxMemory(maxMemory));
        long forwardMemory = maxMemory - (maxMemory / 3);
        Prog semanticProgram = pattern.forwardProgramForDiagnostics();
        assertThat(Compiler.estimatedProgramMemory(semanticProgram)).isEqualTo(forwardMemory);
        assertThat(semanticProgram.dfaMemory()).isZero();
        assertThat(pattern.taggedAlternationProgramForDiagnostics()).isNull();
        assertThat(pattern.usesTaggedAlternationForDiagnostics()).isFalse();

        // The nullable first branch wins with an empty match.
        RegexpMatcher matcher = pattern.matcher(utf8Slice("xz"));
        assertThat(matcher.find()).isTrue();
        assertMatch(matcher, 0, 0, 1);
    }

    private static void assertFallback(String patternText, Slice input)
    {
        Re2 pattern = Re2.compile(utf8Slice(patternText));
        assertThat(pattern.usesTaggedAlternationForDiagnostics()).isFalse();

        RegexpMatcher matcher = pattern.matcher(input);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.bitStateWorkspaceInitializedForDiagnostics()).isTrue();
    }

    private static void assertMatch(RegexpMatcher matcher, int start, int end, int winningGroup)
    {
        assertThat(matcher.start()).isEqualTo(start);
        assertThat(matcher.end()).isEqualTo(end);
        for (int group = 1; group <= matcher.groupCount(); group++) {
            assertThat(matcher.matched(group))
                    .describedAs("group %s participation", group)
                    .isEqualTo(group == winningGroup);
        }
        assertThat(matcher.start(winningGroup)).isEqualTo(start);
        assertThat(matcher.end(winningGroup)).isEqualTo(end);
    }

    private static String largeAlternation(String... leadingBranches)
    {
        return Stream.concat(
                        Arrays.stream(leadingBranches),
                        IntStream.range(0, 90).mapToObj(index -> "unreachable" + index + "z"))
                .map(branch -> "(" + branch + ")")
                .collect(joining("|"));
    }
}
