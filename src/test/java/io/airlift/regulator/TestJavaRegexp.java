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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.regulator.TestingEngineAgreement.truncatedLeads;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static org.assertj.core.api.Assertions.assertThat;

public class TestJavaRegexp
{
    // Every text of up to four bytes over an ASCII word byte, an ASCII non-word byte, LF, both
    // bytes of ², both bytes of a combining acute accent, and both bytes of ж.
    private static final List<byte[]> WORD_BOUNDARY_TEXTS = TestingEngineAgreement.shortTexts(
            (byte) 'a', (byte) ' ', (byte) '\n', (byte) 0xC2, (byte) 0xB2, (byte) 0xCC, (byte) 0x81, (byte) 0xD0, (byte) 0xB6);

    @Test
    public void testCaptureResultsUseUtf8ByteOffsets()
    {
        String patternText = "(?<money>💰)(é)?";
        String inputText = "a💰éb";

        JavaRegexp regexp = JavaRegexp.compile(utf8Slice(patternText));
        MatchResult result = regexp.findResult(utf8Slice(inputText));

        Matcher jdkMatcher = Pattern.compile(patternText).matcher(inputText);
        assertThat(jdkMatcher.find()).isTrue();
        assertThat(result).isNotNull();
        assertThat(result.groupCount()).isEqualTo(jdkMatcher.groupCount());
        assertThat(regexp.capturingGroupCount()).isEqualTo(jdkMatcher.groupCount());
        assertThat(regexp.namedCapturingGroups()).containsEntry("money", 1);

        for (int group = 0; group <= jdkMatcher.groupCount(); group++) {
            assertThat(result.start(group)).isEqualTo(utf8Offset(inputText, jdkMatcher.start(group)));
            assertThat(result.end(group)).isEqualTo(utf8Offset(inputText, jdkMatcher.end(group)));
            assertThat(result.groupUtf8(group)).isEqualTo(jdkMatcher.group(group));
        }
        assertThat(result.groupUtf8("money")).isEqualTo("💰");
    }

    @Test
    public void testParse()
    {
        Slice pattern = utf8Slice("(?<word>\\w+)(b)?(?<never>[a&&b])");
        PatternInfo info = JavaRegexp.parse(pattern);
        assertThat(info.capturingGroupCount()).isEqualTo(3);
        assertThat(info.namedCapturingGroups()).isEqualTo(Map.of("word", 1, "never", 3));
        assertThat(info.capturingGroupNames()).isEqualTo(Map.of(1, "word", 3, "never"));

        JavaRegexp compiled = JavaRegexp.compile(pattern);
        assertThat(info.capturingGroupCount()).isEqualTo(compiled.capturingGroupCount());
        assertThat(info.namedCapturingGroups()).isEqualTo(compiled.namedCapturingGroups());
        assertThat(info.capturingGroupNames()).isEqualTo(compiled.capturingGroupNames());

        PatternInfo comments = JavaRegexp.parse(utf8Slice("#(ignored)\n(a)"), JavaRegexp.Options.defaults().setComments(true));
        assertThat(comments.capturingGroupCount()).isEqualTo(1);
        assertThat(comments.namedCapturingGroups()).isEmpty();

        // Capture metadata compares by value.
        assertThat(JavaRegexp.parse(utf8Slice("(?<word>\\w)(b)(?<never>c)"))).isEqualTo(info).hasSameHashCodeAs(info);
        assertThat(comments).isNotEqualTo(info);
        assertThat(JavaRegexp.parse(utf8Slice("(a)(b)"))).isNotEqualTo(JavaRegexp.parse(utf8Slice("(a)(b)(c)")));
        assertThat(JavaRegexp.parse(utf8Slice("(?<x>a)"))).isNotEqualTo(JavaRegexp.parse(utf8Slice("(?<y>a)")));
    }

    @Test
    public void testLiteralMode()
    {
        JavaRegexp regexp = JavaRegexp.compile(
                utf8Slice("[a]+"),
                JavaRegexp.Options.defaults().setLiteral(true));

        assertThat(regexp.matches(utf8Slice("[a]+"))).isTrue();
        assertThat(regexp.matches(utf8Slice("aaa"))).isFalse();
    }

    @Test
    public void testCaseInsensitiveLiteralMode()
    {
        JavaRegexp regexp = JavaRegexp.compile(
                utf8Slice("[k]+"),
                JavaRegexp.Options.defaults()
                        .setLiteral(true)
                        .setCaseInsensitive(true)
                        .setUnicodeCase(true));

        assertThat(regexp.matches(utf8Slice("[K]+"))).isTrue();
    }

    @Test
    public void testOptionsMatchJdkFlags()
    {
        assertMatchesJdk(
                "^élan.$",
                "ÉLAN\n",
                JavaRegexp.Options.defaults()
                        .setCaseInsensitive(true)
                        .setUnicodeCase(true)
                        .setMultiline(true)
                        .setDotMatchesNewline(true),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.MULTILINE | Pattern.DOTALL);
        assertMatchesJdk(
                "^b$",
                "a\rb\rc",
                JavaRegexp.Options.defaults()
                        .setMultiline(true)
                        .setUnixLines(true),
                Pattern.MULTILINE | Pattern.UNIX_LINES);
        assertMatchesJdk(
                "\\w+ # identifier",
                "élan",
                JavaRegexp.Options.defaults()
                        .setComments(true)
                        .setUnicodeCharacterClasses(true),
                Pattern.COMMENTS | Pattern.UNICODE_CHARACTER_CLASS);
    }

    @Test
    public void testNamedGroupThatCannotMatch()
    {
        // Simplification removes the branch that can never match, but its group keeps its name.
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice("(?<x>a)[a&&b]|b"));
        assertThat(regexp.capturingGroupCount()).isEqualTo(1);
        assertThat(regexp.namedCapturingGroups()).isEqualTo(Map.of("x", 1));

        MatchResult result = regexp.matchesResult(utf8Slice("b"));
        assertThat(result).isNotNull();
        assertThat(result.groupUtf8("x")).isNull();
    }

    @Test
    public void testFinalTerminatorMatchBounds()
    {
        String inputText = "abc\r\n";
        MatchResult result = JavaRegexp.compile(utf8Slice("abc$")).findResult(utf8Slice(inputText));

        Matcher jdkMatcher = Pattern.compile("abc$").matcher(inputText);
        assertThat(jdkMatcher.find()).isTrue();
        assertThat(result).isNotNull();
        assertThat(result.start()).isEqualTo(utf8Offset(inputText, jdkMatcher.start()));
        assertThat(result.end()).isEqualTo(utf8Offset(inputText, jdkMatcher.end()));
    }

    // Properties, word boundaries, and character names hold Unicode 18.0 data on every JVM. Unicode
    // 18.0 added U+0558 MODIFIER LETTER ARMENIAN SMALL EH, a letter, and the Seal script, which
    // starts at U+3D000.
    @Test
    public void testNamedCaptureOperationsOnLongText()
    {
        // A named word-number pair in the middle of filler, or none, at 64 bytes and 32 KiB. The
        // text starts and ends with filler, so lookingAt and matches always fail.
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice("(?<word>[a-z]+)-(?<number>[0-9]+)"));
        for (int sourceLength : new int[] {64, 32_768}) {
            for (boolean match : new boolean[] {true, false}) {
                byte[] bytes = new byte[sourceLength];
                Arrays.fill(bytes, (byte) '.');
                if (match) {
                    byte[] pair = "abc-123".getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(pair, 0, bytes, sourceLength / 2, pair.length);
                }
                Slice source = wrappedBuffer(bytes);
                String description = sourceLength + (match ? " match" : " no match");
                assertThat(regexp.find(source)).as(description).isEqualTo(match);
                assertThat(regexp.lookingAt(source)).as(description).isFalse();
                assertThat(regexp.matches(source)).as(description).isFalse();
                assertThat(regexp.find(source, 1, source.length() - 1)).as(description).isEqualTo(match);
                assertThat(regexp.findInto(source, new int[6])).as(description).isEqualTo(match);
                assertThat(regexp.findResult(source) != null).as(description).isEqualTo(match);
                assertThat(regexp.matcher(source).find()).as(description).isEqualTo(match);
            }
        }
    }

    @Test
    public void testUnicode18DataOnEveryJvm()
    {
        assertThat(JavaRegexp.compile(utf8Slice("\\p{L}")).matches(utf8Slice("\u0558"))).isTrue();
        assertThat(JavaRegexp.compile(utf8Slice("(?U)\\b\u0558\\b")).find(utf8Slice("\u0558"))).isTrue();
        assertThat(JavaRegexp.compile(utf8Slice("\\N{MODIFIER LETTER ARMENIAN SMALL EH}")).matches(utf8Slice("\u0558"))).isTrue();
        assertThat(JavaRegexp.compile(utf8Slice("\\p{IsSeal}")).matches(utf8Slice("\uD8B4\uDC00"))).isTrue();
    }

    // Regulator gives JDK 26's case-insensitive results on every JVM. JDK 25 misses these matches or
    // rejects the pattern, and the differential tests must agree with JDK 25, so they leave these
    // cases out. ß matches capital sharp S U+1E9E, also in a class and before an empty
    // intersection, which keeps ß because JDK 26 stores it apart from the class's other Latin-1
    // members. A case-insensitive range also matches a character whose upper case, or the lower
    // case of its upper case, is one of the range's closing characters.
    @Test
    public void testJdk26CaseMatchesOnEveryJvm()
    {
        for (String pattern : List.of("(?iu)ß", "(?iu)[ß]", "(?iu)[āß&&]")) {
            assertThat(JavaRegexp.compile(utf8Slice(pattern)).matches(utf8Slice("ẞ")))
                    .as("%s against ẞ", pattern)
                    .isTrue();
        }
        assertRangeMatches("ς-ς", "σ", "Σ");
        assertRangeMatches("\\x{212A}-\\x{212A}", "K", "k");
        assertRangeMatches("\\x{1FD2}-\\x{1FE4}", "\u0390", "\u03B0");
        assertRangeMatches("\\x{FB05}-\\x{FB05}", "\uFB06");
        assertRangeMatches("\\x{1E9E}-\\x{1E9E}", "ß");
        assertRangeMatches("\\x{130}-\\x{130}", "i", "I", "ı");
        assertRangeMatches("\\x{131}-\\x{131}", "I", "i");
        assertThat(JavaRegexp.compile(utf8Slice("(?iu)[\\x{131}-\\x{131}]")).matches(utf8Slice("İ")))
                .as("(?iu)[\\x{131}-\\x{131}] against İ")
                .isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("matchCases")
    public void testSupportedSubsetMatchesJdk(MatchCase matchCase)
    {
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice(matchCase.pattern()));
        Pattern jdkPattern = Pattern.compile(matchCase.pattern());

        boolean actual = switch (matchCase.operation()) {
            case FIND -> regexp.find(utf8Slice(matchCase.input()));
            case LOOKING_AT -> regexp.lookingAt(utf8Slice(matchCase.input()));
            case MATCHES -> regexp.matches(utf8Slice(matchCase.input()));
        };
        boolean expected = switch (matchCase.operation()) {
            case FIND -> jdkPattern.matcher(matchCase.input()).find();
            case LOOKING_AT -> jdkPattern.matcher(matchCase.input()).lookingAt();
            case MATCHES -> jdkPattern.matcher(matchCase.input()).matches();
        };

        assertThat(actual).isEqualTo(expected).isEqualTo(matchCase.expected());
    }

    @Test
    public void testWordBoundariesRunOnDfaAndOnePass()
    {
        // Java's \b and \B decode the character on each side, and a nonspacing mark after a
        // letter or digit counts as a word character. The forward DFA decides them from a lead
        // byte whose characters share one class, and otherwise from the text, as the reverse DFA
        // does, and quits only on malformed text; OnePass evaluates them as BitState does. Both
        // run over text with ², a combining acute accent, ж, and their bytes alone.
        Slice text = utf8Slice("x foo bar");
        JavaRegexp words = JavaRegexp.compile(utf8Slice("\\bfoo\\b"));
        assertThat(words.findInto(text, new int[2])).isTrue();
        assertThat(words.forwardProgramForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNotNull();

        for (String pattern : List.of("\\ba\\b", "\\B", "a\\b", "\\b", "(?U)\\b", "(?U)\\B")) {
            Prog forward = compileJavaProgram(pattern, false);
            assertThat(forward.hasDfaUnsupportedAssertions()).as(pattern).isFalse();
            TestingEngineAgreement.assertDfaAgreesWithNfa(pattern, forward, compileJavaProgram(pattern, true), WORD_BOUNDARY_TEXTS, "Java");
        }
        for (Map.Entry<String, Integer> entry : Map.of("(a+)\\b( *)", 6, "\\B(.)", 4, "(?U)\\b(.)\\b", 4).entrySet()) {
            Prog program = compileJavaProgram(entry.getKey(), false);
            assertThat(program.isOnePass()).as(entry.getKey()).isTrue();
            TestingEngineAgreement.assertOnePassAgreesWithBitStateOrNfa(entry.getKey(), program, entry.getValue(), WORD_BOUNDARY_TEXTS, "Java");
        }

        // Each pattern, compiled once, finds what the JDK finds beside characters outside ASCII,
        // and its forward DFA ends the first match without quitting.
        assertDfaFindsJdkSpans("(?U)\\b\\w+\\b", "жж жж", "a\u0301 ١ a‿b", "☃foo☃");
        assertDfaFindsJdkSpans("\\bfoo\\b", "☃foo☃", "foo—", "жfooж");
        assertDfaFindsJdkSpans("foo\\b", "foo☃", "fooж", "foo\u0301");
        assertDfaFindsJdkSpans("(?U)foo\\b", "foo☃", "fooж");
        assertDfaFindsJdkSpans("a|é\\b", "aé", "éa");
    }

    @Test
    public void testWordBoundaryCursorFollowsQuitStreak()
    {
        // A matcher's group-zero forward cursor runs the same DFA and follows the quit streak: each
        // find whose cursor quits after a Cyrillic lead with no character counts once, at the limit
        // later finds skip the cursor until a reset, and a find the cursor completes ends the
        // streak. Beside 中 the DFA decides the boundary, and the streak never starts.
        JavaRegexp endsInN = JavaRegexp.compile(utf8Slice("\\b\\w+n\\b"));
        assertQuitStreaks(endsInN, "#an ".repeat(8) + "an ".repeat(4), List.of(1, 2, 3, 4, 4, 4, 4, 4, 4, 4, 4, 4));
        assertQuitStreaks(endsInN, ("#an " + "an ".repeat(3)).repeat(8), IntStream.range(0, 32).mapToObj(find -> find % 4 == 0 ? 1 : 0).toList());
        assertQuitStreaks(endsInN, "中an ".repeat(8), IntStream.range(0, 8).mapToObj(_ -> 0).toList());

        // A cursor search that completes without a match ends the streak too.
        RegexpMatcher matcher = endsInN.matcher(truncatedLeads("#an n1 "));
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.dfaQuitStreak()).isEqualTo(1);
        assertThat(matcher.find()).isFalse();
        assertThat(matcher.dfaQuitStreak()).isZero();
        assertThat(matcher.groupZeroForwardCursorInitializedForDiagnostics()).isTrue();

        // Where the cursor finds a match, the tagged DFA picks its branch beside é, and the streak
        // never starts.
        JavaRegexp branches = JavaRegexp.compile(utf8Slice("(a)|(a\\b)"));
        assertThat(branches.taggedAlternationProgramForDiagnostics()).isNotNull();
        assertQuitStreaks(branches, "aé".repeat(6), List.of(0, 0, 0, 0, 0, 0));
    }

    @Test
    public void testWordBoundaryWalksEachMarkRunOnce()
    {
        // A nonspacing mark's base is the letter or digit before its run of marks, which every
        // position inside the run shares, so \b reads back over the run only at its last mark.
        int marks = 2048;
        for (String prefix : List.of("", "a", " ")) {
            Slice text = utf8Slice(prefix + "\u0301".repeat(marks) + " ".repeat(100));
            assertThat(EmptyOp.javaBoundaryBaseStepsForDiagnostics(text)).as("prefix [%s]", prefix).isLessThan(4 * marks);
        }
    }

    @Test
    public void testFinalTerminatorAnchorsRunOnOnePass()
    {
        // Java's $ and \Z read the line terminator after the position, which OnePass evaluates as
        // BitState does, over text with CR, LF, and U+0085 and its bytes alone.
        List<byte[]> texts = TestingEngineAgreement.shortTexts((byte) 'a', (byte) 'A', (byte) ';', (byte) '\r', (byte) '\n', (byte) 0xC2, (byte) 0x85);
        for (Map.Entry<String, Integer> entry : Map.of("^(a+)$", 4, "^([A-Z]+);([^;]*)$", 6, "^(a*)(\\n??)$", 6, "^(a+)(\\r??)(\\n??)$", 8, "^(a*?)\\Z", 4).entrySet()) {
            Prog program = compileJavaProgram(entry.getKey(), false);
            assertThat(program.isOnePass()).as(entry.getKey()).isTrue();
            TestingEngineAgreement.assertOnePassAgreesWithBitStateOrNfa(entry.getKey(), program, entry.getValue(), texts, "Java");
        }

        // The capture search of the Unicode character data line benchmark runs on OnePass, not
        // BitState; of the patterns above, only `^(a+)$` and `^([A-Z]+);([^;]*)$` take a scan plan
        // instead.
        TestingEngineAgreement.assertUnicodeDataLineRunsOnOnePass(JavaRegexp.compile(utf8Slice("^" + TestingEngineAgreement.UNICODE_DATA_LINE_FIELDS))::matcher);
    }

    @Test
    public void testUnixLinesFinalLineEndRunsReverseDfa()
    {
        // Under UNIX_LINES, `$` and `\Z` match only at the end or before a final line feed, so a
        // find runs, from the input end, the reverse DFA of the pattern with them lowered to an
        // optional line feed and the end of text. Over 32 KiB of text it rejects an input that
        // ends in no match and finds the match that ends one, as the JDK does, and group zero
        // comes from it alone: the NFA, BitState, and OnePass never run.
        String filler = "the quick brown fox jumps over the lazy dog, ".repeat(745);
        for (String pattern : List.of("(?d)\\w$", "(?d)\\w\\Z", "(?d)[XYZ]ABCDEFGHIJKLMNOPQRSTUVWXYZ$")) {
            JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
            Pattern jdk = Pattern.compile(pattern);
            for (String end : List.of("!", "!\n", "XABCDEFGHIJKLMNOPQRSTUVWXYZ", "XABCDEFGHIJKLMNOPQRSTUVWXYZ\n")) {
                String description = "%s ending %s".formatted(pattern, end.replace("\n", "\\n"));
                Slice input = utf8Slice(filler + end);
                Matcher expected = jdk.matcher(filler + end);
                boolean found = expected.find();
                assertThat(regexp.find(input)).as(description).isEqualTo(found);
                RegexpMatcher matcher = regexp.matcher(input, 0);
                assertThat(matcher.find()).as(description).isEqualTo(found);
                if (found) {
                    assertThat(matcher.start()).as(description).isEqualTo(expected.start());
                    assertThat(matcher.end()).as(description).isEqualTo(expected.end());
                    assertThat(matcher.find()).as(description).isEqualTo(expected.find());
                }
                assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).as(description).isFalse();
                assertThat(matcher.bitStateWorkspaceInitializedForDiagnostics()).as(description).isFalse();
                assertThat(matcher.onePassWorkspaceInitializedForDiagnostics()).as(description).isFalse();
            }
            assertThat(regexp.reverseProgramIfComputedForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH)).as(pattern).isNotNull();
        }

        // The whole-line pattern of a grep, whose lines have no line feed, is anchored at both
        // ends, so the reverse DFA reads the line back to its start and finds it whole, which
        // answers a boolean call and writes group zero alone.
        JavaRegexp wholeLine = JavaRegexp.compile(utf8Slice("(?d)^.*$"));
        for (String line : List.of("", "fn main() {", "    let answer = 42;", "}")) {
            Slice input = utf8Slice(line);
            long booleanMatches = CompiledPattern.finalLineReverseBooleanMatchCountForDiagnostics();
            assertThat(wholeLine.find(input)).as(line).isTrue();
            assertThat(CompiledPattern.finalLineReverseBooleanMatchCountForDiagnostics() - booleanMatches).as(line).isEqualTo(1);
            RegexpMatcher matcher = wholeLine.matcher(input, 0);
            long groupZeroMatches = CompiledPattern.finalLineReverseGroupZeroMatchCountForDiagnostics();
            assertThat(matcher.find()).as(line).isTrue();
            assertThat(CompiledPattern.finalLineReverseGroupZeroMatchCountForDiagnostics() - groupZeroMatches).as(line).isEqualTo(1);
            assertThat(matcher.start()).as(line).isZero();
            assertThat(matcher.end()).as(line).isEqualTo(input.length());
            assertThat(matcher.onePassWorkspaceInitializedForDiagnostics()).as(line).isFalse();
        }
        assertThat(wholeLine.reverseProgramIfComputedForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH)).isNotNull();
    }

    // Finds every match in `text`, with each # read as 0xD0, a Cyrillic lead with no character
    // after it, which Java reads as one character that is not a word character, as the JDK reads #.
    private static void assertQuitStreaks(JavaRegexp pattern, String text, List<Integer> expectedStreaks)
    {
        RegexpMatcher matcher = pattern.matcher(truncatedLeads(text));
        Matcher jdkMatcher = Pattern.compile(pattern.pattern().toStringUtf8()).matcher(text);
        List<Integer> streaks = new ArrayList<>();
        while (matcher.find()) {
            assertThat(jdkMatcher.find()).isTrue();
            for (int group = 0; group <= jdkMatcher.groupCount(); group++) {
                assertThat(matcher.start(group)).isEqualTo(utf8Offset(text, jdkMatcher.start(group)));
                assertThat(matcher.end(group)).isEqualTo(utf8Offset(text, jdkMatcher.end(group)));
            }
            streaks.add(matcher.dfaQuitStreak());
        }
        assertThat(jdkMatcher.find()).isFalse();
        assertThat(streaks).isEqualTo(expectedStreaks);
        assertThat(matcher.groupZeroForwardCursorInitializedForDiagnostics()).isTrue();
    }

    private static void assertDfaFindsJdkSpans(String pattern, String... texts)
    {
        JavaRegexp compiled = JavaRegexp.compile(utf8Slice(pattern));
        Prog forward = compileJavaProgram(pattern, false);
        for (String text : texts) {
            Matcher jdkMatcher = Pattern.compile(pattern).matcher(text);
            RegexpMatcher matcher = compiled.matcher(utf8Slice(text));
            String description = "%s on %s".formatted(pattern, text);
            long firstEnd = Dfa.SEARCH_NO_MATCH;
            while (jdkMatcher.find()) {
                assertThat(matcher.find()).as(description).isTrue();
                assertThat(matcher.start()).as(description).isEqualTo(utf8Offset(text, jdkMatcher.start()));
                assertThat(matcher.end()).as(description).isEqualTo(utf8Offset(text, jdkMatcher.end()));
                if (firstEnd == Dfa.SEARCH_NO_MATCH) {
                    firstEnd = utf8Offset(text, jdkMatcher.end());
                }
            }
            assertThat(matcher.find()).as(description).isFalse();
            assertThat(Dfa.search(forward, utf8Slice(text), false, Prog.MatchKind.FIRST_MATCH, true)).as(description).isEqualTo(firstEnd);
        }
    }

    private static Prog compileJavaProgram(String pattern, boolean reversed)
    {
        ParseResult parsed = JavaRegexpParser.parse(utf8Slice(pattern), JavaRegexp.Options.defaults().parseFlags());
        Regexp regexp = Simplifier.simplify(parsed.regexp(), parsed.caseFolding(), Compiler.Dialect.JAVA, 0);
        return Compiler.compileNormalized(regexp, reversed, 1 << 20, Compiler.Dialect.JAVA, parsed.caseFolding());
    }

    private static Stream<MatchCase> matchCases()
    {
        return Stream.of(
                new MatchCase("literal", "a literal value", Operation.FIND, true),
                new MatchCase("a|bc", "bc", Operation.MATCHES, true),
                new MatchCase("(?<name>a)(?:b)", "ab", Operation.MATCHES, true),
                new MatchCase("[a-z&&[^bc]]+", "ade", Operation.MATCHES, true),
                new MatchCase("[a-d[m-p]]+", "acmp", Operation.MATCHES, true),
                new MatchCase(".", "\r", Operation.FIND, false),
                new MatchCase(".", "\u2028", Operation.FIND, false),
                new MatchCase("(?s:.)", "\u2028", Operation.MATCHES, true),
                new MatchCase("^abc", "abc", Operation.LOOKING_AT, true),
                new MatchCase("abc$", "abc", Operation.FIND, true),
                new MatchCase("abc$", "abc\n", Operation.FIND, true),
                new MatchCase("abc$", "abc\r", Operation.FIND, true),
                new MatchCase("abc$", "abc\r\n", Operation.FIND, true),
                new MatchCase("abc$", "abc\u0085", Operation.FIND, true),
                new MatchCase("abc$", "abc\u2028", Operation.FIND, true),
                new MatchCase("abc$", "abc\u2029", Operation.FIND, true),
                new MatchCase("abc$", "abc\nx", Operation.FIND, false),
                new MatchCase("abc\\Z", "abc\r\n", Operation.FIND, true),
                new MatchCase("abc\\Z", "abc\nx", Operation.FIND, false),
                // A final terminator is CR LF as a whole, so neither matches between its two bytes.
                new MatchCase("a\\r$", "a\r\n", Operation.FIND, false),
                new MatchCase("a\\r\\Z", "a\r\n", Operation.FIND, false),
                new MatchCase("(?m)^b$", "a\u2028b\u2029c", Operation.FIND, true),
                new MatchCase("(?m)^b$", "a\r\nb\r\nc", Operation.FIND, true),
                new MatchCase("(?m)^", "", Operation.FIND, false),
                new MatchCase("(?m)$", "", Operation.FIND, true),
                new MatchCase("(?m)^\n", "\r\n", Operation.FIND, false),
                new MatchCase("(?dm)^b$", "a\rb\rc", Operation.FIND, false),
                new MatchCase("(?dm)^b$", "a\nb\nc", Operation.FIND, true),
                new MatchCase("(?d).", "\r", Operation.MATCHES, true),
                new MatchCase("(?i)k", "K", Operation.MATCHES, true),
                new MatchCase("(?i)k", "K", Operation.MATCHES, false),
                new MatchCase("(?iu)k", "K", Operation.MATCHES, true),
                new MatchCase("(?iu)ß", "SS", Operation.MATCHES, false),
                // The | after a directive still splits the whole pattern, so c stands alone;
                // Trino's Joni reads a(?i)b|c as a(?i:b|c), which requires the a.
                new MatchCase("a(?i)b|c", "C", Operation.MATCHES, true),
                // Alternation preserves explicit and ASCII-only folded pairs, existing class
                // ranges, and the full Unicode orbit of Unicode-folded literals.
                new MatchCase("[Kk]|x", "K", Operation.MATCHES, false),
                new MatchCase("[Ss]|x", "ſ", Operation.MATCHES, false),
                new MatchCase("[Ii]|x", "İ", Operation.MATCHES, false),
                new MatchCase("[Ii]|x", "ı", Operation.MATCHES, false),
                new MatchCase("(?i)k|x", "K", Operation.MATCHES, false),
                new MatchCase("(?iu)k|x", "K", Operation.MATCHES, true),
                new MatchCase("(?iu:(?-i:[Kk])|x{1})", "K", Operation.MATCHES, false),
                new MatchCase("(?:(?iu)(?:(?-i:[ab])|x{1}))y", "Ay", Operation.FIND, false),
                new MatchCase("(?iU)é", "É", Operation.MATCHES, true),
                new MatchCase("\\p{Lower}+", "abc", Operation.MATCHES, true),
                new MatchCase("\\p{Lower}+", "é", Operation.MATCHES, false),
                new MatchCase("(?U)\\p{Lower}+", "é", Operation.MATCHES, true),
                new MatchCase("(?i)[a-z]+", "ABC", Operation.MATCHES, true),
                new MatchCase("(?U)\\d+", "١٢", Operation.MATCHES, true),
                new MatchCase("(?U)\\w+", "élan", Operation.MATCHES, true),
                new MatchCase("(?U)\\s+", "\u0085\u2007", Operation.MATCHES, true),
                new MatchCase("\\bélan\\b", "élan", Operation.FIND, false),
                new MatchCase("(?U)\\bélan\\b", "élan", Operation.FIND, true),
                new MatchCase("a\\b\u0301", "a\u0301", Operation.FIND, false),
                new MatchCase("a\\B\u0301", "a\u0301", Operation.FIND, true),
                new MatchCase("(?U)\\b\u0301", "\u0301", Operation.FIND, true),
                // The JDK reads U+10400 before the mark, and U+1D167 just before the boundary, as lone low
                // surrogates, so neither mark has a base; it reads U+1D167 just after the boundary whole, so
                // `a` is its base. None of the three finds a boundary.
                new MatchCase("\\b", "\uD801\uDC00\u0301", Operation.FIND, false),
                new MatchCase("a\uD834\uDD67\\b", "a\uD834\uDD67", Operation.FIND, false),
                new MatchCase("a\\b\uD834\uDD67", "a\uD834\uDD67", Operation.FIND, false),
                new MatchCase("a+?", "aaa", Operation.MATCHES, true),
                new MatchCase("a{01,003}", "aa", Operation.MATCHES, true),
                new MatchCase("\\Aabc\\z", "abc", Operation.MATCHES, true),
                new MatchCase("\\h+", "\t\u2007", Operation.MATCHES, true),
                new MatchCase("\\H+", "abc", Operation.MATCHES, true),
                new MatchCase("\\v+", "\n\u2029", Operation.MATCHES, true),
                new MatchCase("\\V+", "abc", Operation.MATCHES, true),
                new MatchCase("\\e", "\u001B", Operation.MATCHES, true),
                new MatchCase("\\cA", "\u0001", Operation.MATCHES, true),
                new MatchCase("\\cé", "©", Operation.MATCHES, true),
                new MatchCase("\\c😀", "🙀", Operation.MATCHES, true),
                new MatchCase("[\\c😀]", "🙀", Operation.MATCHES, true),
                new MatchCase("\\N{WHITE SMILING FACE}", "☺", Operation.MATCHES, true),
                new MatchCase("\\u0041+", "AAA", Operation.MATCHES, true),
                new MatchCase("\\0123", "S", Operation.MATCHES, true),
                new MatchCase("\\0377", "ÿ", Operation.MATCHES, true),
                new MatchCase("\\uD83D\\uDCB0", "💰", Operation.MATCHES, true),
                new MatchCase("\\x{1F4B0}", "💰", Operation.MATCHES, true),
                new MatchCase("\\p{IsLatin}+", "abc", Operation.MATCHES, true),
                new MatchCase("\\p{script=Latin}+", "abc", Operation.MATCHES, true),
                new MatchCase("\\p{InBasic_Latin}+", "abc", Operation.MATCHES, true),
                new MatchCase("\\p{javaLowerCase}+", "abc", Operation.MATCHES, true),
                new MatchCase("\\Q[a-z]+\\E", "[a-z]+", Operation.MATCHES, true),
                new MatchCase("[\\Qabc\\E]", "b", Operation.MATCHES, true),
                new MatchCase("[ab&&]", "a", Operation.MATCHES, true),
                new MatchCase("[&&ab]", "b", Operation.MATCHES, true),
                new MatchCase("[a&&b]", "a", Operation.MATCHES, false),
                new MatchCase("[a&&&&b]", "a", Operation.MATCHES, false),
                new MatchCase("[ab&&cd&&de]", "d", Operation.MATCHES, false),
                new MatchCase("[x&&[a&&b]]", "x", Operation.MATCHES, false),
                new MatchCase("[[:alpha:]]", ":", Operation.MATCHES, true),
                new MatchCase("(?x)a b # comment\n c", "abc", Operation.MATCHES, true),
                new MatchCase("(?x)a # comment\u2028b", "a\u2028b", Operation.MATCHES, true),
                new MatchCase("(?x)a # comment\u0000b", "a\u0000b", Operation.MATCHES, true),
                new MatchCase("(?dx)a# comment\u2028b", "a", Operation.MATCHES, true),
                new MatchCase("(?x)[a b]", " ", Operation.MATCHES, false),
                new MatchCase("(?x)[a b]", "b", Operation.MATCHES, true),
                new MatchCase("(?x)a{2, 3}", "aaa", Operation.MATCHES, true),
                new MatchCase("(?x)a\\ b", "a b", Operation.MATCHES, true),
                new MatchCase("(?x)a\\#b", "a#b", Operation.MATCHES, true),
                // The JDK skips whitespace and comments inside an escape wherever it reads past them.
                new MatchCase("(?x)\\c A", "\u0001", Operation.MATCHES, true),
                new MatchCase("(?x)\\0 1 # comment\n 2", "\n", Operation.MATCHES, true),
                new MatchCase("(?x)\\x4 1", "A", Operation.MATCHES, true),
                new MatchCase("(?x)\\x {4 1}", "A", Operation.MATCHES, true),
                new MatchCase("(?x)\\u00 41", "A", Operation.MATCHES, true),
                new MatchCase("(?x)\\uD83D \\ uDCB0", "💰", Operation.MATCHES, true),
                new MatchCase("(?x)\\N {WHITE SMILING FACE}", "☺", Operation.MATCHES, true),
                new MatchCase("(?x)\\p { Lu}", "A", Operation.MATCHES, true),
                new MatchCase("(?x)[\\p L]", "a", Operation.MATCHES, true),
                // The JDK deletes an empty \Q\E before parsing, so it does not end an octal escape; a non-empty quote does.
                new MatchCase("\\0\\Q\\E1\\Q\\E\\Q\\E2", "\n", Operation.MATCHES, true),
                new MatchCase("(?x)\\0 1\\Q\\E 2", "\n", Operation.MATCHES, true),
                new MatchCase("\\01\\Q2\\E", "\u00012", Operation.MATCHES, true),
                new MatchCase("(?U-u)\\w+", "élan", Operation.MATCHES, true),
                new MatchCase("(?U-U)\\w+", "élan", Operation.MATCHES, false),
                new MatchCase("[\\v-z]", "a", Operation.MATCHES, true),
                new MatchCase("\\d+", "123", Operation.LOOKING_AT, true),
                new MatchCase("\\w+", "abc_123", Operation.MATCHES, true),
                // The JDK ends a repetition on an iteration that consumes nothing, even below its
                // minimum count. Once the greedy first iteration's a leaves the second ^ failing,
                // the empty first iteration at ^ ends the repetition, and no iteration takes the a.
                new MatchCase("(?:^a?){2}b", "ab", Operation.FIND, false),
                new MatchCase("(?:^[^Ÿ]?){2}", "a", Operation.MATCHES, false));
    }

    private enum Operation
    {
        FIND,
        LOOKING_AT,
        MATCHES,
    }

    private record MatchCase(String pattern, String input, Operation operation, boolean expected) {}

    private static int utf8Offset(String input, int utf16Offset)
    {
        if (utf16Offset < 0) {
            return -1;
        }
        return input.substring(0, utf16Offset).getBytes(StandardCharsets.UTF_8).length;
    }

    private static void assertRangeMatches(String range, String... inputs)
    {
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice("(?iu)[" + range + "]"));
        for (String input : inputs) {
            assertThat(regexp.matches(utf8Slice(input))).as("(?iu)[%s] against %s", range, input).isTrue();
        }
    }

    @Test
    public void testDenseFindsSwitchToMatchStartSet()
    {
        // A region that ends before the text does is the whole text to \\b, as for every find.
        Slice input = utf8Slice("ab1 cd ".repeat(16 * 1024 / 7));
        JavaRegexp pattern = JavaRegexp.compile(utf8Slice("\\b[a-z]+\\b|[0-9]"));
        TestRegexpMatcher.assertMatchStartSet(pattern, input, 0, input.length() - 3, 1);
    }

    private static void assertMatchesJdk(String pattern, String input, JavaRegexp.Options options, int jdkFlags)
    {
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern), options);
        Pattern jdkPattern = Pattern.compile(pattern, jdkFlags);

        assertThat(regexp.find(utf8Slice(input))).isEqualTo(jdkPattern.matcher(input).find());
    }
}
