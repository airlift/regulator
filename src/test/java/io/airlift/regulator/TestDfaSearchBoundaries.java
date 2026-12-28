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

import java.util.Arrays;
import java.util.List;

import static io.airlift.slice.Slices.utf8Slice;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

// Project-authored coverage for the boundaries a direct DFA search reports: the forward search's
// match end and its agreement with the NFA, the reverse search's match start, the context around
// a logical region, and the anchors a reversed program swaps.
public class TestDfaSearchBoundaries
{
    @Test
    public void testForwardEndAndReverseStart()
    {
        List<BoundaryCase> cases = List.of(
                new BoundaryCase("ab", "zzabyy", 2, 4),
                new BoundaryCase("\\d", "abc1xyz", 3, 4),
                new BoundaryCase("\\d+", "abc123xyz", 3, 6),
                new BoundaryCase("\\w+", "  hello  ", 2, 7),
                new BoundaryCase("\\bword\\b", "xx word yy", 3, 7),
                new BoundaryCase("[a-z]+", "123abc456", 3, 6),
                new BoundaryCase(".", "x", 0, 1),
                new BoundaryCase("\\d\\d", "aa12bb", 2, 4),
                // Offsets are UTF-8 byte positions.
                new BoundaryCase("café", "xxcaféyy", 2, 7),
                new BoundaryCase("(abc|def|ghi)", "xxdefyy", 2, 5),
                new BoundaryCase("a{2,5}", "xxaaaaayy", 2, 7),
                new BoundaryCase("((a+)b+)+", "xxaaabbbaabyy", 2, 11),
                new BoundaryCase("a*", "xyz", 0, 0),
                new BoundaryCase(".*", "hello", 0, 5),
                new BoundaryCase("^", "hello", 0, 0),
                new BoundaryCase("$", "hello", 5, 5),
                new BoundaryCase("^abc$", "abc", 0, 3));
        for (BoundaryCase testCase : cases) {
            Programs programs = compile(testCase.pattern());
            Slice input = utf8Slice(testCase.text());

            assertThat(Dfa.search(programs.forward(), input, false, Prog.MatchKind.FIRST_MATCH, true))
                    .as("forward result for pattern '%s' and text '%s'", testCase.pattern(), testCase.text())
                    .isEqualTo(testCase.end());
            assertThat(Dfa.search(programs.reverse(), input, 0, testCase.end(), true, Prog.MatchKind.LONGEST_MATCH, true))
                    .as("reverse result for pattern '%s' and text '%s'", testCase.pattern(), testCase.text())
                    .isEqualTo(testCase.start());
        }
    }

    @Test
    public void testAnchoredEndBoundaryAgreesWithNfaForSimpleCases()
    {
        assertAnchoredEndBoundary("a", "a");
        assertAnchoredEndBoundary("a*", "");
        assertAnchoredEndBoundary("a*", "aaa");
        assertAnchoredEndBoundary("a*?", "aaa");
        assertAnchoredEndBoundary("a+?", "aaa");
        assertAnchoredEndBoundary("a$", "a");
    }

    @Test
    public void testExistenceSearchUsesLongestMatchDfa()
    {
        // A search that needs only whether a match exists runs the longest-match DFA alone.
        Prog program = Re2BenchmarkRunner.compileProg("a+");
        assertThat(Dfa.search(program, utf8Slice("aaa"), true, Prog.MatchKind.FIRST_MATCH, false)).isNotNegative();
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH)).isNotNull();
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNull();

        // The end anchor of a 131,072-byte literal prefix makes the search longest-match too,
        // and its DFA holds the prefix's states over 256 KiB of text without a reset.
        int half = 131_072;
        String pattern = "^" + "x".repeat(half) + ".*$";
        Prog bigFixed = Re2BenchmarkRunner.compileProg(pattern);
        byte[] text = new byte[2 * half];
        Arrays.fill(text, 0, half, (byte) 'x');
        System.arraycopy(Re2BenchmarkRunner.randomText(half), 0, text, half, half);
        Slice source = Slices.wrappedBuffer(text);
        Dfa.DfaInstance dfa = bigFixed.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
        assertThat(dfa.ok()).isTrue();
        assertThat(Dfa.search(bigFixed, source, false, Prog.MatchKind.FIRST_MATCH, false)).isNotNegative();
        assertThat(dfa.resetCount()).isZero();
        assertThat(Re2BenchmarkRunner.compileRe2(pattern).find(source)).isTrue();
    }

    @Test
    public void testLogicalRegionHasIndependentContextBoundaries()
    {
        // The logical context is bytes 1 to 4, the same as the searched region, so the x on each
        // side lies outside it and both word boundaries hold.
        Prog prog = Compiler.compile(RegexpParser.parse(utf8Slice("\\babc\\b"), Regexp.LIKE_PERL).regexp(), false, 0);
        Slice context = utf8Slice("xabcx");

        assertThat(Dfa.search(prog, context, 1, 4, 1, 4, false, Prog.MatchKind.FIRST_MATCH, true)).isEqualTo(3);
    }

    @Test
    public void testReverseCompilationSwapsAnchors()
    {
        Programs startAnchored = compile("^");
        assertThat(startAnchored.forward().anchorStart()).isTrue();
        assertThat(startAnchored.forward().anchorEnd()).isFalse();
        assertThat(startAnchored.reverse().anchorStart()).isFalse();
        assertThat(startAnchored.reverse().anchorEnd()).isTrue();

        Programs endAnchored = compile("$");
        assertThat(endAnchored.forward().anchorStart()).isFalse();
        assertThat(endAnchored.forward().anchorEnd()).isTrue();
        assertThat(endAnchored.reverse().anchorStart()).isTrue();
        assertThat(endAnchored.reverse().anchorEnd()).isFalse();

        Programs fullyAnchored = compile("^abc$");
        assertThat(fullyAnchored.forward().anchorStart()).isTrue();
        assertThat(fullyAnchored.forward().anchorEnd()).isTrue();
        assertThat(fullyAnchored.reverse().anchorStart()).isTrue();
        assertThat(fullyAnchored.reverse().anchorEnd()).isTrue();
    }

    private static void assertAnchoredEndBoundary(String pattern, String text)
    {
        int flags = Regexp.LIKE_PERL | Regexp.LATIN1;
        ParseResult parsed = RegexpParser.parse(Slices.wrappedBuffer(pattern.getBytes(UTF_8)), flags);

        Prog prog = Compiler.compile(parsed.regexp(), false, 0);
        assertThat(prog).as("compile: %s", pattern).isNotNull();

        Slice input = Slices.wrappedBuffer(text.getBytes(UTF_8));

        long dfa = Dfa.search(prog, input, true, Prog.MatchKind.FIRST_MATCH, true);

        int[] submatch = new int[2];
        boolean nfaMatched = Nfa.search(prog, input, true, Prog.MatchKind.FIRST_MATCH, submatch);

        assertThat(dfa >= 0).as("dfa matched: %s / %s", pattern, text).isEqualTo(nfaMatched);
        if (dfa >= 0) {
            assertThat((int) dfa).as("dfa end boundary: %s / %s", pattern, text).isEqualTo(submatch[1]);
        }
    }

    private static Programs compile(String pattern)
    {
        ParseResult parsed = RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL);
        Prog forward = Compiler.compile(parsed.regexp(), false, 0);
        Prog reverse = Compiler.compile(parsed.regexp(), true, 0);
        assertThat(forward).isNotNull();
        assertThat(reverse).isNotNull();
        return new Programs(forward, reverse);
    }

    private record BoundaryCase(String pattern, String text, int start, int end) {}

    private record Programs(Prog forward, Prog reverse) {}
}
