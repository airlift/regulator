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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static io.airlift.regulator.Regexp.LATIN1;
import static io.airlift.regulator.Regexp.LIKE_PERL;
import static io.airlift.slice.Slices.utf8Slice;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// RE2 matching semantics through the public API: character classes, case folding, inline flags,
/// Unicode groups, UTF-8 and Latin-1 text, and empty submatches.
// Includes tests ported from upstream RE2: re2/testing/re2_test.cc.
public class TestRe2Semantics
{
    @Test
    public void testFindLookingAtAndMatches()
    {
        Function<String, Re2> perl = pattern -> Re2.compile(utf8Slice(pattern), LIKE_PERL);
        assertRows(
                perl,
                find("abc", "xxabczz", true),
                lookingAt("abc", "abczz", true),
                lookingAt("abc", "xabc", false),
                matches("abc", "xxabczz", false),
                matches("abc", "abc", true),
                find("\\babc\\b", " abc ", true),
                find("\\babc\\b", "zabc ", false),
                matches(".", "a", true),
                matches(".", "\n", false));
        assertRows(
                pattern -> Re2.compile(utf8Slice(pattern), LATIN1),
                matches(".", "a", true),
                matches(".", "\n", false));
    }

    @Test
    public void testOperationsOnLongText()
    {
        // A word-number pair three times inside filler, or not at all, at 64 bytes and 32 KiB. The
        // text starts and ends with filler, so lookingAt and matches always fail. A new matcher and
        // a reused one find the same matches.
        Re2 pattern = Re2.compile(Slices.utf8Slice("([a-z]+)-([0-9]+)"));
        Slice rewrite = Slices.utf8Slice("\\1");
        RegexpMatcher reused = pattern.matcher(Slices.EMPTY_SLICE);
        for (int sourceLength : new int[] {64, 32_768}) {
            for (boolean match : new boolean[] {true, false}) {
                byte[] bytes = new byte[sourceLength];
                Arrays.fill(bytes, (byte) '.');
                if (match) {
                    for (int position : new int[] {sourceLength / 4, sourceLength / 2, sourceLength * 3 / 4}) {
                        System.arraycopy("abc-123".getBytes(StandardCharsets.UTF_8), 0, bytes, position, 7);
                    }
                }
                Slice source = Slices.wrappedBuffer(bytes);
                String description = sourceLength + (match ? " match" : " no match");
                assertThat(pattern.find(source)).as(description).isEqualTo(match);
                assertThat(pattern.lookingAt(source)).as(description).isFalse();
                assertThat(pattern.matches(source)).as(description).isFalse();
                assertThat(pattern.find(source, 1, source.length() - 1)).as(description).isEqualTo(match);
                assertThat(pattern.matchInto(source, CompiledPattern.Anchor.UNANCHORED, new int[6])).as(description).isEqualTo(match);
                assertThat(pattern.findResult(source) != null).as(description).isEqualTo(match);
                assertThat(pattern.replaceFirst(source, rewrite)).as(description).isNotNull();
                assertThat(pattern.replaceAll(source, rewrite).result()).as(description).isNotNull();
                assertThat(pattern.extract(source, rewrite) != null).as(description).isEqualTo(match);
                assertThat(pattern.matcher(source).find()).as(description).isEqualTo(match);
                assertThat(reused.reset(source).find()).as(description).isEqualTo(match);

                long newMatcherChecksum = matchBoundsChecksum(pattern.matcher(source));
                assertThat(matchBoundsChecksum(reused.reset(source))).as(description).isEqualTo(newMatcherChecksum);
                assertThat(newMatcherChecksum > 0).as(description).isEqualTo(match);
            }
        }
    }

    @Test
    public void testPerlCharacterClasses()
    {
        assertRows(
                pattern -> Re2.compile(utf8Slice(pattern), LIKE_PERL),
                find("\\d+", "abc123def", true),
                matches("\\d+", "123", true),
                find("\\d+", "abcdef", false),
                matches("[\\d]+", "123", true),
                find("[\\d]+", "a1b", true),
                matches("[\\d]+", "abc", false),
                matches("[^\\d]+", "abc", true),
                matches("[^\\d]+", "123", false),
                matches("\\D+", "abc", true),
                matches("\\D+", "123", false),
                matches("\\s+", " \t", true),
                find("\\s+", "x \t y", true),
                matches("\\s+", "x", false),
                // Vertical tab is not in \s.
                matches("\\s+", "\u000b", false),
                matches("\\S+", "abc", true),
                find("\\S+", " \t abc", true),
                matches("\\S+", " \t", false),
                matches("\\S+", "\u000b", true),
                matches("\\w+", "Az_09", true),
                find("\\w+", "--Az_09--", true),
                matches("\\w+", "-", false),
                matches("\\W+", "-", true),
                find("\\W+", "a-b", true),
                matches("\\W+", "a", false));
    }

    @Test
    public void testEmptyCharacterSets()
    {
        for (String pattern : List.of("[^\\S\\s]", "[^\\S[:space:]]", "[^\\D\\d]", "[^\\D[:digit:]]")) {
            assertThat(compile(pattern).matchInto(utf8Slice("abc"), CompiledPattern.Anchor.UNANCHORED, null)).as("pattern: %s", pattern).isFalse();
        }
        for (String pattern : List.of(
                "((((()))))[^\\S\\s]?",
                "((((()))))([^\\S\\s])?",
                "((((()))))([^\\S\\s]|[^\\S\\s])?",
                "((((()))))(([^\\S\\s]|[^\\S\\s])|)")) {
            assertThat(compile(pattern).findResult(Slices.EMPTY_SLICE)).as("pattern %s", pattern).isNotNull();
        }
    }

    @Test
    public void testMatchNumberPeculiarity()
    {
        Re2 re2 = compile("(foo)|(bar)|(baz)");
        assertGroups(re2.findResult(utf8Slice("foo")), "foo", null, null);
        assertGroups(re2.findResult(utf8Slice("bar")), null, "bar", null);
        assertGroups(re2.findResult(utf8Slice("baz")), null, null, "baz");
        assertThat(re2.find(utf8Slice("f"))).isFalse();

        assertGroups(compile("(foo)|hello").matchesResult(utf8Slice("hello")), (String) null);
    }

    @Test
    public void testMatch()
    {
        Re2 re2 = compile("((\\w+):([0-9]+))");
        int[] group = new int[8];

        assertThat(re2.matchInto(utf8Slice("zyzzyva"), CompiledPattern.Anchor.UNANCHORED, group)).isFalse();

        Slice text = utf8Slice("a chrisr:9000 here");
        assertThat(re2.matchInto(text, CompiledPattern.Anchor.UNANCHORED, group)).isTrue();
        assertThat(group).containsExactly(2, 13, 2, 13, 2, 8, 9, 13);

        MatchResult result = re2.findResult(text);
        assertGroups(result, "chrisr:9000", "chrisr", "9000");
        assertThat(result.parseInt(3)).isEqualTo(9000);
    }

    @Test
    public void testAnchorsAndPrefixes()
    {
        assertRows(
                TestRe2Semantics::compile,
                find("(?i)HELLO.*", "HELLO world", true),
                find("(?i)HELLO.*", "hello world", true),
                find("(?i)HELLO.*", "HeLLo world", true),
                find("(?i)HELLO.*", "HELL", false),
                find("(?i)HELLO.*", "xhello", true),
                find("^foobar.*", "foobar123", true),
                find("^foobar.*", "xfoobar", false),
                find("^foobar.*", "foo", false),
                matches("^foo$", "foo", true),
                find("^foo$", "afoo", false),
                find("^foo$", "foob", false),
                find("^foo", "foobar", true),
                find("^foo", "xfoo", false));
    }

    @Test
    public void testInlineFlagScope()
    {
        assertRows(
                TestRe2Semantics::compile,
                matches("(?i:a)b", "Ab", true),
                matches("(?i:a)b", "AB", false),
                matches("((?i)a)b", "Ab", true),
                matches("((?i)a)b", "AB", false),
                matches("(?i)ab", "AB", true),
                // As in Perl, the | after a directive still splits the whole pattern, so c stands
                // alone; Trino's Joni reads a(?i)b|c as a(?i:b|c), which requires the a.
                matches("a(?i)b|c", "C", true),
                matches("(?-i)a", "A", false),
                matches("(?i-m:a)", "A", true),
                matches("(?i-i)a", "A", false),
                matches("(?)", "", true));
    }

    @Test
    public void testPosixClasses()
    {
        for (Re2.Options options : List.of(Re2.Options.defaults(), Re2.Options.latin1())) {
            assertRows(
                    pattern -> Re2.compile(utf8Slice(pattern), options),
                    matches("[[:word:]]+", "09AZ_az", true),
                    find("[[:word:]]+", "-", false),
                    find("[[:word:]]+", "é", false),
                    matches("[[:^word:]]+", "-", true),
                    find("[[:^word:]]+", "A", false));
        }
        // An unterminated class name falls back to literals.
        assertRows(
                TestRe2Semantics::compile,
                matches("[[:foo1]", "1", true),
                matches("[[:foo1]", ":", true),
                matches("[[:foo1]", "]", false));
    }

    @Test
    public void testEmptyStringSubmatches()
    {
        // Ported from TEST(RE2, NullVsEmptyString) and TEST(RE2, NullVsEmptyStringSubmatches).
        assertThat(compile(".*").matches(Slices.wrappedBuffer(new byte[0]))).isTrue();
        Re2 optional = compile("(foo)?bar");
        assertGroups(optional.matchesResult(utf8Slice("bar")), (String) null);
        assertGroups(optional.matchesResult(utf8Slice("foobar")), "foo");

        MatchResult result = compile("()|(foo)").findResult(Slices.EMPTY_SLICE);
        assertThat(result).isNotNull();
        assertThat(result.groupSlice(0).length()).isZero();
        assertThat(result.groupSlice(1).length()).isZero();
        assertThat(result.groupSlice(2)).isNull();

        // Matching non-empty input through the empty branch, and leftmost-first alternation.
        assertGroups(compile("(foo|)bar").matchesResult(utf8Slice("bar")), "");
        assertGroups(compile("(foo|)bar").matchesResult(utf8Slice("foobar")), "foo");

        assertRows(
                TestRe2Semantics::compile,
                matches("a*", "", true),
                matches("a*", "a", true),
                matches("a*", "aaa", true),
                matches("a*", "b", false),
                find("a*", "b", true),
                matches("(|a)b", "b", true),
                matches("(|a)b", "ab", true),
                matches("(|a)b", "aab", false));
    }

    @Test
    public void testFullMatchEnd()
    {
        assertRows(
                TestRe2Semantics::compile,
                matches("fo|foo", "fo", true),
                matches("fo|foo", "foo", true),
                matches("fo|foo$", "fo", true),
                matches("fo|foo$", "foo", true),
                matches("foo$", "foo", true),
                matches("foo\\$", "foo$bar", false),
                matches("fo|bar", "fox", false),
                matches("(\\d+)", "x1001", false),
                matches("(\\d+)", "1001x", false),
                matches("[0-9a-f+.-]{5,}", "0abcd", true),
                matches("[0-9a-f+.-]{5,}", "0abcde", true),
                matches("[0-9a-f+.-]{5,}", "0abc", false),
                matches("foo|bar|[A-Z]", "foo", true),
                matches("foo|bar|[A-Z]", "bar", true),
                matches("foo|bar|[A-Z]", "X", true),
                matches("foo|bar|[A-Z]", "XY", false));
    }

    // Ported from TEST(RE2, RegexpToStringLossOfAnchor): anchors are kept in POSIX and Perl mode.
    @Test
    public void testRegexpToStringLossOfAnchor()
    {
        assertThat(format("^[a-c]at", Re2.Options.posix())).isEqualTo("^[a-c]at");
        assertThat(format("^[a-c]at", Re2.Options.defaults())).isEqualTo("(?-m:^)[a-c]at");
        assertThat(format("ca[t-z]$", Re2.Options.posix())).isEqualTo("ca[t-z]$");
        assertThat(format("ca[t-z]$", Re2.Options.defaults())).isEqualTo("ca[t-z](?-m:$)");
    }

    // Adapted from the InitNULL and LazyRE2 tests.
    @Test
    public void testInitialization()
    {
        assertThatThrownBy(() -> compile("(")).isInstanceOf(IllegalArgumentException.class);
        assertThat(compile("foo")).isNotNull();
        assertThat(Re2.Options.defaults().encoding()).isEqualTo(Re2.Options.Encoding.UTF8);
        assertThat(Re2.Options.latin1().encoding()).isEqualTo(Re2.Options.Encoding.LATIN1);
    }

    @Test
    public void testLargeInputsDoNotUseJavaRecursion()
    {
        Re2 re = Re2.compile(utf8Slice("([a-zA-Z0-9]|-)+(\\.([a-zA-Z0-9]|-)+)*(\\.)?"));
        for (String unit : List.of(".", "a", "a.", "ab.", "abc.")) {
            re.matches(utf8Slice(unit.repeat(15 * 1024).substring(0, 15 * 1024)));
        }
    }

    @Test
    public void testQuotedCaseInsensitiveLiterals()
    {
        // Expected matches verified with the pinned native RE2 golden runner.
        for (String literal : List.of("K", "k", "é", "É")) {
            String folded = switch (literal) {
                case "K" -> "k";
                case "k" -> "K";
                case "é" -> "É";
                default -> "é";
            };
            for (String suffix : List.of("", "+", "{2}")) {
                Slice input = utf8Slice(suffix.equals("{2}") ? folded.repeat(2) : folded);
                Re2 quoted = Re2.compile(utf8Slice("(?i)\\Q" + literal + "\\E" + suffix));
                assertThat(quoted.matches(input)).as(literal + suffix).isTrue();
                assertThat(quoted.findResult(input).groupSlice(0)).isEqualTo(input);
                assertThat(Re2.compile(utf8Slice("\\Q" + literal + "\\E" + suffix),
                        Re2.Options.defaults().setCaseSensitive(false)).matches(input)).isTrue();
            }
        }
        for (String literal : List.of("K", "k")) {
            Re2 latin1 = Re2.compile(
                    utf8Slice("(?i)\\Q" + literal + "\\E+"),
                    Re2.Options.defaults().setEncoding(Re2.Options.Encoding.LATIN1));
            assertThat(latin1.matches(utf8Slice("kK"))).isTrue();
        }
        assertRows(
                TestRe2Semantics::compile,
                matches("(?i)\\Qé\\E", "e", false),
                matches("(?i)\\QK\\E(?-i:k)", "kk", true),
                matches("(?i)\\QK\\E(?-i:k)", "kK", false));
    }

    @Test
    public void testCaseInsensitiveMatchAndMatcher()
    {
        Slice text = utf8Slice("A fish named *Wanda*");
        Re2 re = compile("(?i)([wand]{5})");
        assertGroups(re.findResult(text), "Wanda");

        RegexpMatcher matcher = re.matcher(Slices.wrappedBuffer(text.byteArray(), text.byteArrayOffset(), text.length()));
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group(1).toStringUtf8()).isEqualTo("Wanda");
    }

    @Test
    public void testLatin1FoldsOnlyAsciiLetters()
    {
        // Upstream RE2 folds only ASCII letters in Latin-1 mode, so (?i)Ñ does not match ñ.
        Re2 re2 = Re2.compile(latin1("(?i)Ñ"), Re2.Options.latin1());
        assertThat(re2.find(latin1("Ñ"))).isTrue();
        assertThat(re2.count(latin1("Ñ"))).isEqualTo(1);
        assertThat(re2.find(latin1("ñ"))).isFalse();
        assertThat(re2.count(latin1("ñ"))).isZero();
    }

    @Test
    public void testAsciiLetterPairsStayPairsInAlternations()
    {
        // Upstream RE2's alternation factoring folds a merged [Kk] by its whole orbit, so there
        // [Kk]|x matches the Kelvin sign. Regulator merges an explicit pair as written, and an
        // impossible alternative leaves the explicit pair unchanged.
        assertRows(
                TestRe2Semantics::compile,
                matches("[Kk]|x", "\u212A", false),
                matches("[Ss]|x", "\u017F", false),
                matches("[Kk]|\\P{Any}", "\u212A", false),
                matches("(?i)k|x", "\u212A", true),
                matches("(?i:k)|[Kk]", "\u212A", true));
    }

    @Test
    public void testUnicodeClasses()
    {
        String han = "\u8b5a";
        String yong = "\u6c38";
        String feng = "\u92b0";
        String str = "ABCDEFGHI" + han + yong + feng;

        // Each character against \p{L}, \p{Lu}, \p{Ll}, \P{L}, \P{Lu}, and \P{Ll}.
        String[] classes = {"\\p{L}", "\\p{Lu}", "\\p{Ll}", "\\P{L}", "\\P{Lu}", "\\P{Ll}"};
        for (String character : List.of("A", han, yong, feng)) {
            boolean[] expected = character.equals("A")
                    ? new boolean[] {true, true, false, false, false, true}
                    : new boolean[] {true, false, false, false, true, true};
            for (int i = 0; i < classes.length; i++) {
                assertThat(compile(classes[i]).matches(utf8Slice(character))).as("%s %s", character, classes[i]).isEqualTo(expected[i]);
            }
        }

        assertGroups(compile("(.).*?(.).*?(.)").findResult(utf8Slice(str)), "A", "B", "C");
        assertGroups(compile("(.).*?([\\p{L}]).*?(.)").findResult(utf8Slice(str)), "A", "B", "C");
        assertThat(compile("\\P{L}").find(utf8Slice(str))).isFalse();
        assertGroups(compile("(.).*?([\\p{Lu}]).*?(.)").findResult(utf8Slice(str)), "A", "B", "C");
        assertThat(compile("[^\\p{Lu}\\p{Lo}]").find(utf8Slice(str))).isFalse();
        assertGroups(compile(".*(.).*?([\\p{Lu}\\p{Lo}]).*?(.)").findResult(utf8Slice(str)), han, yong, feng);
    }

    // RE2 has upstream's groups over Regulator's Unicode data: General_Category values, their major
    // classes, Scripts.txt scripts by long name, and Any, all matched exactly. Garay is from Unicode
    // 16.0, after upstream's 15.1 tables.
    @Test
    public void testUnicodeGroupNamesAreUpstreamGroups()
    {
        assertRows(
                TestRe2Semantics::compile,
                matches("\\pL", "\u03b1", true),
                matches("\\p{Greek}", "\u03b1", true),
                matches("\\p{^Greek}", "\u03b1", false),
                matches("\\PL", "\u03b1", false),
                matches("\\P{Greek}", "\u03b1", false),
                matches("\\P{^Greek}", "\u03b1", true),
                matches("[\\p{Greek}\\d]", "\u03b1", true),
                matches("\\p{Garay}", "\ud803\udd4a", true),
                // Unassigned U+0378 is in Any but in no category, so C is only Cc, Cf, Co, and Cs.
                matches("\\p{Any}", "\u0378", true),
                matches("\\p{Any}", "\udbff\udfff", true),
                matches("\\p{C}", "\u0378", false),
                matches("\\p{C}", "\u0000", true),
                matches("\\p{C}", "\ue000", true));

        for (String name : new String[] {"greek", "GREEK", "Grek", "IsGreek", "InGreek", "Letter", "Cn", "LC", "Unknown", "L&", "any", "IsAlphabetic", "javaLowerCase"}) {
            String group = "\\p{" + name + "}";
            assertThatThrownBy(() -> compile(group))
                    .as(group)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception -> {
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_CHAR_RANGE);
                        assertThat(exception.invalidPatternSegment().toStringUtf8()).isEqualTo(group);
                    });
        }
    }

    @Test
    public void testUtf8()
    {
        // 日本語, and a pattern of a dot, 本, and a dot.
        Slice text = Slices.wrappedBuffer(new byte[] {
                (byte) 0xE6, (byte) 0x97, (byte) 0xA5,
                (byte) 0xE6, (byte) 0x9C, (byte) 0xAC,
                (byte) 0xE8, (byte) 0xAA, (byte) 0x9E,
        });
        Slice utf8Pattern = Slices.wrappedBuffer(new byte[] {'.', (byte) 0xE6, (byte) 0x9C, (byte) 0xAC, '.'});
        Re2.Options latin1 = Re2.Options.latin1();
        Re2.Options utf8 = Re2.Options.defaults();

        assertThat(Re2.compile(utf8Slice("........."), latin1).matches(text)).isTrue();
        assertThat(Re2.compile(utf8Slice("..."), utf8).matches(text)).isTrue();
        assertThat(Re2.compile(utf8Slice("(.)"), latin1).findResult(text).groupSlice(1).getBytes()).isEqualTo(new byte[] {(byte) 0xE6});
        assertThat(Re2.compile(utf8Slice("(.)"), utf8).findResult(text).groupSlice(1).getBytes()).isEqualTo(new byte[] {(byte) 0xE6, (byte) 0x97, (byte) 0xA5});
        assertThat(Re2.compile(text.copy(), latin1).matches(text)).isTrue();
        assertThat(Re2.compile(text.copy(), utf8).matches(text)).isTrue();
        assertThat(Re2.compile(utf8Pattern, latin1).matches(text)).isFalse();
        assertThat(Re2.compile(utf8Pattern, utf8).matches(text)).isTrue();
    }

    @Test
    public void testUngreedyUtf8()
    {
        for (Re2.Options options : List.of(Re2.Options.latin1(), Re2.Options.defaults())) {
            assertRows(
                    pattern -> Re2.compile(utf8Slice(pattern), options),
                    matches("\\w+X", "a aX", false),
                    matches("(?U)\\w+X", "a aX", false));
        }
    }

    @Test
    public void testLatin1HighByteFusedPrefix()
    {
        byte[] prefix = {(byte) 0xE9, (byte) 0xF1};
        byte[] pattern = concatenate(prefix, "([0-9]+)".getBytes(StandardCharsets.ISO_8859_1));
        Re2 re2 = Re2.compile(Slices.wrappedBuffer(pattern), Re2.Options.latin1());

        byte[] padding = new byte[1_100];
        Arrays.fill(padding, (byte) 'x');
        byte[] rejectedCandidate = concatenate(prefix, new byte[] {'x', ' '});
        byte[] match = concatenate(prefix, new byte[] {'1', '2'});
        Slice text = Slices.wrappedBuffer(concatenate(padding, rejectedCandidate, match));

        MatchResult result = re2.findResult(text);
        assertThat(result).isNotNull();
        assertThat(result.start(0)).isEqualTo(padding.length + rejectedCandidate.length);
        assertThat(result.end(0)).isEqualTo(text.length());
        assertThat(result.groupSlice(1).getBytes()).containsExactly((byte) '1', (byte) '2');

        assertThat(re2.findResult(Slices.wrappedBuffer(concatenate(padding, rejectedCandidate)))).isNull();
    }

    @Test
    public void testFusedPrefixWithMalformedUtf8Haystack()
    {
        byte[] prefix = "Шерлок Холмс".getBytes(StandardCharsets.UTF_8);
        Re2 re2 = Re2.compile(utf8Slice("Шерлок Холмс([0-9]+)"));
        byte[] padding = new byte[1_100];
        Arrays.fill(padding, (byte) 'x');
        byte[] malformed = {(byte) 0xFF, (byte) 0xC2, (byte) 0xE0, (byte) 0x80, (byte) 0xF0, (byte) 0x80, (byte) 0x80};
        byte[] rejectedCandidate = concatenate(prefix, new byte[] {'x'});
        byte[] match = concatenate(prefix, new byte[] {'4', '2'});
        Slice text = Slices.wrappedBuffer(concatenate(padding, malformed, rejectedCandidate, malformed, match));

        MatchResult result = re2.findResult(text);
        assertThat(result).isNotNull();
        assertThat(result.start(0)).isEqualTo(padding.length + malformed.length + rejectedCandidate.length + malformed.length);
        assertThat(result.end(0)).isEqualTo(text.length());

        assertThat(re2.findResult(Slices.wrappedBuffer(concatenate(padding, malformed, rejectedCandidate, malformed)))).isNull();
    }

    private enum Operation
    {
        FIND, LOOKING_AT, MATCHES
    }

    private record Row(String pattern, String input, Operation operation, boolean expected) {}

    private static Row find(String pattern, String input, boolean expected)
    {
        return new Row(pattern, input, Operation.FIND, expected);
    }

    private static Row lookingAt(String pattern, String input, boolean expected)
    {
        return new Row(pattern, input, Operation.LOOKING_AT, expected);
    }

    private static Row matches(String pattern, String input, boolean expected)
    {
        return new Row(pattern, input, Operation.MATCHES, expected);
    }

    private static void assertRows(Function<String, Re2> compiler, Row... rows)
    {
        for (Row row : rows) {
            Re2 re2 = compiler.apply(row.pattern());
            Slice input = utf8Slice(row.input());
            boolean actual = switch (row.operation()) {
                case FIND -> re2.find(input);
                case LOOKING_AT -> re2.lookingAt(input);
                case MATCHES -> re2.matches(input);
            };
            assertThat(actual).as("%s %s %s", row.pattern(), row.operation(), row.input()).isEqualTo(row.expected());
        }
    }

    /// Requires a match whose groups from 1 on hold `groups`, with null for a group that did not
    /// participate.
    private static void assertGroups(MatchResult result, String... groups)
    {
        assertThat(result).isNotNull();
        for (int group = 1; group <= groups.length; group++) {
            assertThat(result.groupUtf8(group)).as("group %s", group).isEqualTo(groups[group - 1]);
        }
    }

    private static long matchBoundsChecksum(RegexpMatcher matcher)
    {
        long checksum = 0;
        while (matcher.find()) {
            checksum += matcher.start() + matcher.end();
        }
        return checksum;
    }

    private static Re2 compile(String pattern)
    {
        return Re2.compile(utf8Slice(pattern), Re2.Options.defaults());
    }

    private static Slice latin1(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String format(String pattern, Re2.Options options)
    {
        return RegexpToString.toString(RegexpParser.parse(utf8Slice(pattern), options.parseFlags()).regexp());
    }

    private static byte[] concatenate(byte[]... arrays)
    {
        byte[] result = new byte[Arrays.stream(arrays).mapToInt(array -> array.length).sum()];
        int offset = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, result, offset, array.length);
            offset += array.length;
        }
        return result;
    }
}
