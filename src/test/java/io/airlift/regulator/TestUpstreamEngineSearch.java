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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;

/// Searches each capturing engine directly: Backtrack, the testing reference, BitState, and the
/// NFA. `TestUpstreamSearch` checks that the engines agree on every upstream case; these tests
/// pin the offsets each engine returns for leftmost-first and leftmost-longest matches, `\C*`,
/// and the NFA's search without captures inside a larger text.
// Adapted from upstream RE2: re2/testing/search_test.cc.
public class TestUpstreamEngineSearch
{
    private static final int FLAGS = Regexp.LIKE_PERL | Regexp.LATIN1;

    enum Engine
    {
        BACKTRACK, BIT_STATE, NFA;

        boolean search(Prog prog, Slice text, boolean anchored, boolean longest, int[] groups)
        {
            Prog.MatchKind kind = longest ? Prog.MatchKind.LONGEST_MATCH : Prog.MatchKind.FIRST_MATCH;
            return switch (this) {
                case BACKTRACK -> Backtrack.search(prog, text, anchored, longest, groups);
                case BIT_STATE -> BitState.search(prog, text, anchored, kind, groups);
                case NFA -> Nfa.search(prog, text, anchored, kind, groups);
            };
        }

        Prog compile(String pattern)
        {
            Prog prog = Compiler.compile(RegexpParser.parse(Slices.wrappedBuffer(pattern.getBytes(ISO_8859_1)), FLAGS).regexp(), false, 0);
            assertThat(prog).as("compile: %s", pattern).isNotNull();
            if (this == BIT_STATE) {
                assertThat(prog.canBitState()).as("canBitState: %s", pattern).isTrue();
            }
            return prog;
        }
    }

    @ParameterizedTest
    @EnumSource
    public void testLeftmostFirstVsLeftmostLongest(Engine engine)
    {
        Prog prog = engine.compile("(fo|foo)");
        int[] first = new int[4];
        assertThat(engine.search(prog, latin1("foo"), true, false, first)).isTrue();
        assertThat(first).containsExactly(0, 2, 0, 2);

        int[] longest = new int[4];
        assertThat(engine.search(prog, latin1("foo"), true, true, longest)).isTrue();
        assertThat(longest).containsExactly(0, 3, 0, 3);
    }

    @ParameterizedTest
    @EnumSource
    public void testUnanchoredLeftmostFirstMatch(Engine engine)
    {
        int[] match = new int[2];
        assertThat(engine.search(engine.compile("ab|cd"), latin1("xabcdx"), false, false, match)).isTrue();
        assertThat(match).containsExactly(1, 3);
    }

    @ParameterizedTest
    @EnumSource
    public void testWordBoundary(Engine engine)
    {
        int[] match = new int[2];
        assertThat(engine.search(engine.compile("\\bfoo\\b"), latin1("nofoo foo that"), false, false, match)).isTrue();
        assertThat(match).containsExactly(6, 9);
    }

    @ParameterizedTest
    @EnumSource
    public void testAnyByteStarGreedyVsNonGreedy(Engine engine)
    {
        int[] greedy = new int[2];
        assertThat(engine.search(engine.compile("\\C*"), latin1("abc"), true, false, greedy)).isTrue();
        assertThat(greedy).containsExactly(0, 3);

        int[] nonGreedy = new int[2];
        assertThat(engine.search(engine.compile("\\C*?"), latin1("abc"), true, false, nonGreedy)).isTrue();
        assertThat(nonGreedy).containsExactly(0, 0);
    }

    @Test
    public void testNfaTextAnchorsWithoutCaptures()
    {
        // ^ requires the start of the context, not of the searched range.
        Prog beginAndEnd = Engine.NFA.compile("^a$");
        assertThat(Nfa.search(beginAndEnd, latin1("xa"), 1, 2, false, Prog.MatchKind.FIRST_MATCH, null)).isFalse();
        assertThat(Nfa.search(beginAndEnd, latin1("a"), false, Prog.MatchKind.FIRST_MATCH, null)).isTrue();
        assertThat(Nfa.search(beginAndEnd, latin1("xa"), false, Prog.MatchKind.FIRST_MATCH, null)).isFalse();

        Prog end = Engine.NFA.compile("a$");
        assertThat(Nfa.search(end, latin1("ba"), false, Prog.MatchKind.FIRST_MATCH, null)).isTrue();
        assertThat(Nfa.search(end, latin1("ab"), false, Prog.MatchKind.FIRST_MATCH, null)).isFalse();
    }

    private static Slice latin1(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(ISO_8859_1));
    }
}
