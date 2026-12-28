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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static io.airlift.slice.Slices.utf8Slice;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Deterministic differential coverage for the supported Java 25 regular-expression subset.
public class TestJavaRegexpDifferential
{
    private static final String CORPUS_IDENTITY = "java-regexp-differential-v1-java25";
    private static final long CORPUS_SEED = 0x4A_41_56_41_25L;
    private static final int PATTERN_COUNT = 128;
    private static final int INPUTS_PER_PATTERN = 6;
    private static final int CASE_COUNT = PATTERN_COUNT * INPUTS_PER_PATTERN;
    private static final String CORPUS_SHA256 = "0575d0eb8d8bef770d680e5942fd1d524f337cc6424a47c86262a92d17c33467";

    private static final String[] ASCII_WORDS = {
            "alpha",
            "beta",
            "delta",
            "kelvin",
            "lambda",
            "omega",
    };

    private static final String[] UNICODE_WORDS = {
            "élan",
            "mañana",
            "Straße",
            "Καλημέρα",
            "Журнал",
            "東京",
    };

    private static final List<String> FROZEN_INPUTS = List.of(
            "",
            "a",
            "alpha",
            "ALPHA",
            "alphabet soup",
            "beta",
            "abcxyz",
            "mop",
            "123_456",
            "élan",
            "ÉLAN",
            "mañana",
            "Straße",
            "Καλημέρα",
            "Журнал",
            "東京",
            "💰",
            "a💰éb",
            "a\u0301",
            "\u0301",
            " ",
            "\t\u2007",
            "\n",
            "\r",
            "\r\n",
            "\u0085",
            "\u2028",
            "\u2029",
            "before\nafter",
            "before\r\nafter",
            "x\rword\ry",
            "x\nword\ny");

    private static final Corpus CORPUS = generateCorpus();

    @Test
    public void testUnixMultilineCaretMatchesJdk()
    {
        for (String pattern : List.of(
                "(?dm)^",
                "(?dm)^.*$",
                "(?m)^",
                "(?dm)$",
                "(?dm:^a)|(?m:^b)",
                "(?m:^a)|(?dm:^b)",
                "(?dm)^a|a$",
                "(?dm)(?:^a)+",
                "(?dm)(?:^b?)+",
                // The empty intersection drops a fragment whose open exits hold patch-list
                // entries, and the run of a's makes them land past the last instruction.
                "(?dm)aaaaaaaa(?:^|$)([a&&b])|^b",
                // The engines agree on the literal behind the leading line assertion.
                "(?m)^Sherlock Holmes|Sherlock Holmes$",
                "(?dm)^Sherlock Holmes|Sherlock Holmes$")) {
            Pattern jdk = Pattern.compile(pattern);
            JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
            String lines = "Sherlock Holmes x Sherlock Holmes\r\nSherlock Holmes\nSherlock Holmes\rSherlock Holmes\u0085Sherlock Holmes\u2028Sherlock Holmes\u2029Sherlock Holmes";
            for (String input : List.of("", "\n", "a\n", "a\nb", "\rb", "a\r\nb", "\u0085b", "é\nb", "\u2028b", lines, "Sherlock Holmes\r\n", "xSherlock Holmes\n")) {
                Matcher expected = jdk.matcher(input);
                Slice text = utf8Slice("padding" + input).slice(7, utf8Slice(input).length());
                RegexpMatcher actual = regexp.matcher(text);
                while (expected.find()) {
                    assertThat(actual.find()).as("%s input=%s", pattern, input).isTrue();
                    assertThat(actual.start()).isEqualTo(utf8Slice(input.substring(0, expected.start())).length());
                    assertThat(actual.end()).isEqualTo(utf8Slice(input.substring(0, expected.end())).length());
                }
                assertThat(actual.find()).as("extra match: %s input=%s", pattern, input).isFalse();
            }
        }
    }

    @Test
    public void testLongTextSkipsToLiteralBehindLineAssertion()
    {
        // The DFA cannot run these Java line assertions, and text past BitState's unanchored limit
        // takes the Pike VM, which skips to the literal behind the leading assertion when no thread
        // is live.
        for (String pattern : List.of("(?d)^ab|ab$", "(?d)^ab|ab\\Z", "(?m)^Sherlock Holmes|Sherlock Holmes$")) {
            JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
            Pattern jdk = Pattern.compile(pattern);
            Prog prog = regexp.forwardProgramForDiagnostics();
            assertThat(prog.canSkipToStartCandidate()).as(pattern).isTrue();
            String literal = pattern.contains("Sherlock") ? "Sherlock Holmes" : "ab";
            String fillerUnit = "filler text, ";
            String filler = fillerUnit.repeat(prog.unanchoredBitStateTextMaxSize() / fillerUnit.length() + 1);
            for (String end : List.of("", "\n", "\r\n")) {
                String input = literal + " x" + literal + "\r\n" + literal + "\n" + filler + literal + "\r\nx" + literal + end;
                Matcher expected = jdk.matcher(input);
                RegexpMatcher actual = regexp.matcher(utf8Slice(input));
                String description = "%s ending %s".formatted(pattern, end.replace("\r", "\\r").replace("\n", "\\n"));
                while (expected.find()) {
                    assertThat(actual.find()).as(description).isTrue();
                    assertThat(actual.start()).as(description).isEqualTo(expected.start());
                    assertThat(actual.end()).as(description).isEqualTo(expected.end());
                }
                assertThat(actual.find()).as("extra match: %s", description).isFalse();
            }
        }
    }

    @Test
    public void testFoldedRunBehindVariableLeadMatchesJdk()
    {
        // Under Unicode case folding, s, k, and i also match the long s, the Kelvin sign, and the
        // dotted and dotless i, which take more bytes, so these patterns scan for a run of folded
        // bytes behind a lead of varying width.
        Map<String, List<String>> spellings = Map.of(
                "Sherlock Holmes", List.of("Sherlock Holmes", "\u017Fherloc\u212A HOLME\u017F", "SHERLOCK holmes"),
                "kiss the sky", List.of("kiss the sky", "\u212A\u0131\u017F\u017F THE \u017F\u212Ay", "\u212A\u0130ss the sky"),
                "password", List.of("password", "pa\u017F\u017Fword", "PAS\u017FWORD"));
        Map<String, String> nearMisses = Map.of("Sherlock Holmes", "Xherlock Holmes", "kiss the sky", "kis the sky", "password", "pa\u00DFword");
        for (String pattern : spellings.keySet()) {
            Pattern jdk = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern), OptionProfile.UNICODE_CASE_INSENSITIVE.newJavaOptions());
            assertThat(regexp.forwardProgramForDiagnostics().prefixAccelMaximumLead()).as(pattern).isPositive();
            for (String input : TestPrefixProbeAcceleration.foldedRunTexts(spellings.get(pattern), nearMisses.get(pattern))) {
                Matcher expected = jdk.matcher(input);
                RegexpMatcher actual = regexp.matcher(utf8Slice(input));
                int count = 0;
                while (expected.find()) {
                    assertThat(actual.find()).as("%s input=%s", pattern, input).isTrue();
                    assertThat(actual.start()).as("%s input=%s", pattern, input).isEqualTo(utf8Slice(input.substring(0, expected.start())).length());
                    assertThat(actual.end()).as("%s input=%s", pattern, input).isEqualTo(utf8Slice(input.substring(0, expected.end())).length());
                    count++;
                }
                assertThat(actual.find()).as("extra match: %s input=%s", pattern, input).isFalse();
                assertThat(regexp.count(utf8Slice(input))).as("%s input=%s", pattern, input).isEqualTo(count);
            }
        }
    }

    @Test
    public void testClassRepeatBeforeByteMatchesJdk()
    {
        Random random = new Random(98271);
        String[] alphabet = {"a", "b", "q", "u", "x", "z", "δ", "💰", "\uFFFD", "\n"};
        for (int repeat : List.of(3, 13, 23, 80)) {
            String expression = "[a-q][^u-z]{" + repeat + "}x";
            JavaRegexp pattern = JavaRegexp.compile(utf8Slice(expression));
            Pattern comparator = Pattern.compile(expression);
            for (int trial = 0; trial < 100; trial++) {
                StringBuilder value = new StringBuilder();
                for (int index = 0; index < 60; index++) {
                    value.append(alphabet[random.nextInt(alphabet.length)]);
                }
                value.append("a").append("δ".repeat(repeat)).append("x");
                value.append("a").append("b".repeat(repeat)).append("x");
                String text = value.toString();
                Slice padded = utf8Slice("!" + text + "?");
                RegexpMatcher actual = pattern.matcher(padded).reset(padded, 1, padded.length() - 1);
                Matcher expected = comparator.matcher(text);
                int count = 0;
                while (expected.find()) {
                    count++;
                    assertThat(actual.find()).isTrue();
                    assertThat(actual.start()).isEqualTo(1 + utf8Slice(text.substring(0, expected.start())).length());
                    assertThat(actual.end()).isEqualTo(1 + utf8Slice(text.substring(0, expected.end())).length());
                }
                assertThat(actual.find()).isFalse();
                assertThat(pattern.count(utf8Slice(text))).isEqualTo(count);
                assertThat(pattern.find(utf8Slice(text))).isEqualTo(count > 0);
                assertThat(pattern.matches(utf8Slice(text))).isEqualTo(expected.reset().matches());
                assertThat(pattern.lookingAt(utf8Slice(text))).isEqualTo(expected.reset().lookingAt());
            }
        }
    }

    @Test
    public void testSharedShortPrefixAlternativesMatchJdk()
    {
        // Alternatives that share only a short prefix, in filler that holds occurrences of the
        // prefix that begin neither alternative, and real matches of the second pattern's `fn as`.
        String decoys = "fn new() fx is_ fn ais_ fn is fn as ".repeat(64);
        for (String pattern : List.of("fn is_(\\w+)|fn as_(\\w+)", "fn (is)e|fn (as)")) {
            JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
            Pattern jdk = Pattern.compile(pattern);
            for (String end : List.of("", "fn is", "fn as", "fn ise", "fn as_", "fn is_x")) {
                String input = "fn as_1 " + decoys + "fn is_ab fn ise fn as" + decoys + end;
                Matcher expected = jdk.matcher(input);
                RegexpMatcher actual = regexp.matcher(utf8Slice(input));
                String description = "%s ending %s".formatted(pattern, end);
                while (expected.find()) {
                    assertSameMatch(description, input, true, expected, actual.find() ? actual.toMatchResult() : null);
                }
                assertThat(actual.find()).as("extra match: %s", description).isFalse();
            }
        }
    }

    @Test
    public void testRegionsRangesAndFindStartMatchJdk()
    {
        // A matcher region reads as a JDK region with default bounds, so its assertions see only
        // the region, except that the JDK's $ still refuses the LF of a CR LF the region start
        // splits. One matcher per pattern is reset for every region, so state one region leaves
        // behind would show in the next. Ranged calls read as a JDK region with transparent,
        // non-anchoring bounds. find(int) resets the region to the whole input. After a failed
        // search or match, the next find searches again from the end of the last match. The JDK's
        // backtracking can move its resume point after a failure, a recorded difference (see
        // REGULATOR_DECISIONS.md). For these patterns and inputs, the JDK still reaches the same
        // next match.
        String startAnchoredPlan = "^[xy]([a-z]+)$";
        String unanchoredPlan = "x([^/]+)/$";
        assertThat(JavaRegexp.compile(utf8Slice(startAnchoredPlan)).matcher(utf8Slice("")).startAnchoredScanPlanEnabledForDiagnostics()).isTrue();
        assertThat(JavaRegexp.compile(utf8Slice(unanchoredPlan)).usesScanPlanForDiagnostics()).isTrue();
        // These matchers find on their pattern's span search rather than the DFA.
        String fixedWidthSpan = "[a-z]b";
        String literalAlternationSpan = "b|ab";
        assertThat(JavaRegexp.compile(utf8Slice(fixedWidthSpan)).matcher(utf8Slice("")).spanSearchForDiagnostics()).isInstanceOf(FixedWidthByteSpanMatcher.class);
        assertThat(JavaRegexp.compile(utf8Slice(literalAlternationSpan)).matcher(utf8Slice("")).spanSearchForDiagnostics()).isInstanceOf(LiteralAlternationSpanMatcher.class);
        String dotStarSpan = "(?d).*ab.*";
        assertThat(JavaRegexp.compile(utf8Slice(dotStarSpan)).matcher(utf8Slice("")).spanSearchForDiagnostics()).isInstanceOf(DotStarLiteralSpanMatcher.class);
        // These capture searches run on OnePass, which reads the terminator after the position from
        // the region or, for a ranged call, the whole input. A find over a whole input that ends in
        // no terminator runs those that never match empty as a full match.
        List<String> onePassFinalTerminator = List.of(
                "^(a*)(\\n??)$",
                "^(a*?)(\\n?)$",
                "^(a+)(\\r??)(\\n??)$",
                "(?d)^(a+)(\\r??)(\\n??)$",
                "^([ab]*)\\Z",
                "^(a+)(\\n??)$",
                "^(a+?)(\\r?\\n?)$",
                "(?d)^(a+)(\\r??)$");
        for (String pattern : onePassFinalTerminator) {
            RegexpMatcher matcher = JavaRegexp.compile(utf8Slice(pattern)).matcher(utf8Slice("a\r\n"));
            assertThat(matcher.find()).as(pattern).isTrue();
            assertThat(matcher.onePassWorkspaceInitializedForDiagnostics()).as(pattern).isTrue();
        }
        List<String> inputs = List.of("a\r\nb", "ab\r\n", "\r\nab", "a\nb", "\nab\n", "a\rb", "\r", "xaéy", "aáb", "a b a", "xab\r\n", "\r\nxé/\r\n", "a\r\r", "a\n\r", "a\n\n", "a\u0085", "a\u2028", "a\u2029");
        List<String> patterns = new ArrayList<>(onePassFinalTerminator);
        patterns.addAll(List.of(
                "^",
                "$",
                "^$",
                "^|$a",
                "a",
                "[ab]+",
                "a$",
                "$\\n",
                "\\Aa",
                "a\\Z",
                "a\\z",
                "\\ba",
                "a\\b",
                "\\B",
                "(?m)^a",
                "(?m)^ab|ab$",
                "(?dm)^ab|ab$",
                "(?m)$",
                "(?d)a$",
                "(?d)$",
                "(?dm)$",
                "(?U)\\bé",
                "á\\b",
                "x*",
                "(a)(b)?",
                "(b?)$",
                "(.\\b)|(\\w)|(\\p{L})",
                startAnchoredPlan,
                unanchoredPlan,
                fixedWidthSpan,
                literalAlternationSpan,
                dotStarSpan));
        for (String pattern : patterns) {
            assertEveryRegionMatchesJdk(pattern, inputs, true);
        }
    }

    @Test
    public void testUnixLinesFinalLineEndMatchesJdk()
    {
        // Under UNIX_LINES, `$` and `\Z` match only at the end or before a final line feed, so a
        // find whose window ends its context runs, from there, the reverse DFA of the pattern with
        // them lowered to an optional line feed and the end of text. A matcher region is its
        // matcher's context, so its finds take that route; a ranged find, which sees the input past
        // its range, runs as without it when the range ends before the input does. Group zero comes
        // from the reverse DFA where the pattern cannot consume a line feed, and otherwise, as
        // every other group does, from a capture search anchored at the start it finds.
        List<String> inputs = List.of("", "a", "\n", "a\n", "ab\n", "a b", "a\n\n", "\n\n", "a\nb", "ab\nb\n");
        for (String pattern : List.of(
                "(?d)\\w$",
                "(?d)(\\w)\\Z",
                "(?d)([ab]+)(b)?$",
                "(?d)x*$",
                "(?d)\\B$",
                "(?d)^.*$",
                "(?d)(?s:.*)$",
                "(?d)(?:a|\\n)+\\Z")) {
            assertThat(JavaRegexp.compile(utf8Slice(pattern)).reverseProgramSize()).as(pattern).isPositive();
            assertEveryRegionMatchesJdk(pattern, inputs, true);
        }
    }

    @Test
    public void testDotStarLiteralLineTerminatorsMatchJdk()
    {
        // A `.*literal.*` pattern finds on the dot-star literal matcher, whose dots stop where the
        // JDK's dot does: at a line feed, a carriage return, U+0085, U+2028, and U+2029 by default,
        // and only at a line feed with UNIX_LINES. DOTALL keeps the engine. Its finds, regions,
        // counts, and boolean finds match the JDK's for each terminator before, after, and on both
        // sides of the literal, a carriage return and a line feed on either side of it in both
        // orders, the characters on either side of U+0085 and of U+2028 and U+2029, whose
        // encodings share their lead bytes, and an ASCII and a non-ASCII literal.
        List<String> templates = List.of(
                "",
                "L",
                "xLy",
                "\nL",
                "L\n",
                "\nL\n",
                "\rL",
                "L\r",
                "\rL\r",
                "\u0085L",
                "L\u0085",
                "\u0085L\u0085",
                "\u2028L",
                "L\u2028",
                "\u2029L\u2029",
                "\u2028L\u2029",
                "\rL\n",
                "\nL\r",
                "\r\nL\r\n",
                "\u0084L\u0086",
                "\u2027L\u202A",
                "éL€\nL",
                "L\rL");
        for (String literal : List.of("ab", "é€")) {
            List<String> inputs = templates.stream()
                    .map(template -> template.replace("L", literal))
                    .toList();
            for (String mode : List.of("", "(?d)", "(?s)")) {
                String pattern = mode + ".*" + literal + ".*";
                JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
                DotStarLiteralSpanMatcher spanMatcher = regexp.createDotStarLiteralSpanMatcher();
                switch (mode) {
                    case "" -> assertThat(spanMatcher).as(pattern).isExactlyInstanceOf(DotStarLiteralSpanMatcher.MultipleStops.class);
                    case "(?d)" -> assertThat(spanMatcher).as(pattern).isExactlyInstanceOf(DotStarLiteralSpanMatcher.class);
                    default -> assertThat(spanMatcher).as(pattern).isNull();
                }
                assertEveryRegionMatchesJdk(pattern, inputs, true);
                Pattern jdk = Pattern.compile(pattern);
                for (String input : inputs) {
                    String description = "%s on [%s]".formatted(pattern, input.replace("\r", "\\r").replace("\n", "\\n"));
                    Matcher expected = jdk.matcher(input);
                    long count = 0;
                    while (expected.find()) {
                        count++;
                    }
                    assertThat(regexp.count(utf8Slice(input))).as(description + " count").isEqualTo(count);
                    assertThat(regexp.find(utf8Slice(input))).as(description + " find").isEqualTo(count > 0);
                }
            }
        }
    }

    @Test
    public void testMarkRunWordBoundariesMatchJdk()
    {
        // A nonspacing mark takes its base from the letter or digit before its run of marks. The
        // region start ends the walk back to it, unless the bounds are transparent, and so does a
        // supplementary character, which the JDK reads as a lone low surrogate; a supplementary
        // mark after the boundary is read whole. Unicode character classes make every mark a word
        // character. None of these patterns matches inside a surrogate pair, which a bare \B does in
        // the JDK and Regulator cannot. With an ASCII character or a text edge on each side, \b is
        // the ASCII word boundary, even with (?U); next to é or a mark it need not be.
        List<String> inputs = List.of(
                " _1Az é e\u0301 ",
                "a\u0301\u0301 b",
                "1\u0301\u0301\u0301",
                " \u0301\u0301a",
                "\u0301\u0301\u0301",
                "\uD801\uDC00\u0301\u0301b",
                "a\u0301\uD834\uDD67\u0301 ",
                "a\uD834\uDD67\u0301\u0301");
        for (String pattern : List.of("\\b", "\\b\u0301", "\\B\u0301", "\u0301\\b", "\u0301\\B", "(\u0301+)\\b", "(?U)\\b", "(?U)\\B\u0301")) {
            assertEveryRegionMatchesJdk(pattern, inputs, true);
        }
    }

    @Test
    public void testNullableLoopsMatchJdk()
    {
        // The JDK's Loop and LazyLoop nodes repeat a body that can match the empty string. They
        // end the repetition on an iteration that consumes nothing, even below the minimum count,
        // and start each iteration afresh, so a loop nested in the body starts over. That decides
        // the spans of the loops, the groups after them, and which counted iterations run. The
        // JDK's backtracker can move its resume
        // point after a failure inside a count, a recorded difference, so the finds after an
        // exhausted find, lookingAt, and matches are not compared.
        for (Map.Entry<String, String> entry : List.of(
                Map.entry("(?:|[^z])*\\p{IsL}", "!aa"),
                Map.entry("(?:\\H|\\D??)*", "a\t"),
                Map.entry("(?:[^-]??)*\\b", "Ÿa"),
                Map.entry(".[^ΐ](?:σ||.)*", "aaaaaσa"),
                Map.entry("(?:\\D??)*([^\\p{IsCyrillic}]|)", "aa"),
                Map.entry("(?:|\\H)*(?:|B())", "aB"),
                Map.entry("(?:\\Bß?){2}", "ßßa"),
                Map.entry("(?:a|){0,2}?a", "aa"),
                Map.entry("(?:a|){2,}", "aaa"),
                Map.entry("(?:a*?|ab)*?b", "aabb"),
                Map.entry("(?:a*?|ab)*?(b*)$", "aab"),
                Map.entry("(?:a*?|ab){2,}?b", "aaabb"),
                // The body matches empty only through \B, so the pattern has no reverse program,
                // and find locates each match start without one.
                Map.entry("x(?:\\Ba?){2}y", "zzzxay xy xaay"))) {
            assertEveryRegionMatchesJdk(entry.getKey(), List.of(entry.getValue()), false);
        }
    }

    private static void assertEveryRegionMatchesJdk(String pattern, List<String> inputs, boolean compareFindsAfterFailure)
    {
        Pattern jdk = Pattern.compile(pattern);
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice(pattern));
        RegexpMatcher actual = regexp.matcher(utf8Slice(""));
        for (String input : inputs) {
            Slice source = utf8Slice("padding" + input).slice(7, utf8Slice(input).length());
            String escaped = input.replace("\r", "\\r").replace("\n", "\\n");
            // A UTF-16 offset inside a surrogate pair has no UTF-8 offset, so the loops skip it.
            for (int start = 0; start <= input.length(); start++) {
                if (splitsSurrogatePair(input, start)) {
                    continue;
                }
                for (int end = start; end <= input.length(); end++) {
                    if (splitsSurrogatePair(input, end)) {
                        continue;
                    }
                    String description = "%s on [%s] [%s, %s)".formatted(pattern, escaped, start, end);
                    int byteStart = utf8Offset(input, start);
                    int byteEnd = utf8Offset(input, end);
                    Matcher expected = jdk.matcher(input).region(start, end);
                    actual.reset(source, byteStart, byteEnd);
                    while (expected.find()) {
                        assertSameMatch(description + " find", input, true, expected, actual.find() ? actual.toMatchResult() : null);
                    }
                    assertThat(actual.find()).as(description + " extra find").isFalse();
                    if (compareFindsAfterFailure) {
                        assertSameMatch(description + " find after failure", input, expected.find(), expected, actual.find() ? actual.toMatchResult() : null);
                    }
                    assertSameMatch(description + " lookingAt", input, expected.lookingAt(), expected, actual.lookingAt() ? actual.toMatchResult() : null);
                    if (compareFindsAfterFailure) {
                        assertSameMatch(description + " find after lookingAt", input, expected.find(), expected, actual.find() ? actual.toMatchResult() : null);
                    }
                    assertSameMatch(description + " matches", input, expected.matches(), expected, actual.matches() ? actual.toMatchResult() : null);
                    if (compareFindsAfterFailure) {
                        assertSameMatch(description + " find after matches", input, expected.find(), expected, actual.find() ? actual.toMatchResult() : null);
                    }
                    for (int findStart = 0; findStart <= input.length(); findStart++) {
                        if (splitsSurrogatePair(input, findStart)) {
                            continue;
                        }
                        Matcher restarted = jdk.matcher(input).region(start, end);
                        actual.reset(source, byteStart, byteEnd);
                        boolean actualFound = actual.find(utf8Offset(input, findStart));
                        assertSameMatch(description + " find(" + findStart + ")", input, restarted.find(findStart), restarted, actualFound ? actual.toMatchResult() : null);
                        assertSameMatch(description + " find after find(" + findStart + ")", input, restarted.find(), restarted, actual.find() ? actual.toMatchResult() : null);
                        // find(int) must forget the last match even when the region already covers the whole input.
                        actualFound = actual.find(utf8Offset(input, findStart));
                        assertSameMatch(description + " find(" + findStart + ") again", input, restarted.find(findStart), restarted, actualFound ? actual.toMatchResult() : null);
                        assertSameMatch(description + " find after find(" + findStart + ") again", input, restarted.find(), restarted, actual.find() ? actual.toMatchResult() : null);
                    }

                    Matcher transparent = jdk.matcher(input).region(start, end).useTransparentBounds(true).useAnchoringBounds(false);
                    boolean found = transparent.find();
                    assertThat(regexp.find(source, byteStart, byteEnd)).as(description + " ranged find").isEqualTo(found);
                    assertSameMatch(description + " ranged find", input, found, transparent, regexp.findResult(source, byteStart, byteEnd));
                    boolean lookingAt = transparent.lookingAt();
                    assertThat(regexp.lookingAt(source, byteStart, byteEnd)).as(description + " ranged lookingAt").isEqualTo(lookingAt);
                    assertSameMatch(description + " ranged lookingAt", input, lookingAt, transparent, regexp.lookingAtResult(source, byteStart, byteEnd));
                    boolean matches = transparent.matches();
                    assertThat(regexp.matches(source, byteStart, byteEnd)).as(description + " ranged matches").isEqualTo(matches);
                    assertSameMatch(description + " ranged matches", input, matches, transparent, regexp.matchesResult(source, byteStart, byteEnd));
                }
            }
        }
    }

    private static boolean splitsSurrogatePair(String input, int utf16Offset)
    {
        return utf16Offset < input.length() && Character.isLowSurrogate(input.charAt(utf16Offset));
    }

    private static void assertSameMatch(String description, String input, boolean expectedMatched, Matcher expected, MatchResult actual)
    {
        assertThat(actual != null).as(description).isEqualTo(expectedMatched);
        if (expectedMatched) {
            assertSameGroups(description, input, expected, actual);
        }
    }

    private static void assertSameGroups(String description, String input, Matcher expected, MatchResult actual)
    {
        assertThat(actual.groupCount())
                .as(description + " capturing group count")
                .isEqualTo(expected.groupCount());
        for (int group = 0; group <= expected.groupCount(); group++) {
            assertThat(actual.start(group))
                    .as(description + " group " + group + " start")
                    .isEqualTo(utf8Offset(input, expected.start(group)));
            assertThat(actual.end(group))
                    .as(description + " group " + group + " end")
                    .isEqualTo(utf8Offset(input, expected.end(group)));
            assertThat(actual.groupUtf8(group))
                    .as(description + " group " + group + " text")
                    .isEqualTo(expected.group(group));
        }
    }

    @Test
    public void testFindAfterFailureDiffersFromJdkBacktracking()
    {
        // A recorded difference from the JDK, whose backtracking moves its resume point for \d{3} but not \d\d\d.
        Matcher quantified = Pattern.compile("\\d{3}").matcher("123 45 x");
        assertThat(quantified.find(4)).isFalse();
        assertThat(quantified.find()).isFalse();
        Matcher spelledOut = Pattern.compile("\\d\\d\\d").matcher("123 45 x");
        assertThat(spelledOut.find(4)).isFalse();
        assertThat(spelledOut.find()).isTrue();
        assertThat(spelledOut.start()).isZero();
        assertThat(spelledOut.end()).isEqualTo(3);

        RegexpMatcher matcher = JavaRegexp.compile(utf8Slice("\\d{3}")).matcher(utf8Slice("123 45 x"));
        assertThat(matcher.find(4)).isFalse();
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isZero();
        assertThat(matcher.end()).isEqualTo(3);
    }

    @Test
    public void testUnixMultilineCaretUsesContextSensitiveFallback()
    {
        String pattern = "(?dm)^";
        Prog program = Compiler.compile(JavaRegexpParser.parse(utf8Slice(pattern), JavaRegexp.Options.defaults().parseFlags()).regexp());
        assertThat(program.hasTextDependentAssertions()).isTrue();

        // Exceed BitState's unanchored limit so the public matcher also exercises NFA assertions.
        String input = "a".repeat(program.unanchoredBitStateTextMaxSize() + 1) + "\n";
        RegexpMatcher actual = JavaRegexp.compile(utf8Slice(pattern)).matcher(utf8Slice(input));
        Matcher expected = Pattern.compile(pattern).matcher(input);
        while (expected.find()) {
            assertThat(actual.find()).isTrue();
            assertThat(actual.start()).isEqualTo(expected.start());
            assertThat(actual.end()).isEqualTo(expected.end());
        }
        assertThat(actual.find()).isFalse();
    }

    @Test
    public void testUnixMultilineCaretBeforeByteUsesDfa()
    {
        // A caret after which every path to a match consumes a byte is never at the end of the
        // input, so both programs drop its end-of-input check and the search runs on the DFA.
        JavaRegexp regexp = JavaRegexp.compile(utf8Slice("(?dm)^ab+|ab+$"));
        Prog program = regexp.forwardProgramForDiagnostics();
        assertThat(program.hasTextDependentAssertions()).isFalse();
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNull();

        // A match of variable length takes its start from the reverse program.
        int[] groups = new int[2];
        assertThat(regexp.findInto(utf8Slice("x\nabb"), groups)).isTrue();
        assertThat(groups).containsExactly(2, 5);
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNotNull();
        Prog reverse = regexp.reverseProgramIfComputedForDiagnostics();
        assertThat(reverse).isNotNull();
        assertThat(reverse.hasTextDependentAssertions()).isFalse();
        assertThat(reverse.cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH)).isNotNull();
    }

    @Test
    public void testFullCharacterClassesAndDotNewlineMatchJdk()
    {
        List<String> inputs = List.of("ab", "a\nb", "a\rb", "a\r\nb", "a\u0085b", "a\u2028b", "a\u2029b", "aé💰b", "xa\nby");
        for (String atom : List.of("[\\s\\S]", "[\\d\\D]", "[\\w\\W]", "[^\\s\\S]", ".", "(?s:.)", "(?-s:.)")) {
            for (String prefix : List.of("", "(?s)", "(?d)")) {
                for (String repeat : List.of("", "{0,100}", "+")) {
                    String pattern = prefix + "a(" + atom + repeat + ")b";
                    assertMatchesJava25(pattern, OptionProfile.DEFAULT, inputs);
                    Pattern jdk = Pattern.compile(pattern);
                    JavaRegexp java = JavaRegexp.compile(utf8Slice(pattern));
                    for (String input : inputs) {
                        Matcher expected = jdk.matcher(input);
                        Slice source = utf8Slice("padding" + input).slice(7, utf8Slice(input).length());
                        RegexpMatcher actual = java.matcher(source);
                        boolean matched = expected.find();
                        assertThat(actual.find()).as("%s %s", pattern, input).isEqualTo(matched);
                        if (matched) {
                            assertThat(actual.group(0)).isEqualTo(utf8Slice(expected.group(0)));
                            assertThat(actual.group(1)).isEqualTo(utf8Slice(expected.group(1)));
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testCorpusIdentityAndCompileAcceptance()
            throws NoSuchAlgorithmException
    {
        assertThat(CORPUS.patterns()).hasSize(PATTERN_COUNT);
        assertThat(CORPUS.cases()).hasSize(CASE_COUNT);
        assertThat(corpusSha256(CORPUS)).isEqualTo(CORPUS_SHA256);

        for (GeneratedPattern generatedPattern : CORPUS.patterns()) {
            String description = generatedPattern.description();
            assertThatCode(() -> Pattern.compile(generatedPattern.pattern(), generatedPattern.options().jdkFlags()))
                    .as(description + " must compile with Java 25")
                    .doesNotThrowAnyException();
            assertThatCode(() -> JavaRegexp.compile(
                    utf8Slice(generatedPattern.pattern()),
                    generatedPattern.options().newJavaOptions()))
                    .as(description + " must compile with JavaRegexp")
                    .doesNotThrowAnyException();

            Pattern jdkPattern = Pattern.compile(generatedPattern.pattern(), generatedPattern.options().jdkFlags());
            JavaRegexp javaRegexp = JavaRegexp.compile(
                    utf8Slice(generatedPattern.pattern()),
                    generatedPattern.options().newJavaOptions());
            assertThat(javaRegexp.capturingGroupCount())
                    .as(description + " capturing group count")
                    .isEqualTo(jdkPattern.matcher("").groupCount());
            assertThat(javaRegexp.namedCapturingGroups())
                    .as(description + " named capturing groups")
                    .containsExactlyInAnyOrderEntriesOf(generatedPattern.namedGroups());
        }
    }

    @Test
    public void testOperationsAndCapturesMatchJava25()
    {
        for (DifferentialCase testCase : CORPUS.cases()) {
            Pattern jdkPattern = Pattern.compile(testCase.pattern().pattern(), testCase.pattern().options().jdkFlags());
            JavaRegexp javaRegexp = JavaRegexp.compile(
                    utf8Slice(testCase.pattern().pattern()),
                    testCase.pattern().options().newJavaOptions());

            for (Operation operation : Operation.values()) {
                assertOperation(testCase, operation, jdkPattern, javaRegexp);
            }
        }
    }

    @Test
    public void testIsAsciiPropertyMatchesJava25()
    {
        for (OptionProfile options : List.of(OptionProfile.DEFAULT, OptionProfile.UNICODE_CHARACTER_CLASSES)) {
            assertMatchesJava25("\\p{IsASCII}", options, List.of("A", "\u007F", "\u0080", "é", "💰"));
            assertMatchesJava25("\\P{IsASCII}", options, List.of("A", "\u007F", "\u0080", "é", "💰"));
        }

        List<String> caseFoldInputs = List.of("A", "a", "\u007F", "\u0080", "K", "ſ", "ı", "İ");
        for (String property : List.of("ASCII", "IsASCII")) {
            for (String prefix : List.of("(?iu)", "(?iU)")) {
                assertMatchesJava25(prefix + "\\p{" + property + "}", OptionProfile.DEFAULT, caseFoldInputs);
                assertMatchesJava25(prefix + "\\P{" + property + "}", OptionProfile.DEFAULT, caseFoldInputs);
                assertMatchesJava25(prefix + "[\\p{" + property + "}]", OptionProfile.DEFAULT, caseFoldInputs);
                assertMatchesJava25(prefix + "[\\P{" + property + "}]", OptionProfile.DEFAULT, caseFoldInputs);
            }
        }

        assertMatchesJava25("(?iu)[\\x00-\\x7f]", OptionProfile.DEFAULT, caseFoldInputs);
    }

    @Test
    public void testQuotedCharacterClassAtomsMatchJava25()
    {
        List<QuotedClassCase> testCases = List.of(
                quotedClassCase("[a-\\Qz\\E]", OptionProfile.DEFAULT, "a", "m", "z", "-"),
                quotedClassCase("[\\Qa\\E-z]", OptionProfile.DEFAULT, "a", "m", "z", "-"),
                quotedClassCase("[a-\\Qxz\\E]", OptionProfile.DEFAULT, "m", "x", "z", "-"),
                quotedClassCase("[\\Qax\\E-z]", OptionProfile.DEFAULT, "a", "m", "x", "z"),
                quotedClassCase("[a\\Q-]&&[\\Ez]", OptionProfile.DEFAULT, "a", "-", "]", "&", "[", "z"),
                quotedClassCase("[\\Q\\E]a]", OptionProfile.DEFAULT, "]", "a", "^"),
                quotedClassCase("[\\Q\\E^a]", OptionProfile.DEFAULT, "^", "a", "z"),
                quotedClassCase("[a-\\Q\\E]", OptionProfile.DEFAULT, "a", "-", "m"),
                quotedClassCase("[a-\\Q\\E[b]]", OptionProfile.DEFAULT, "a", "-", "b", "m"),
                quotedClassCase("[\\Qa-z\\E&&[m]]", OptionProfile.DEFAULT, "a", "-", "m", "z"),
                quotedClassCase("[\\Qa\\E-z&&[m]]", OptionProfile.DEFAULT, "a", "m", "z"),
                quotedClassCase("[a&\\Q\\E&b]", OptionProfile.DEFAULT, "a", "&", "b"),
                quotedClassCase("[a&\\Qx\\E&b]", OptionProfile.DEFAULT, "a", "&", "x", "b"),
                quotedClassCase("[a- \\Qz\\E]", OptionProfile.COMMENTS, "a", "m", "z", "-"),
                quotedClassCase("[a- # range endpoint\n \\Qz\\E]", OptionProfile.COMMENTS, "a", "m", "z", "-"),
                quotedClassCase("[a& &b]", OptionProfile.COMMENTS, "a", "&", "b"),
                quotedClassCase("[a&# logical intersection\n &b]", OptionProfile.COMMENTS, "a", "&", "b"),
                quotedClassCase("[\\Q #\\E]", OptionProfile.COMMENTS, " ", "#", "a"),
                quotedClassCase("[\\Q\\E # before first atom\n ^a]", OptionProfile.COMMENTS, "^", "a", "b"),
                quotedClassCase("[a-\\Q💰\\E]", OptionProfile.DEFAULT, "a", "z", "💰", "🤑"),
                quotedClassCase("[\\Q💰\\E-🤑]", OptionProfile.DEFAULT, "💰", "💵", "🤑", "z"),
                quotedClassCase("[\\Qa\\E-z]", OptionProfile.CASE_INSENSITIVE, "A", "M", "Z", "-"),
                quotedClassCase("[\\Qé\\E-é]", OptionProfile.UNICODE_CASE_INSENSITIVE, "é", "É", "e"));

        for (QuotedClassCase testCase : testCases) {
            assertMatchesJava25(testCase.pattern(), testCase.options(), testCase.inputs());
        }
    }

    @Test
    public void testQuotedCharacterClassRangeRejectionsMatchJava25()
    {
        for (String pattern : List.of("[z-\\Qa\\E]", "[🤑-\\Q💰\\E]", "[a-\\Q-\\E]")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_RANGE);
        }
        assertRejectsJava25("[a-\\Q\\E # no endpoint\n ]", OptionProfile.COMMENTS, RegexpParseErrorCode.BAD_CHAR_RANGE);
    }

    @Test
    public void testCharacterClassIntersectionsMatchJava25()
    {
        // The JDK collects single characters below U+0100 separately from the other members and reads
        // them when the class closes. An empty operand after '&&' keeps those characters when they are
        // all the class has, keeps only the last member when that member was stored separately, and is
        // otherwise an error. Under Unicode case folding, 'k' is stored separately because its case
        // partners include U+212A.
        List<String> inputs = List.of("a", "b", "c", "&", " ", "0", "5", "ā", "Ā", "k", "K", "\u212A");
        for (String pattern : List.of("[a&&&b]", "[a&&[b]&c]", "[c\\d&&]", "[bā&&]", "(?x)[a& &&b]", "(?iu)[āk&&]", "[\\d&&[0-5]&&]")) {
            assertMatchesJava25(pattern, OptionProfile.DEFAULT, inputs);
        }
        for (String pattern : List.of("[&&&a]", "[\\db&&]", "(?i)[āk&&]")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_CLASS);
        }
        // Every other character with case partners outside Latin-1 is stored separately too. 'ß' is
        // left out, because only JDK 26 matches it against U+1E9E, so JDK 25 stores it with the others.
        List<String> casePartners = List.of("ā", "ÿ", "\u0178", "µ", "\u039C", "\u03BC", "I", "i", "\u0130", "\u0131", "S", "s", "\u017F", "K", "k", "\u212A", "Å", "å", "\u212B");
        for (String member : List.of("ÿ", "µ", "I", "i", "S", "s", "K", "Å", "å")) {
            assertMatchesJava25("(?iu)[ā" + member + "&&]", OptionProfile.DEFAULT, casePartners);
        }
    }

    @Test
    public void testQuotesRewrittenBeforeParsingMatchJava25()
    {
        // The JDK rewrites each quote into escapes before parsing. An escape before the quote
        // continues past an empty quote and into a quoted letter, but not into a digit that starts
        // a quote.
        assertMatchesJava25("\\x4\\Q\\E1", OptionProfile.DEFAULT, List.of("A", "x41"));
        assertMatchesJava25("\\x\\Q\\E41", OptionProfile.DEFAULT, List.of("A", "x41"));
        assertMatchesJava25("\\c\\Q\\EA", OptionProfile.DEFAULT, List.of("\u0001", "cA"));
        assertMatchesJava25("\\x4\\QA\\E", OptionProfile.DEFAULT, List.of("J", "A", "x4A"));
        // A quote inside a comment still escapes the characters after the comment ends.
        assertMatchesJava25("(?x)a#\\Q\n.", OptionProfile.DEFAULT, List.of("a.", "ab", "a"));
        // After skipping the comment, \0 sees the backslash produced from the later \Q, not an octal digit.
        assertRejectsJava25("(?x)\\0#\\Q\n\\Q\\E1", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_ESCAPE);
    }

    @Test
    public void testCommentsModeReadsMatchJava25()
    {
        // A count's first digit is read as written, and every later character past whitespace and comments.
        assertMatchesJava25("(?x)a{1 2}", OptionProfile.DEFAULT, List.of("a", "a".repeat(12)));
        assertMatchesJava25("(?x)a{1# comment\n2}", OptionProfile.DEFAULT, List.of("a", "a".repeat(12)));
        assertRejectsJava25("(?x)a{ 1}", OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
        // Whitespace may separate '(' from '?', '<' from a group name, and the characters of the name, but not
        // '?' from what follows.
        assertMatchesJava25("(?x)( ?< n a>a)", OptionProfile.DEFAULT, List.of("a", " a"));
        assertThat(JavaRegexp.compile(utf8Slice("(?x)( ?< n a>a)")).namedCapturingGroups())
                .isEqualTo(Pattern.compile("(?x)( ?< n a>a)").namedGroups())
                .isEqualTo(Map.of("na", 1));
        assertRejectsJava25("(?x)(? <n>a)", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_PERL_OP);
        // A class drops an '&' that whitespace separates from a next character other than '&', which is then an atom.
        assertMatchesJava25("(?x)[& ]x]", OptionProfile.DEFAULT, List.of("&", "]", "x", " ", "]x"));
        assertRejectsJava25("(?x)[a& ]", OptionProfile.DEFAULT, RegexpParseErrorCode.MISSING_BRACKET);
        // The class resumes one character back, so when a comment ends at a terminator other than LF or CR, the
        // terminator is a member, and so is the comment's last character if it has text after '#'.
        for (String pattern : List.of("(?x)[a&#c\u2028x]", "(?x)[a&#c\u2029x]", "(?x)[a&#c\u0085x]", "(?dx)[a&#c\0x]", "(?x)[&#&\u2028]", "(?x)[a&#\u2028x]")) {
            assertMatchesJava25(pattern, OptionProfile.DEFAULT, List.of("a", "c", "x", "&", "#", "\u2028", "\u2029", "\u0085", "\0"));
        }
    }

    @Test
    public void testCountsWithoutAtomsMatchJava25()
    {
        // A count in atom position, including right after another repetition, repeats the empty
        // match, but a leading '*', '+', or '?' is an error.
        for (String pattern : List.of("{2}x", "a|{0}x", "({0}x)", "(?i){2}a", "\\Q\\E{2}", "x{2}{3}", "x*{2}", "(?x)x{2} {3}")) {
            assertMatchesJava25(pattern, OptionProfile.DEFAULT, List.of("", "a", "x", "xx", "xxx", "X", "A"));
        }
        for (String pattern : List.of("*x", "+x", "?x")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
        }
        assertRejectsJava25("{x", OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
        for (String pattern : List.of("x**", "x{2}*", "{2}?*")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_REPEAT_OP);
        }
    }

    @Test
    public void testRepetitionRangesMatchJava25()
    {
        // An inverted range, or a count past the int range, is an illegal range whatever its size.
        for (String pattern : List.of("a{2,1}", "a{1002,1001}", "a{2000,1500}", "a{2147483648}", "a{1,2147483648}")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
        }
        // The JDK accepts in-order counts above Regulator's limit of 1,000.
        for (String pattern : List.of("a{1001,1002}", "a{9999,20000}", "a{2147483647}")) {
            assertThatCode(() -> Pattern.compile(pattern)).as(pattern).doesNotThrowAnyException();
            assertThatThrownBy(() -> JavaRegexp.compile(utf8Slice(pattern)))
                    .as(pattern)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.REPEAT_SIZE));
        }
    }

    @Test
    public void testInlineFlagsMatchJava25()
    {
        // Canonical equivalence is off unless a flag group turns it on, so clearing it changes nothing.
        for (String pattern : List.of("(?-c)a", "(?c-c)a", "(?i-c:a)")) {
            assertMatchesJava25(pattern, OptionProfile.DEFAULT, List.of("a", "A", "b"));
        }
        assertRejectsJava25("(?c", OptionProfile.DEFAULT, RegexpParseErrorCode.MISSING_PAREN);
        // The flags after '-' end at a second '-'.
        assertRejectsJava25("(?i-m-s)a", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_PERL_OP);
    }

    @Test
    public void testEscapesMatchJava25()
    {
        // A backslash before any non-ASCII character escapes it, inside and outside a class.
        for (String pattern : List.of("\\é", "[\\é]", "\\ж", "\\٣", "\\💰", "[\\💰]", "[\\x00-\\💰]")) {
            assertMatchesJava25(pattern, OptionProfile.DEFAULT, List.of("é", "ж", "٣", "💰", "e", "\\"));
        }
        // A trailing backslash reads as U+0000, so it leaves the class unclosed, or after a range's '-'
        // ends an illegal range when the range starts above U+0000.
        for (String pattern : List.of("[\\", "[\\x00-\\", "[\\\\", "[a\\", "[a[\\", "[[\\", "[a&&\\", "(?x)[\\x00- \\")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.MISSING_BRACKET);
        }
        for (String pattern : List.of("[a-\\", "[^a-\\", "[]-\\", "[\\\\-\\", "[a[b-\\", "[a&&[b-\\", "(?x)[a- \\")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_RANGE);
        }
        // A class rejects the boundary \b, and a class escape cannot end a range.
        assertRejectsJava25("[\\b]", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_ESCAPE);
        for (String pattern : List.of("[a-\\d]", "[a-\\D]", "[a-\\h]", "[a-\\H]", "[a-\\s]", "[a-\\S]", "[a-\\V]", "[a-\\w]", "[a-\\W]")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_RANGE);
        }
        // \b{ is the grapheme boundary only when g follows the brace; otherwise the brace is a repetition.
        assertRejectsJava25("\\b{gx}", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_ESCAPE);
        assertRejectsJava25("\\b{w}", OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
        assertRejectsJava25("(?x)\\b{ g}", OptionProfile.DEFAULT, RegexpParseErrorCode.REPEAT_ARGUMENT);
    }

    private static void assertMatchesJava25(String pattern, OptionProfile options, List<String> inputs)
    {
        Pattern jdkPattern = Pattern.compile(pattern, options.jdkFlags());
        JavaRegexp javaRegexp = JavaRegexp.compile(utf8Slice(pattern), options.newJavaOptions());
        for (String input : inputs) {
            assertThat(javaRegexp.matches(utf8Slice(input)))
                    .as("/" + pattern + "/ flags=" + options + " input=\"" + input + "\"")
                    .isEqualTo(jdkPattern.matcher(input).matches());
        }
    }

    @Test
    public void testQuotedLiteralCaseFoldingMatchesJava25()
    {
        List<String> inputs = List.of("", "a", "A", "AA", "k", "K", "K", "é", "É", "ÉÉ", "aa", "ak", "aK");
        for (String literal : List.of("a", "A", "K", "é", "É")) {
            for (String suffix : List.of("", "+", "{2}", "\\Q\\E?", "(?-i:k)")) {
                for (OptionProfile options : List.of(OptionProfile.DEFAULT, OptionProfile.CASE_INSENSITIVE, OptionProfile.UNICODE_CASE_INSENSITIVE)) {
                    assertMatchesJava25("\\Q" + literal + "\\E" + suffix, options, inputs);
                }
                for (String flags : List.of("(?i)", "(?iu)", "(?iU)")) {
                    assertMatchesJava25(flags + "\\Q" + literal + "\\E" + suffix, OptionProfile.DEFAULT, inputs);
                }
            }
        }
    }

    @Test
    public void testPropertyCaseFoldingMatchesJava25()
    {
        List<String> inputs = List.of("a", "A", "é", "É", "ǅ", "ẖ", "ª", "K", "ı", "İ", "ſ", "1", "\n", "💰");
        for (String property : List.of(
                "Lu",
                "Ll",
                "Lt",
                "IsLu",
                "gc=Lu",
                "general_category=Ll",
                "javaLowerCase",
                "IsjavaLowerCase",
                "javaUpperCase",
                "javaTitleCase",
                "Lower",
                "Upper",
                "Alpha",
                "ASCII",
                "IsLowercase",
                "IsUppercase",
                "IsTitlecase")) {
            for (String flags : List.of("", "(?i)", "(?iu)", "(?iU)")) {
                for (String polarity : List.of("p", "P")) {
                    String expression = "\\" + polarity + "{" + property + "}";
                    assertMatchesJava25(flags + expression, OptionProfile.DEFAULT, inputs);
                    assertMatchesJava25(flags + "[" + expression + "&&[a-zéÉǅẖªKıſ]]", OptionProfile.DEFAULT, inputs);
                }
            }
        }
        // Unicode character classes read a bare POSIX name in any case.
        for (String property : List.of("lower", "UPPER")) {
            for (String flags : List.of("(?U)", "(?iU)")) {
                assertMatchesJava25(flags + "\\p{" + property + "}", OptionProfile.DEFAULT, inputs);
            }
        }
        assertMatchesJava25("(?i)[\\P{Lower}&&a]", OptionProfile.DEFAULT, inputs);
        assertMatchesJava25("(?i:\\p{Lower})(?-i:\\p{Lower})", OptionProfile.DEFAULT, List.of("Aa", "AA", "aa"));
    }

    @Test
    public void testPredefinedClassCaseFoldingMatchesJava25()
    {
        // Java never folds a predefined class: under Unicode case folding without Unicode character
        // classes, \w matches none of the non-ASCII case partners of its letters.
        List<String> inputs = List.of("a", "A", "é", "É", "ǅ", "ẖ", "ª", "K", "ı", "İ", "ſ", "1", "\n", "💰");
        for (String expression : List.of("\\w", "\\W", "[\\w]", "[^\\w]", "[\\W]")) {
            for (String flags : List.of("(?i)", "(?iu)", "(?iU)")) {
                assertMatchesJava25(flags + expression, OptionProfile.DEFAULT, inputs);
            }
        }
    }

    @Test
    public void testRangeCaseFoldingMatchesJava25()
    {
        assertMatchesJava25("(?iu)[a-z]", OptionProfile.DEFAULT, List.of("a", "A", "é", "É", "ǅ", "ẖ", "ª", "K", "ı", "İ", "ſ", "1", "\n", "💰"));

        // A range matches a character when the character, its upper case, or the lower case of its
        // upper case is in the range, so unlike [K], [K-K] does not match the Kelvin sign. JDK 26
        // also matches a character whose upper case, or the lower case of its upper case, is one of
        // the range's closing characters, and JDK 25 does not, so no range here holds the source of
        // a closing fold, such as the Kelvin sign or final sigma.
        List<String> rangeInputs = List.of("K", "k", "\u212A", "I", "i", "İ", "ı", "Å", "å", "\u212B", "Θ", "θ", "ϑ", "\u03F4", "x");
        for (String range : List.of("A-Z", "K-K", "Å-Å", "Θ-Θ")) {
            assertMatchesJava25("(?iu)[" + range + "]", OptionProfile.DEFAULT, rangeInputs);
            assertMatchesJava25("(?iu)[^" + range + "]", OptionProfile.DEFAULT, rangeInputs);
        }
        assertMatchesJava25("(?iu)[K]", OptionProfile.DEFAULT, rangeInputs);
        assertMatchesJava25("(?iu)[a-z&&[A-Z]]", OptionProfile.DEFAULT, rangeInputs);
        assertMatchesJava25("(?iu)[K-K]|x", OptionProfile.DEFAULT, rangeInputs);
    }

    @Test
    public void testLatin1AndPrefixedPropertiesMatchJava25()
    {
        List<String> inputs = List.of("a", "A", "0", "_", " ", "\n", "é", "É", "ÿ", "Ā", "ǅ", "K", "ſ", "ﬀ", "😀");
        for (String property : List.of("L1", "IsL1", "gc=L1", "general_category=L1", "gc=Lower", "general_category=Lower", "gc=Upper", "gc=ASCII", "gc=Alpha", "gc=Space")) {
            for (String flags : List.of("", "(?i)", "(?iu)", "(?U)", "(?iU)")) {
                for (String sign : List.of("p", "P")) {
                    String expression = "\\" + sign + "{" + property + "}";
                    assertMatchesJava25(flags + expression, OptionProfile.DEFAULT, inputs);
                    assertMatchesJava25(flags + "[" + expression + "&&[a-zA-ZéÉÿĀǅKſ]]", OptionProfile.DEFAULT, inputs);
                }
            }
        }
    }

    @Test
    public void testPrefixedJavaPropertiesMatchJava25()
    {
        List<String> inputs = List.of("a", "A", "é", "É", "ǅ", "K", "ı", "ſ", "0", "_", "$", " ", "\n", "\u0085", "\u00A0", "\u200C", "中", "(", "😀", "\u0378");
        for (String property : List.of(
                "javaLowerCase",
                "javaUpperCase",
                "javaAlphabetic",
                "javaIdeographic",
                "javaTitleCase",
                "javaDigit",
                "javaDefined",
                "javaLetter",
                "javaLetterOrDigit",
                "javaJavaIdentifierStart",
                "javaJavaIdentifierPart",
                "javaUnicodeIdentifierStart",
                "javaUnicodeIdentifierPart",
                "javaIdentifierIgnorable",
                "javaSpaceChar",
                "javaWhitespace",
                "javaISOControl",
                "javaMirrored")) {
            for (String family : List.of("", "gc=", "general_category=")) {
                for (String flags : List.of("", "(?i)", "(?iu)", "(?U)", "(?iU)")) {
                    for (String sign : List.of("p", "P")) {
                        String expression = "\\" + sign + "{" + family + property + "}";
                        assertMatchesJava25(flags + expression, OptionProfile.DEFAULT, inputs);
                        assertMatchesJava25(flags + "[" + expression + "&&[^0]]", OptionProfile.DEFAULT, inputs);
                    }
                }
            }
        }
        for (String property : List.of("sc=javaLowerCase", "blk=javaLowerCase", "gc=IsjavaLowerCase", "gc=javaDoesNotExist", "general_category=javaDoesNotExist")) {
            assertRejectsJava25("\\p{" + property + "}", OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_RANGE);
        }
    }

    @Test
    public void testTruncatedPropertyEscapeMatchesJava25()
    {
        for (String pattern : List.of("\\p", "[\\p", "a\\P")) {
            assertRejectsJava25(pattern, OptionProfile.DEFAULT, RegexpParseErrorCode.BAD_CHAR_RANGE);
        }
    }

    private static QuotedClassCase quotedClassCase(String pattern, OptionProfile options, String... inputs)
    {
        return new QuotedClassCase(pattern, options, List.of(inputs));
    }

    private static void assertRejectsJava25(String pattern, OptionProfile options, RegexpParseErrorCode errorCode)
    {
        assertThatThrownBy(() -> Pattern.compile(pattern, options.jdkFlags()))
                .as("Java 25 must reject /" + pattern + "/ flags=" + options)
                .isInstanceOf(PatternSyntaxException.class);
        assertThatThrownBy(() -> JavaRegexp.compile(utf8Slice(pattern), options.newJavaOptions()))
                .as("JavaRegexp must reject /" + pattern + "/ flags=" + options)
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(errorCode));
    }

    private static void assertOperation(
            DifferentialCase testCase,
            Operation operation,
            Pattern jdkPattern,
            JavaRegexp javaRegexp)
    {
        Matcher jdkMatcher = jdkPattern.matcher(testCase.input());
        boolean expectedMatched = operation.execute(jdkMatcher);
        Slice input = utf8Slice(testCase.input());
        boolean actualMatched = operation.execute(javaRegexp, input);
        MatchResult actualResult = operation.result(javaRegexp, input);
        String description = testCase.description(operation);

        assertThat(actualMatched)
                .as(description + " boolean result")
                .isEqualTo(expectedMatched);
        assertThat(actualResult != null)
                .as(description + " MatchResult presence")
                .isEqualTo(expectedMatched);
        if (!expectedMatched) {
            return;
        }

        assertSameGroups(description, testCase.input(), jdkMatcher, actualResult);
        for (String groupName : testCase.pattern().namedGroups().keySet()) {
            assertThat(actualResult.groupUtf8(groupName))
                    .as(description + " named group " + groupName)
                    .isEqualTo(jdkMatcher.group(groupName));
        }
    }

    private static Corpus generateCorpus()
    {
        Random random = new Random(CORPUS_SEED);
        List<GeneratedPattern> patterns = new ArrayList<>(PATTERN_COUNT);
        List<DifferentialCase> cases = new ArrayList<>(CASE_COUNT);
        for (int patternIndex = 0; patternIndex < PATTERN_COUNT; patternIndex++) {
            GeneratedPattern pattern = generatePattern(random, patternIndex);
            patterns.add(pattern);

            List<String> inputs = new ArrayList<>(INPUTS_PER_PATTERN);
            inputs.addAll(pattern.requiredInputs());
            while (inputs.size() < INPUTS_PER_PATTERN) {
                inputs.add(FROZEN_INPUTS.get(random.nextInt(FROZEN_INPUTS.size())));
            }
            if (inputs.size() != INPUTS_PER_PATTERN) {
                throw new IllegalStateException(pattern.description() + " generated too many required inputs");
            }
            for (int inputIndex = 0; inputIndex < inputs.size(); inputIndex++) {
                cases.add(new DifferentialCase(patternIndex, inputIndex, pattern, inputs.get(inputIndex)));
            }
        }
        return new Corpus(List.copyOf(patterns), List.copyOf(cases));
    }

    private static GeneratedPattern generatePattern(Random random, int patternIndex)
    {
        String firstAsciiWord = ASCII_WORDS[random.nextInt(ASCII_WORDS.length)];
        String secondAsciiWord = ASCII_WORDS[random.nextInt(ASCII_WORDS.length)];
        String unicodeWord = UNICODE_WORDS[random.nextInt(UNICODE_WORDS.length)];
        return switch (patternIndex % 32) {
            case 0 -> pattern(patternIndex, Pattern.quote(firstAsciiWord), OptionProfile.DEFAULT, List.of(firstAsciiWord), Map.of());
            case 1 -> pattern(
                    patternIndex,
                    "(?:" + firstAsciiWord + "|" + secondAsciiWord + ")+",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, secondAsciiWord + firstAsciiWord),
                    Map.of());
            case 2 -> pattern(
                    patternIndex,
                    "(" + firstAsciiWord + ")(" + secondAsciiWord + ")?",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, firstAsciiWord + secondAsciiWord),
                    Map.of());
            case 3 -> pattern(
                    patternIndex,
                    "(?<word>" + firstAsciiWord + ")(?<suffix>" + secondAsciiWord + ")?",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, firstAsciiWord + secondAsciiWord),
                    Map.of("word", 1, "suffix", 2));
            case 4 -> pattern(patternIndex, "[a-z&&[^xyz]]+", OptionProfile.DEFAULT, List.of("abc", "xyz"), Map.of());
            case 5 -> pattern(patternIndex, "[a-z&&[m-z]]+", OptionProfile.DEFAULT, List.of("mop", "alpha"), Map.of());
            case 6 -> pattern(
                    patternIndex,
                    "\\A(?:" + firstAsciiWord + "|" + secondAsciiWord + ")+\\z",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, "x" + firstAsciiWord),
                    Map.of());
            case 7 -> pattern(
                    patternIndex,
                    "^" + firstAsciiWord + "$",
                    OptionProfile.MULTILINE,
                    List.of("x\n" + firstAsciiWord + "\ny", "x\r\n" + firstAsciiWord + "\r\ny"),
                    Map.of());
            case 8 -> pattern(
                    patternIndex,
                    "(?:" + firstAsciiWord + ")?",
                    OptionProfile.DEFAULT,
                    List.of("", firstAsciiWord),
                    Map.of());
            case 9 -> pattern(
                    patternIndex,
                    "(?U:\\b" + unicodeWord + "\\b)",
                    OptionProfile.DEFAULT,
                    List.of(unicodeWord, "x" + unicodeWord),
                    Map.of());
            case 10 -> pattern(
                    patternIndex,
                    "(?iu:" + firstAsciiWord + ")",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord.toUpperCase(Locale.ROOT), firstAsciiWord),
                    Map.of());
            case 11 -> pattern(
                    patternIndex,
                    "(?i:" + firstAsciiWord + ")(?-i:" + secondAsciiWord + ")",
                    OptionProfile.DEFAULT,
                    List.of(
                            firstAsciiWord.toUpperCase(Locale.ROOT) + secondAsciiWord,
                            firstAsciiWord.toUpperCase(Locale.ROOT) + secondAsciiWord.toUpperCase(Locale.ROOT)),
                    Map.of());
            case 12 -> pattern(patternIndex, "\\p{IsLatin}+", OptionProfile.DEFAULT, List.of("élan", "Журнал"), Map.of());
            case 13 -> pattern(patternIndex, "(?U:\\w+)", OptionProfile.DEFAULT, List.of(unicodeWord, "123_456"), Map.of());
            case 14 -> pattern(
                    patternIndex,
                    firstAsciiWord + " # generated comment\n " + secondAsciiWord,
                    OptionProfile.COMMENTS,
                    List.of(firstAsciiWord + secondAsciiWord),
                    Map.of());
            case 15 -> pattern(patternIndex, "^.$", OptionProfile.DOTALL, List.of("\n", "\u2028"), Map.of());
            case 16 -> pattern(
                    patternIndex,
                    "^" + firstAsciiWord + "$",
                    OptionProfile.UNIX_MULTILINE,
                    List.of("x\n" + firstAsciiWord + "\ny", "x\r" + firstAsciiWord + "\ry"),
                    Map.of());
            case 17 -> pattern(
                    patternIndex,
                    "[" + firstAsciiWord + "]+",
                    OptionProfile.LITERAL,
                    List.of("[" + firstAsciiWord + "]+", firstAsciiWord),
                    Map.of());
            case 18 -> pattern(
                    patternIndex,
                    "(?:" + firstAsciiWord + "){1,3}?",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, firstAsciiWord.repeat(3)),
                    Map.of());
            case 19 -> pattern(patternIndex, "[a-c[m-p]]+", OptionProfile.DEFAULT, List.of("acmp", "xyz"), Map.of());
            case 20 -> pattern(patternIndex, "[a-z&&[^m-p]]+", OptionProfile.DEFAULT, List.of("abcxyz", "mop"), Map.of());
            case 21 -> pattern(patternIndex, "\\h+\\v+", OptionProfile.DEFAULT, List.of("\t\u2007\n\u2029", "abc"), Map.of());
            case 22 -> pattern(
                    patternIndex,
                    "(?<money>💰)(?<accent>é)?",
                    OptionProfile.DEFAULT,
                    List.of("💰", "💰é"),
                    Map.of("money", 1, "accent", 2));
            case 23 -> pattern(
                    patternIndex,
                    "\\Q[" + firstAsciiWord + "]+\\E",
                    OptionProfile.DEFAULT,
                    List.of("[" + firstAsciiWord + "]+"),
                    Map.of());
            case 24 -> pattern(
                    patternIndex,
                    firstAsciiWord + "\\Z",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord + "\r\n", firstAsciiWord + "\ntrailing"),
                    Map.of());
            case 25 -> pattern(
                    patternIndex,
                    "(" + firstAsciiWord + "+?)(" + secondAsciiWord + ")?",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, firstAsciiWord + secondAsciiWord),
                    Map.of());
            case 26 -> pattern(
                    patternIndex,
                    firstAsciiWord,
                    OptionProfile.CASE_INSENSITIVE,
                    List.of(firstAsciiWord.toUpperCase(Locale.ROOT), firstAsciiWord),
                    Map.of());
            case 27 -> pattern(
                    patternIndex,
                    "é" + firstAsciiWord,
                    OptionProfile.UNICODE_CASE_INSENSITIVE,
                    List.of("É" + firstAsciiWord.toUpperCase(Locale.ROOT), "é" + firstAsciiWord),
                    Map.of());
            case 28 -> pattern(
                    patternIndex,
                    "\\w+",
                    OptionProfile.UNICODE_CHARACTER_CLASSES,
                    List.of(unicodeWord, "123_456"),
                    Map.of());
            case 29 -> pattern(
                    patternIndex,
                    "(?x:" + firstAsciiWord + " # scoped\n " + secondAsciiWord + ")",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord + secondAsciiWord),
                    Map.of());
            case 30 -> pattern(
                    patternIndex,
                    "[\\Q" + firstAsciiWord + "\\E]+",
                    OptionProfile.DEFAULT,
                    List.of(firstAsciiWord, "123"),
                    Map.of());
            case 31 -> pattern(patternIndex, "a\\B\u0301", OptionProfile.DEFAULT, List.of("a\u0301", "a"), Map.of());
            default -> throw new AssertionError();
        };
    }

    private static GeneratedPattern pattern(
            int patternIndex,
            String pattern,
            OptionProfile options,
            List<String> requiredInputs,
            Map<String, Integer> namedGroups)
    {
        return new GeneratedPattern(patternIndex, pattern, options, List.copyOf(requiredInputs), Map.copyOf(namedGroups));
    }

    private static String corpusSha256(Corpus corpus)
            throws NoSuchAlgorithmException
    {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update((CORPUS_IDENTITY + "\tseed=" + CORPUS_SEED + "\n").getBytes(StandardCharsets.UTF_8));
        Base64.Encoder encoder = Base64.getEncoder();
        for (DifferentialCase testCase : corpus.cases()) {
            GeneratedPattern pattern = testCase.pattern();
            String namedGroups = pattern.namedGroups().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .map(entry -> entry.getKey() + "=" + entry.getValue())
                    .reduce((left, right) -> left + "," + right)
                    .orElse("-");
            String row = testCase.patternIndex() + "\t" +
                    testCase.inputIndex() + "\t" +
                    encoder.encodeToString(pattern.pattern().getBytes(StandardCharsets.UTF_8)) + "\t" +
                    pattern.options() + "\t" +
                    namedGroups + "\t" +
                    encoder.encodeToString(testCase.input().getBytes(StandardCharsets.UTF_8)) + "\n";
            digest.update(row.getBytes(StandardCharsets.US_ASCII));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static int utf8Offset(String input, int utf16Offset)
    {
        if (utf16Offset < 0) {
            return -1;
        }
        return input.substring(0, utf16Offset).getBytes(StandardCharsets.UTF_8).length;
    }

    private enum Operation
    {
        FIND,
        LOOKING_AT,
        MATCHES;

        public boolean execute(Matcher matcher)
        {
            return switch (this) {
                case FIND -> matcher.find();
                case LOOKING_AT -> matcher.lookingAt();
                case MATCHES -> matcher.matches();
            };
        }

        public boolean execute(JavaRegexp regexp, Slice input)
        {
            return switch (this) {
                case FIND -> regexp.find(input);
                case LOOKING_AT -> regexp.lookingAt(input);
                case MATCHES -> regexp.matches(input);
            };
        }

        public MatchResult result(JavaRegexp regexp, Slice input)
        {
            return switch (this) {
                case FIND -> regexp.findResult(input);
                case LOOKING_AT -> regexp.lookingAtResult(input);
                case MATCHES -> regexp.matchesResult(input);
            };
        }
    }

    private enum OptionProfile
    {
        DEFAULT(0),
        CASE_INSENSITIVE(Pattern.CASE_INSENSITIVE),
        UNICODE_CASE_INSENSITIVE(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
        UNICODE_CHARACTER_CLASSES(Pattern.UNICODE_CHARACTER_CLASS),
        MULTILINE(Pattern.MULTILINE),
        UNIX_MULTILINE(Pattern.UNIX_LINES | Pattern.MULTILINE),
        DOTALL(Pattern.DOTALL),
        COMMENTS(Pattern.COMMENTS),
        LITERAL(Pattern.LITERAL);

        private final int jdkFlags;

        OptionProfile(int jdkFlags)
        {
            this.jdkFlags = jdkFlags;
        }

        public int jdkFlags()
        {
            return jdkFlags;
        }

        public JavaRegexp.Options newJavaOptions()
        {
            JavaRegexp.Options options = JavaRegexp.Options.defaults();
            return switch (this) {
                case DEFAULT -> options;
                case CASE_INSENSITIVE -> options.setCaseInsensitive(true);
                case UNICODE_CASE_INSENSITIVE -> options.setCaseInsensitive(true).setUnicodeCase(true);
                case UNICODE_CHARACTER_CLASSES -> options.setUnicodeCharacterClasses(true);
                case MULTILINE -> options.setMultiline(true);
                case UNIX_MULTILINE -> options.setUnixLines(true).setMultiline(true);
                case DOTALL -> options.setDotMatchesNewline(true);
                case COMMENTS -> options.setComments(true);
                case LITERAL -> options.setLiteral(true);
            };
        }
    }

    private record Corpus(List<GeneratedPattern> patterns, List<DifferentialCase> cases)
    {
        private Corpus
        {
            patterns = List.copyOf(requireNonNull(patterns, "patterns is null"));
            cases = List.copyOf(requireNonNull(cases, "cases is null"));
        }
    }

    private record QuotedClassCase(String pattern, OptionProfile options, List<String> inputs) {}

    private record GeneratedPattern(
            int patternIndex,
            String pattern,
            OptionProfile options,
            List<String> requiredInputs,
            Map<String, Integer> namedGroups)
    {
        private GeneratedPattern
        {
            requireNonNull(pattern, "pattern is null");
            requireNonNull(options, "options is null");
            requiredInputs = List.copyOf(requireNonNull(requiredInputs, "requiredInputs is null"));
            namedGroups = Map.copyOf(requireNonNull(namedGroups, "namedGroups is null"));
        }

        public String description()
        {
            return "pattern " + patternIndex + " /" + pattern + "/ flags=" + options;
        }
    }

    private record DifferentialCase(
            int patternIndex,
            int inputIndex,
            GeneratedPattern pattern,
            String input)
    {
        private DifferentialCase
        {
            requireNonNull(pattern, "pattern is null");
            requireNonNull(input, "input is null");
            if (patternIndex != pattern.patternIndex()) {
                throw new IllegalArgumentException("pattern index does not match pattern");
            }
        }

        public String description(Operation operation)
        {
            return pattern.description() + ", input " + inputIndex + " \"" + input + "\", operation=" + operation;
        }
    }
}
