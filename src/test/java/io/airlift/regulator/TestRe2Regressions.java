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

import java.util.HexFormat;
import java.util.List;

import static io.airlift.slice.Slices.utf8Slice;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// RE2 patterns upstream rejects or once crashed on, upstream's bug and issue regressions, and
/// Regulator's own.
// Includes tests ported from upstream RE2: re2/testing/re2_test.cc.
public class TestRe2Regressions
{
    @Test
    public void testRejects()
    {
        for (String pattern : List.of("a\\1", "a[x", "a[z-a]", "a[[:foobar:]]", "a(b", "a\\")) {
            assertThatThrownBy(() -> Re2.compile(utf8Slice(pattern), Re2.Options.defaults()))
                    .as(pattern)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    public void testNoCrash()
    {
        assertThatThrownBy(() -> Re2.compile(utf8Slice("a\\"), Re2.Options.defaults()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Re2.compile(utf8Slice("(((.{100}){100}){100}){100}"), Re2.Options.defaults()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Re2.compile(utf8Slice(".{512}x"), Re2.Options.defaults()).find(utf8Slice("c".repeat(515) + "x"))).isTrue();
    }

    @Test
    public void testBigCountedRepetition()
    {
        Re2 re = Re2.compile(utf8Slice(".{512}x"), Re2.Options.defaults().setMaxMemory(256L << 20));
        assertThat(re.find(utf8Slice("c".repeat(515) + "x"))).isTrue();
    }

    @Test
    public void testDeepRecursion()
    {
        Re2 re = Re2.compile(utf8Slice("((?:\\s|xx.*\n|x[*](?:\n|.)*?[*]x)*)"), Re2.Options.defaults());
        assertThat(re.matches(utf8Slice("x*" + "a".repeat(131072) + "*x"))).isTrue();
    }

    /// Bugs introduced by CL 8622304: captures with an escaped backslash in a class.
    @Test
    public void testCL8622304()
    {
        // reported by ingow
        Re2 re1 = Re2.compile(utf8Slice("([^\\\\])"), Re2.Options.defaults());
        assertThat(re1.matches(utf8Slice("D"))).isTrue();
        assertThat(re1.matchesResult(utf8Slice("D")).groupUtf8(1)).isEqualTo("D");

        // reported by jacobsa
        Re2 re2 = Re2.compile(utf8Slice("(\\w+)(?::((?:[^;\\\\]|\\\\.)*))?;?"), Re2.Options.defaults());
        MatchResult keyValue = re2.findResult(utf8Slice("bar:1,0x2F,030,4,5;baz:true;fooby:false,true"));
        assertThat(keyValue).isNotNull();
        assertThat(keyValue.groupUtf8(1)).isEqualTo("bar");
        assertThat(keyValue.groupUtf8(2)).isEqualTo("1,0x2F,030,4,5");
    }

    /// Bug 1816809: anchored matching with complex nested capturing groups.
    @Test
    public void testBug1816809AnchoredMatch()
    {
        Re2 re = Re2.compile(utf8Slice("(((((llx((-3)|(4)))(;(llx((-3)|(4))))*))))"), Re2.Options.defaults());
        assertThat(re.matchResult(utf8Slice("llx-3;llx4"), CompiledPattern.Anchor.ANCHOR_START)).isNotNull();
    }

    /// Bug 3061120: (?i)\W must not match word characters like x, k (Kelvin sign), or s (Latin
    /// long s), with or without brackets.
    @Test
    public void testBug3061120CaseFold()
    {
        for (String pattern : List.of("(?i)\\W", "(?i)[\\W]")) {
            Re2 re = Re2.compile(utf8Slice(pattern), Re2.Options.defaults());
            assertThat(re.find(utf8Slice("x"))).as(pattern).isFalse();
            assertThat(re.find(utf8Slice("k"))).as(pattern).isFalse();
            assertThat(re.find(utf8Slice("s"))).as(pattern).isFalse();
            assertThat(re.find(utf8Slice("!"))).as(pattern).isTrue();
        }
    }

    /// Bug 10131674: some octal escapes, such as \440 and \656, describe values that do not fit
    /// in a byte, so the pattern fails to compile.
    @Test
    public void testBug10131674()
    {
        assertThatThrownBy(() -> Re2.compile(latin1("\\140\\440\\174\\271\\150\\656\\106\\201\\004\\332"), Re2.Options.latin1()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// Bug 18391750: a stray write past the end of match_ in nfa.cc, caught by fuzzing and the
    /// address sanitizer. The search must not crash.
    @Test
    public void testBug18391750()
    {
        Slice pattern = Slices.wrappedBuffer(HexFormat.of().parseHex("2828fcfc0808262628c29bc5c5d48f8f6969e7297b3731317dae7c7cf329aeae2e2a29"));
        Re2 re = Re2.compile(pattern, Re2.Options.latin1()
                .setLongestMatch(true)
                .setDotMatchesNewline(true)
                .setCaseSensitive(false));
        re.find(pattern);
    }

    /// Bug 18458852: the parser accepted an invalid (too large) rune, and the compiler failed a
    /// DCHECK in its UTF-8 class code. The pattern fails to compile.
    @Test
    public void testBug18458852()
    {
        Slice pattern = bytes(0x28, 0x05, 0x05, 0x41, 0x41, 0x28, 0x24, 0x5B, 0x5E, 0xF5, 0x87, 0x87, 0x90, 0x29, 0x5D, 0x29, 0x29);
        assertThatThrownBy(() -> Re2.compile(pattern, Re2.Options.defaults()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// Bug 18523943: BitState's kFailInst case failed the match entirely.
    @Test
    public void testBug18523943()
    {
        Re2 re = Re2.compile(bytes(0x28, 0x0A, 0x2A, 0x2A, 0x29), Re2.Options.latin1()
                .setPosixSyntax(true)
                .setLongestMatch(true)
                .setLiteral(false)
                .setNeverNewline(true));
        assertThat(re.findResult(bytes(0x29, 0x29, 0x24))).isNotNull();
    }

    /// Bug 21371806: the parser accepted Unicode groups in Latin-1 mode, and the compiler failed a
    /// DCHECK in prog.cc. The pattern compiles in Latin-1 mode.
    @Test
    public void testBug21371806()
    {
        Re2.compile(utf8Slice("g\\p{Zl}]"), Re2.Options.latin1());
    }

    /// Bug 26356109: the parser factored the common prefix of `a\C*?c|a\C*?b` into `a\C*?[bc]`,
    /// so the automaton consumed "ab" and stopped (when unanchored), where first-match semantics
    /// consume all of "abc".
    @Test
    public void testBug26356109()
    {
        Re2 re = Re2.compile(utf8Slice("a\\C*?c|a\\C*?b"), Re2.Options.defaults());
        int[] submatch = new int[2];
        for (CompiledPattern.Anchor anchor : List.of(CompiledPattern.Anchor.UNANCHORED, CompiledPattern.Anchor.ANCHOR_BOTH)) {
            assertThat(re.matchInto(utf8Slice("abc"), anchor, submatch)).as(anchor.name()).isTrue();
            assertThat(submatch).as(anchor.name()).containsExactly(0, 3);
        }
    }

    /// Issue 104: RE2::GlobalReplace always advanced by one byte when the empty string was matched,
    /// which clobbered any rune longer than one byte.
    @Test
    public void testIssue104()
    {
        assertReplaceAll(utf8Slice("a*"), utf8Slice("bc"), utf8Slice("d"), 3, utf8Slice("dbdcd"));
        // Polish characters (2-byte UTF-8): Ć*, and ą ć replaced by Ĉ
        assertReplaceAll(utf8Slice("\u0106*"), utf8Slice("\u0105\u0107"), utf8Slice("\u0108"), 3, utf8Slice("\u0108\u0105\u0108\u0107\u0108"));
        // Chinese characters (3-byte UTF-8): "big", and "people" "class" replaced by "small"
        assertReplaceAll(utf8Slice("\u5927*"), utf8Slice("\u4eba\u7c7b"), utf8Slice("\u5c0f"), 3, utf8Slice("\u5c0f\u4eba\u5c0f\u7c7b\u5c0f"));
        // An encoded surrogate (malformed), which upstream's chartorune still reads as one rune
        assertReplaceAll(Slices.EMPTY_SLICE, bytes(0xED, 0xA0, 0x80), utf8Slice("-"), 2, bytes('-', 0xED, 0xA0, 0x80, '-'));
        // Cut short by the end of the text, it is stepped one byte at a time, with no read past the end
        assertReplaceAll(Slices.EMPTY_SLICE, bytes(0xED, 0xA0), utf8Slice("-"), 3, bytes('-', 0xED, '-', 0xA0, '-'));
    }

    /// Issue 310: (?:|a)* matched more text than (?:|a)+ did. Both match the empty string first,
    /// as the empty alternative comes first.
    @Test
    public void testIssue310()
    {
        int[] submatch = new int[2];
        for (String pattern : List.of("(?:|a)*", "(?:|a)+")) {
            assertThat(Re2.compile(utf8Slice(pattern), Re2.Options.defaults()).matchInto(utf8Slice("aaa"), CompiledPattern.Anchor.UNANCHORED, submatch)).as(pattern).isTrue();
            assertThat(submatch).as(pattern).containsExactly(0, 0);
        }
    }

    /// Issue 477: Regexp::LeadingString did not output Latin1 into flags. In \xa5\xd1|\xa5\x64,
    /// 0xA5 is factored out but must keep its Latin-1-ness; losing it made the accel prefix
    /// 0xC2 0xA5 instead of 0xA5. Removing every match leaves only "ac".
    @Test
    public void testIssue477()
    {
        Re2.ReplaceAllResult result = Re2.compile(bytes(0xA5, 0xD1, 0x7C, 0xA5, 0x64), Re2.Options.latin1())
                .replaceAll(bytes(0xA5, 0xD1, 0xA5, 0xD1, 0x61, 0x63, 0xA5, 0x64), Slices.EMPTY_SLICE);
        assertThat(result.replacementCount()).isEqualTo(3);
        assertThat(result.result()).isEqualTo(bytes(0x61, 0x63));
    }

    @Test
    public void testOnePassPriorityMatchPreservesCaptures()
    {
        int parseFlags = (Regexp.LIKE_PERL & ~Regexp.ONE_LINE) | Regexp.NON_GREEDY;
        Re2 regexp = Re2.compile(utf8Slice("(?:(b)(?:(b)?))"), parseFlags);

        int[] groups = new int[6];
        assertThat(regexp.matchInto(utf8Slice("bbbbbcac"), 0, 7, CompiledPattern.Anchor.ANCHOR_START, groups)).isTrue();
        assertThat(groups).containsExactly(0, 1, 0, 1, -1, -1);
    }

    private static void assertReplaceAll(Slice pattern, Slice text, Slice replacement, int expectedCount, Slice expected)
    {
        Re2.ReplaceAllResult result = Re2.compile(pattern, Re2.Options.defaults()).replaceAll(text, replacement);
        assertThat(result.replacementCount()).isEqualTo(expectedCount);
        assertThat(result.result()).isEqualTo(expected);
    }

    private static Slice bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return Slices.wrappedBuffer(bytes);
    }

    private static Slice latin1(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(ISO_8859_1));
    }
}
