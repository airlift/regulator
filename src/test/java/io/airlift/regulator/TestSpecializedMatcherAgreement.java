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
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.regulator.TestingPatternShapes.shape;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;

/// The single-byte, whole-input capture, word-run, and repeated-class matchers give the results
/// of the JDK, of the semantic NFA, or of the general engine they stand in for.
public class TestSpecializedMatcherAgreement
{
    @Test
    public void testSingleByteMatchersAgreeWithRegularMatching()
    {
        List<PatternCase> patterns = List.of(
                new PatternCase("a", Re2.Options.defaults()),
                new PatternCase("[\\x00-\\x7f]", Re2.Options.defaults()),
                new PatternCase("[,;]", Re2.Options.defaults()),
                new PatternCase("a|b", Re2.Options.defaults()),
                new PatternCase("(?i)a", Re2.Options.defaults()),
                new PatternCase("(a)", Re2.Options.defaults()),
                new PatternCase("a{1}", Re2.Options.defaults()),
                new PatternCase("\\C", Re2.Options.defaults()),
                new PatternCase(".", Re2.Options.latin1()),
                new PatternCase("(?s:.)", Re2.Options.latin1()));

        byte[] bytes = new byte[260];
        bytes[0] = 'x';
        bytes[1] = 'x';
        for (int value = 0; value < 256; value++) {
            bytes[value + 2] = (byte) value;
        }
        bytes[258] = 'x';
        bytes[259] = 'x';
        Slice input = wrappedBuffer(bytes, 2, 256);

        for (PatternCase patternCase : patterns) {
            Re2 re2 = Re2.compile(utf8Slice(patternCase.pattern()), patternCase.options());
            SingleByteMatcher singleByteMatcher = re2.sharedSingleByteMatcher();
            assertThat(singleByteMatcher).as(patternCase.pattern()).isNotNull();

            RegexpMatcher regularMatcher = re2.genericGroupZeroMatcherForDiagnostics(input);
            int nextStart = 0;
            long count = 0;
            while (regularMatcher.find()) {
                assertThat(regularMatcher.end() - regularMatcher.start()).as(patternCase.pattern()).isEqualTo(1);
                assertThat(singleByteMatcher.find(input, nextStart)).as(patternCase.pattern()).isEqualTo(regularMatcher.start());
                nextStart = regularMatcher.end();
                count++;
            }
            assertThat(singleByteMatcher.find(input, nextStart)).as(patternCase.pattern()).isEqualTo(-1);
            assertThat(singleByteMatcher.count(input)).as(patternCase.pattern()).isEqualTo(count);
        }
    }

    @Test
    public void testOneByteRunFindAgreesWithRegularMatching()
    {
        // Boolean find of a run of one-byte members tests for one member, in every language.
        List<CompiledPattern> patterns = List.of(
                Re2.compile(utf8Slice("\\s+")),
                Re2.compile(utf8Slice("[,;]{1,}")),
                Re2.compile(utf8Slice("[\\x80-\\xff]+"), Re2.Options.latin1()),
                JavaRegexp.compile(utf8Slice("\\s+")),
                TrinoRegexp.compile(utf8Slice("\\s+")).re2(),
                RustRegexp.compile(utf8Slice("[\\t\\n\\f\\r ]+")),
                RustRegexp.compile(utf8Slice("(?-u)[\\x80-\\xff]+"), RustRegexp.Options.bytes()));
        List<Slice> inputs = List.of(
                Slices.EMPTY_SLICE,
                utf8Slice("no_whitespace_here"),
                utf8Slice("東京 München;"),
                utf8Slice("x".repeat(70) + " ,"),
                utf8Slice("x".repeat(70)),
                wrappedBuffer(new byte[] {'z', (byte) 0xFF, (byte) 0xC2, ' ', 'a'}));

        for (CompiledPattern compiledPattern : patterns) {
            assertThat(shape(compiledPattern)).as(compiledPattern.pattern().toStringUtf8()).isEqualTo(CompiledPattern.Shape.BYTE_TABLE);
            // A short find answers from the byte table without building the general engine's DFA.
            compiledPattern.find(inputs.get(2));
            assertThat(compiledPattern.forwardProgramForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH)).as(compiledPattern.pattern().toStringUtf8()).isNull();
            for (Slice input : inputs) {
                assertThat(compiledPattern.find(input)).as("pattern %s, input %s", compiledPattern.pattern().toStringUtf8(), input).isEqualTo(compiledPattern.genericGroupZeroMatcherForDiagnostics(input).find());
            }
        }
        // Rust's Unicode \s also matches non-ASCII spaces, so it keeps the general engine.
        assertThat(shape(RustRegexp.compile(utf8Slice("\\s+")))).isEqualTo(CompiledPattern.Shape.ENGINE);
    }

    @Test
    public void testWholeInputCaptureRegionsAndRetainedGroups()
    {
        for (String expression : List.of("(?s)^((.*)()()($))", "(?s)\\A(()(.*)())\\z", "(?s)(^(()).*(())$)", "(?sd)^((.*)()()($))")) {
            JavaRegexp pattern = JavaRegexp.compile(utf8Slice(expression));
            RegexpMatcher actual = pattern.matcher(utf8Slice(""));
            for (String text : List.of("", "abc", "abc\r\n", "δ💰\n", "a\u0085b\u2028\u2029")) {
                Matcher expected = Pattern.compile(expression).matcher(text);
                assertThat(expected.matches()).isTrue();
                Slice padded = utf8Slice("!@" + text + "#$");
                Slice logical = padded.slice(1, padded.length() - 2);
                actual.reset(logical, 1, logical.length() - 1);
                assertThat(actual.find()).isTrue();
                for (int group = 0; group <= expected.groupCount(); group++) {
                    assertThat(actual.start(group)).as("%s group %s", expression, group)
                            .isEqualTo(1 + utf8Slice(text.substring(0, expected.start(group))).length());
                    assertThat(actual.end(group)).isEqualTo(1 + utf8Slice(text.substring(0, expected.end(group))).length());
                }
                assertThat(actual.find()).isFalse();
                assertThat(actual.matches()).isTrue();
                assertThat(actual.lookingAt()).isTrue();
                for (int slots = 1; slots <= expected.groupCount() + 2; slots++) {
                    int[] offsets = new int[2 * slots];
                    assertThat(pattern.findInto(utf8Slice(text), offsets)).isTrue();
                    for (int group = 0; group < slots; group++) {
                        assertThat(offsets[2 * group]).isEqualTo(group > expected.groupCount() ? -1 : utf8Slice(text.substring(0, expected.start(group))).length());
                        assertThat(offsets[2 * group + 1]).isEqualTo(group > expected.groupCount() ? -1 : utf8Slice(text.substring(0, expected.end(group))).length());
                    }
                }
            }
        }
    }

    @Test
    public void testWholeInputCaptureEndpoints()
    {
        for (String pattern : List.of(
                "(?s)^((.*)()()($))",
                "(?s)\\A(()(.*)())\\z",
                "(?s)^((.*?)(()))$",
                "^((.*)()()($))",
                "(?sm)^((.*)()()($))",
                "(?sd)^((.*)()()($))",
                // Simplification removes the group in an alternative that cannot match.
                "(?s)^(.*)$|(a)[^\\s\\S]",
                "(?s)^(.*)(?:(a)[^\\s\\S])?$",
                "(?s)^(?:(a)[^\\s\\S])?(.*)$")) {
            for (String text : List.of("", "abc", "\n", "abc\r\n", "a\nb", "δ💰\u0085", "a\u2028b\u2029")) {
                assertJavaMatches(pattern, text);
            }
        }
    }

    @Test
    public void testLatin1WholeInputCaptureSkipsValidation()
    {
        // A dot-all star of RE2's Latin-1 dot, or of the any-byte dot of Rust's byte mode without
        // Unicode, accepts every byte, so input that is not UTF-8 needs no validation. Every
        // group agrees with the semantic NFA.
        Slice expression = utf8Slice("(?s)^((.*)()()($))");
        Slice value = wrappedBuffer("ab\u00FF\n".repeat(100_000).getBytes(ISO_8859_1));
        for (CompiledPattern pattern : List.of(Re2.compile(expression, Re2.Options.latin1()), RustRegexp.compile(expression, RustRegexp.Options.bytes().setUnicode(false)))) {
            for (Slice input : List.of(utf8Slice(""), utf8Slice("\n"), wrappedBuffer((byte) 0xFF), value)) {
                RegexpMatcher matcher = pattern.matcher(input);
                assertThat(matcher.find()).isTrue();
                int[] expected = new int[2 * (matcher.groupCount() + 1)];
                assertThat(Nfa.search(pattern.forwardProgramForDiagnostics(), input, false, Prog.MatchKind.FIRST_MATCH, expected)).isTrue();
                for (int group = 0; group <= matcher.groupCount(); group++) {
                    assertThat(matcher.start(group)).isEqualTo(expected[2 * group]);
                    assertThat(matcher.end(group)).isEqualTo(expected[2 * group + 1]);
                }
                assertThat(matcher.onePassWorkspaceInitializedForDiagnostics()).isFalse();
                assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
            }
        }

        // In byte mode with Unicode, the dot reads only UTF-8.
        RustRegexp unicode = RustRegexp.compile(expression, RustRegexp.Options.bytes());
        assertThat(unicode.find(value)).isFalse();
    }

    @Test
    public void testWordRunEndpointContext()
    {
        for (String pattern : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "(?U)\\b\\w+\\b", "\\B\\w+\\b")) {
            for (String text : List.of("", "foo bar", "123_foo", "éfooδ", "foo\u0301 bar", "\u0301abc", "a💰b", "a\r\nb", "abc123def")) {
                assertJavaMatches(pattern, text);
            }
        }
    }

    @Test
    public void testWordRunRotatingUnicodeInputsAgainstJdk()
    {
        Random random = new Random(39217);
        String[] alphabet = {"a", "z", "A", "9", "_", "é", "δ", "💰", "\u0301", " ", "\n", "!"};
        for (String expression : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "(?U)\\b[a-z]+\\b", "(?i)\\b[a-z]+\\b", "\\b\\w{2,}\\b", "\\b[a-z]{2,3}\\b", "\\b\\w{4,}\\b", "\\b[a-z9]{3,5}\\b")) {
            Pattern comparator = Pattern.compile(expression);
            JavaRegexp pattern = JavaRegexp.compile(utf8Slice(expression));
            for (int trial = 0; trial < 300; trial++) {
                StringBuilder value = new StringBuilder();
                for (int index = 0; index < 20; index++) {
                    value.append(alphabet[random.nextInt(alphabet.length)]);
                }
                String text = value.toString();
                Slice padded = utf8Slice("xx" + text + "xx");
                RegexpMatcher actual = pattern.matcher(padded).reset(padded, 2, padded.length() - 2);
                Matcher expected = comparator.matcher(text);
                while (expected.find()) {
                    assertThat(actual.find()).isTrue();
                    assertThat(actual.start()).isEqualTo(2 + utf8Slice(text.substring(0, expected.start())).length());
                    assertThat(actual.end()).isEqualTo(2 + utf8Slice(text.substring(0, expected.end())).length());
                }
                assertThat(actual.find()).isFalse();
                assertThat(pattern.matches(utf8Slice(text))).isEqualTo(expected.reset().matches());
                assertThat(pattern.lookingAt(utf8Slice(text))).isEqualTo(expected.reset().lookingAt());
            }
        }
    }

    @Test
    public void testWordRunWindowsAgainstSemanticNfa()
    {
        List<Slice> values = List.of(utf8Slice("éabc def💰ghi"), utf8Slice("foo\u0301 bar"), utf8Slice("ab123cd"), utf8Slice("\u0301abc"), utf8Slice("a bc def ghij"), utf8Slice("abcdefgh_12 xyzw é1234567"), utf8Slice(""));
        for (String pattern : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "(?U)\\b[a-z]+\\b", "\\b\\w{3,}\\b", "\\b[a-z]{2,3}\\b", "\\b\\w{5,7}\\b")) {
            assertWindowsMatchNfa(pattern, JavaRegexpParser.parse(utf8Slice(pattern), JavaRegexp.Options.defaults().parseFlags()), values);
        }
    }

    @Test
    public void testWordRunAsciiBoundaryWindowsAgainstSemanticNfa()
    {
        List<Slice> values = List.of(
                utf8Slice("éabc def💰ghi"),
                utf8Slice("ab_9 Cd\nxy"),
                utf8Slice("a bc def ghij"),
                utf8Slice("abcdefgh_12 xyzw é1234567"),
                wrappedBuffer(new byte[] {'a', (byte) 0xE9, 'b', ' ', (byte) 0xFF, 'c', 'd', (byte) 0x80}),
                utf8Slice(""));
        RustRegexp.Options options = RustRegexp.Options.defaults().setBytes(true).setUnicode(false);
        for (String pattern : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "\\b\\w{3,}\\b", "\\b[a-z]{2,3}\\b", "\\b\\w{5,7}\\b")) {
            assertWindowsMatchNfa(pattern, RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL), values);
            assertWindowsMatchNfa(pattern, RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL | Regexp.LATIN1), values);
            assertWindowsMatchNfa(pattern, RustRegexpParser.parse(utf8Slice(pattern), options.syntaxFlags(), options.nestLimit()), values);
        }
        // In UTF-8, RE2's (?i)[a-z] is not a word run.
        String caseInsensitive = "(?i)\\b[a-z]+\\b";
        assertWindowsMatchNfa(caseInsensitive, RegexpParser.parse(utf8Slice(caseInsensitive), Regexp.LIKE_PERL | Regexp.LATIN1), values);
        assertWindowsMatchNfa(caseInsensitive, RustRegexpParser.parse(utf8Slice(caseInsensitive), options.syntaxFlags(), options.nestLimit()), values);
    }

    @Test
    public void testRepeatedClassSearch()
    {
        for (int repeats : List.of(1, 3, 23, 80)) {
            String pattern = "[a-q][^u-z]{" + repeats + "}x";
            for (String text : List.of(
                    "",
                    "xxxx",
                    "a" + "b".repeat(repeats) + "x",
                    "a" + "δ".repeat(repeats) + "x",
                    "a" + "💰".repeat(repeats) + "x",
                    "a" + "b".repeat(repeats + 3) + "xx",
                    "a" + "b".repeat(repeats) + "yxx",
                    ("a" + "b".repeat(repeats) + "x").repeat(3))) {
                assertJavaMatches(pattern, text);
            }
        }
    }

    @Test
    public void testMalformedInputRetainsSemanticEngineBehavior()
    {
        for (String expression : List.of("(?s)^((.*)()()($))", "\\b\\w+\\b", "[a-q][^u-z]{3}x")) {
            int flags = JavaRegexp.Options.defaults().parseFlags();
            ParseResult parsed = JavaRegexpParser.parse(utf8Slice(expression), flags);
            Prog semanticProgram = Compiler.compile(parsed.regexp(), false, Re2.Options.DEFAULT_MAX_MEMORY);
            JavaRegexp pattern = JavaRegexp.compile(utf8Slice(expression));
            // Malformed input has no JDK String oracle. Compare the existing strict UTF-8 NFA,
            // including a valid encoded replacement character versus an invalid byte.
            for (byte[] bytes : List.of(
                    new byte[] {(byte) 0xFF},
                    new byte[] {'a', 'b', (byte) 0xC0, (byte) 0xAF, 'x'},
                    new byte[] {'a', 'b', (byte) 0xE2, (byte) 0x82, 'x'},
                    new byte[] {'a', (byte) 0xED, (byte) 0xA0, (byte) 0x80, 'x'},
                    new byte[] {'a', 'b', (byte) 0xEF, (byte) 0xBF, (byte) 0xBD, 'c', 'x'},
                    new byte[] {(byte) 0x80, 'a', 'b', 'c', 'd', 'x', (byte) 0xFF})) {
                Slice input = wrappedBuffer(bytes);
                int[] expected = new int[(parsed.capturingGroupCount() + 1) * 2];
                boolean found = Nfa.search(semanticProgram, input, false, Prog.MatchKind.FIRST_MATCH, expected);
                RegexpMatcher actual = pattern.matcher(input);
                assertThat(actual.find()).as("%s on malformed input", expression).isEqualTo(found);
                if (found) {
                    for (int group = 0; group <= actual.groupCount(); group++) {
                        assertThat(actual.start(group)).isEqualTo(expected[group * 2]);
                        assertThat(actual.end(group)).isEqualTo(expected[group * 2 + 1]);
                    }
                }
                assertThat(pattern.matches(input)).isEqualTo(Nfa.fullMatch(semanticProgram, input));
                assertThat(pattern.lookingAt(input)).isEqualTo(Nfa.search(semanticProgram, input, true, Prog.MatchKind.FIRST_MATCH, null));
            }
        }
    }

    static void assertJavaMatches(String expression, String text)
    {
        Matcher expected = Pattern.compile(expression).matcher(text);
        JavaRegexp pattern = JavaRegexp.compile(utf8Slice(expression));
        Slice padded = utf8Slice("!" + text + "?");
        Slice input = padded.slice(1, padded.length() - 2);
        RegexpMatcher actual = pattern.matcher(input);
        long matches = 0;
        int next = 0;
        // Compare Java matching at the cursor positions required by our UTF-8 matcher contract.
        // JDK's implicit empty-match advancement can instead split a surrogate pair.
        while (next <= text.length() && expected.find(next)) {
            assertThat(actual.find()).as("%s on %s", expression, text).isTrue();
            assertThat(actual.groupCount()).isEqualTo(expected.groupCount());
            for (int group = 0; group <= expected.groupCount(); group++) {
                assertThat(actual.start(group)).isEqualTo(byteOffset(text, expected.start(group)));
                assertThat(actual.end(group)).isEqualTo(byteOffset(text, expected.end(group)));
            }
            matches++;
            if (expected.start() != expected.end()) {
                next = expected.end();
            }
            else {
                next = expected.end() == text.length() ? text.length() + 1 : text.offsetByCodePoints(expected.end(), 1);
            }
        }
        assertThat(actual.find()).isFalse();
        assertThat(pattern.count(input)).isEqualTo(matches);
        assertThat(pattern.matches(input)).isEqualTo(expected.reset().matches());
        assertThat(pattern.lookingAt(input)).isEqualTo(expected.reset().lookingAt());
    }

    private static int byteOffset(String text, int position)
    {
        if (position > 0 && position < text.length() &&
                Character.isHighSurrogate(text.charAt(position - 1)) && Character.isLowSurrogate(text.charAt(position))) {
            throw new IllegalArgumentException("oracle offset splits a code point");
        }
        return position < 0 ? -1 : utf8Slice(text.substring(0, position)).length();
    }

    private static void assertWindowsMatchNfa(String pattern, ParseResult parsed, List<Slice> values)
    {
        Prog program = Compiler.compile(parsed.regexp(), false, Re2.Options.DEFAULT_MAX_MEMORY);
        WordRunMatcher scanner = WordRunMatcher.analyze(parsed.regexp(), program);
        assertThat(scanner).as(pattern).isNotNull();
        for (Slice value : values) {
            String input = HexFormat.of().formatHex(value.getBytes());
            Slice backing = padded(value);
            Slice text = backing.slice(1, backing.length() - 2);
            for (int start = 0; start <= text.length(); start++) {
                for (int end = start; end <= text.length(); end++) {
                    for (CompiledPattern.Anchor anchor : CompiledPattern.Anchor.values()) {
                        int[] offsets = new int[2];
                        boolean matched = Nfa.search(
                                program,
                                text,
                                start,
                                end,
                                anchor != CompiledPattern.Anchor.UNANCHORED,
                                anchor == CompiledPattern.Anchor.ANCHOR_BOTH ? Prog.MatchKind.FULL_MATCH : Prog.MatchKind.FIRST_MATCH,
                                offsets);
                        long span = scanner.search(text, 0, text.length(), start, end, anchor);
                        assertThat(span != Dfa.SEARCH_NO_MATCH).as("%s %s %s:%s %s", pattern, input, start, end, anchor).isEqualTo(matched);
                        if (matched) {
                            // The direct NFA returns offsets relative to its search start.
                            assertThat((int) (span >>> 32)).as("%s %s %s:%s %s", pattern, input, start, end, anchor).isEqualTo(start + offsets[0]);
                            assertThat((int) span).as("%s %s %s:%s %s", pattern, input, start, end, anchor).isEqualTo(start + offsets[1]);
                        }
                    }
                }
            }
        }
    }

    private static Slice padded(Slice value)
    {
        byte[] bytes = new byte[value.length() + 2];
        bytes[0] = 'x';
        value.getBytes(0, bytes, 1, value.length());
        bytes[bytes.length - 1] = 'x';
        return wrappedBuffer(bytes);
    }

    private record PatternCase(String pattern, Re2.Options options) {}
}
