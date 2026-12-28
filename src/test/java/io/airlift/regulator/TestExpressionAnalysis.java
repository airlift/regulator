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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static io.airlift.regulator.CompiledPattern.Anchor.ANCHOR_BOTH;
import static io.airlift.regulator.CompiledPattern.Anchor.UNANCHORED;
import static io.airlift.regulator.ExpressionAnalysis.Gap.NONE;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ONE_BYTE;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ONE_NON_NEWLINE_CODE_POINT;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ONE_NON_STOP_CODE_POINT;
import static io.airlift.regulator.ExpressionAnalysis.Gap.REQUIRES_GENERAL_ENGINE;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ZERO_OR_MORE_BYTES;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ZERO_OR_MORE_CODE_POINTS;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ZERO_OR_MORE_NON_NEWLINE_CODE_POINTS;
import static io.airlift.regulator.ExpressionAnalysis.Gap.ZERO_OR_MORE_NON_STOP_CODE_POINTS;
import static io.airlift.regulator.Prefilter.PrefilterOp.AND;
import static io.airlift.regulator.Prefilter.PrefilterOp.ATOM;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestExpressionAnalysis
{
    /// Patterns accepted by the RE2, Trino, and Java frontends with the same source text.
    private static final List<String> SHARED_REGEXP_CORPUS = List.of(
            "(.*)-(\\d+)-of-(\\d+)",
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ$",
            "[ -~]*ABCDEFGHIJKLMNOPQRSTUVWXYZ$",
            "([ -~])*(A)(B)(C)(D)(E)(F)(G)(H)(I)(J)(K)(L)(M)(N)(O)(P)(Q)(R)(S)(T)(U)(V)(W)(X)(Y)(Z)$",
            "[0-9]+.(.*)",
            "(?i)ABCDEFGHIJKLMNOPQRSTUVWXYZ$",
            "([a-z]+)-([0-9]+)",
            "[a-z]{8}-[0-9]{4}",
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}",
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
            "(?:[0-9]{1,3}\\.){3}[0-9]{1,3}",
            "[0-9]{4}-[0-9]{2}-[0-9]{2}",
            "([A-Za-z_][A-Za-z0-9_]*)=([^ ]+)",
            "\"([^\"]*)\"",
            "ERROR|WARN|FATAL",
            "\\s+",
            "\\p{L}+",
            ".*coolfunctionname.*",
            "literal",
            "\\d{3}/\\d{3}/\\d{4}",
            "https?://[^\\s/$.?#][^\\s]*",
            "^(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2}:\\d{2}),(\\d{3}) \\[(\\w+)\\] (\\w+) (.*)$",
            "(?i)(select|insert|update|delete)\\s+",
            "\\b(foo|bar|baz|qux)\\b",
            "^[a-zA-Z_][a-zA-Z0-9_]*$",
            "(\\w+)@(\\w+)\\.com",
            "[\\p{Lu}\\p{Ll}]+\\d*",
            "(?s).*?<title>(.*?)</title>",
            "a{2,5}b{3}c?d*",
            "\\d{1,3}(,\\d{3})*(\\.\\d+)?",
            "(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun), \\d{2} (?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{4}",
            "[^\\x00-\\x7F]+",
            "x$",
            "[,;]",
            ";",
            "\\bX",
            "(?i)hello world",
            "^(?:GET|POST|PUT|DELETE) /[^ ]* HTTP/1\\.[01]$",
            "[0-9]{3}-[0-9]{2}-[0-9]{4}",
            "(a|b|c|d|e|f|g|h|i|j|k|l|m|n|o|p)+",
            "[[:alpha:]][[:alnum:]]*",
            "(?:\\d+\\.){3}\\d+:\\d{1,5}",
            "\\$[0-9]+(\\.[0-9]{2})?",
            "(?i)\\.(jpe?g|png|gif|webp)$");

    @Test
    public void testSharedCorpusCompilesInEachLanguage()
    {
        for (String pattern : SHARED_REGEXP_CORPUS) {
            Slice slice = utf8Slice(pattern);
            assertThat(Re2.compile(slice)).as("RE2 %s", pattern).isNotNull();
            assertThat(TrinoRegexp.compile(slice)).as("Trino %s", pattern).isNotNull();
            assertThat(JavaRegexp.compile(slice)).as("Java %s", pattern).isNotNull();
        }
    }

    @Test
    public void testLengthAndExpressionFacts()
    {
        assertLength("", 0, 0, true);
        assertLength("abc", 3, 3, false);
        assertLength("a", 1, 1, false);
        assertLength("é", 2, 2, false);
        assertLength("€", 3, 3, false);
        assertLength("💰", 4, 4, false);
        assertLength("a|💰", 1, 4, false);
        assertLength("a*", 0, -1, true);
        assertLength("a{2,4}", 2, 4, false);
        assertLength("[a💰]", 1, 4, false);

        ExpressionAnalysis impossible = analyze("[^\\S\\s]");
        assertThat(impossible.length().canMatch()).isFalse();

        ExpressionAnalysis captured = analyze("(ab)(cd)");
        assertThat(captured.hasCaptures()).isTrue();
        assertThat(captured.literalSequence().exactLiteral()).isEqualTo(utf8Slice("abcd"));

        assertThat(analyze("a*").hasNonGreedyRepetition()).isFalse();
        assertThat(analyze("a*?").hasNonGreedyRepetition()).isTrue();

        ExpressionAnalysis folded = analyze("(?i:abc)");
        assertThat(folded.hasFoldCaseLiteral()).isTrue();
        assertThat(folded.literalSequence()).isNull();

        ExpressionAnalysis expandedFold = analyze("(?i:k)");
        assertThat(expandedFold.hasFoldCaseLiteral()).isFalse();
        assertThat(expandedFold.literalSequence()).isNull();
        assertBounds(expandedFold.length(), 1, 3);

        ExpressionAnalysis latin1 = Re2.compile(wrappedBuffer(new byte[] {(byte) 0xE9}), Re2.Options.latin1()).expressionAnalysisForDiagnostics();
        assertThat(latin1.latin1()).isTrue();
        assertBounds(latin1.length(), 1, 1);
        assertThat(latin1.literalSequence().exactLiteral()).isEqualTo(wrappedBuffer(new byte[] {(byte) 0xE9}));

        ExpressionAnalysis latin1Wildcard = Re2.compile(utf8Slice("."), Re2.Options.latin1()).expressionAnalysisForDiagnostics();
        assertBounds(latin1Wildcard.length(), 1, 1);
        assertThat(latin1Wildcard.literalSequence().leadingGap()).isEqualTo(ONE_NON_NEWLINE_CODE_POINT);

        ExpressionAnalysis latin1Fold = Re2.compile(utf8Slice("a"), Re2.Options.latin1().setCaseSensitive(false)).expressionAnalysisForDiagnostics();
        assertBounds(latin1Fold.length(), 1, 1);
        assertThat(latin1Fold.hasFoldCaseLiteral()).isTrue();
        assertThat(latin1Fold.literalSequence()).isNull();
    }

    @Test
    public void testMaximumSpanLength()
    {
        // Only a pattern of bounded length anchored at both ends bounds its span: by its longest
        // match, plus the final line terminator that the language's $ also matches before.
        assertThat(analyze("^a{2,5}$").maximumSpanLength()).isEqualTo(5);
        assertThat(analyze("\\A(?:(aa)|(aaa))\\z").maximumSpanLength()).isEqualTo(3);
        assertThat(analyze("^a$|^💰$").maximumSpanLength()).isEqualTo(4);
        assertThat(analyze("^.$").maximumSpanLength()).isEqualTo(4);
        assertThat(maximumSpanLength(Re2.compile(utf8Slice("^.$"), Re2.Options.latin1()))).isEqualTo(1);
        for (String pattern : List.of("^a+$", "^a", "a$", "^a|b$", "^a$|b", "^a$|b$", "^a$|^b", "(?:^a$)*", "^a$b?", "(?m)^a$")) {
            assertThat(analyze(pattern).maximumSpanLength()).as(pattern).isEqualTo(Integer.MAX_VALUE);
        }
        assertThat(maximumSpanLength(RustRegexp.compile(utf8Slice("^a$")))).isEqualTo(1);
        assertThat(maximumSpanLength(TrinoRegexp.compile(utf8Slice("^a$")).re2())).isEqualTo(2);
        assertThat(maximumSpanLength(JavaRegexp.compile(utf8Slice("^a$")))).isEqualTo(4);
        assertThat(maximumSpanLength(JavaRegexp.compile(utf8Slice("^a\\Z")))).isEqualTo(4);
        assertThat(maximumSpanLength(JavaRegexp.compile(utf8Slice("(?d)^a$")))).isEqualTo(2);
        assertThat(maximumSpanLength(JavaRegexp.compile(utf8Slice("^a\\z")))).isEqualTo(1);
        // An alternation allows the largest final terminator of its branches.
        assertThat(maximumSpanLength(JavaRegexp.compile(utf8Slice("^a$|^b\\z")))).isEqualTo(4);
    }

    @Test
    public void testNormalizedEncodedLengthMatchesRawAnalysisOverCorpora()
    {
        // The compiler stores the encoded match length of the simplified expression, so
        // simplification must preserve every length bound that the raw analysis computes,
        // including the multi-character bounds of Trino full case folding.
        Set<String> upstreamPatterns = new LinkedHashSet<>(readPatterns("io/airlift/regulator/prog/upstream_compile_dump_patterns.txt"));
        Set<String> everydayPatterns = new LinkedHashSet<>();
        for (String workloadId : TestingEverydayTrinoRegexpBenchmarkInputs.workloadIds()) {
            everydayPatterns.add(TestingEverydayTrinoRegexpBenchmarkInputs.create(workloadId).pattern().toStringUtf8());
        }
        assertThat(upstreamPatterns).hasSizeGreaterThanOrEqualTo(22);
        assertThat(everydayPatterns).hasSizeGreaterThanOrEqualTo(12);

        Set<String> patterns = new LinkedHashSet<>();
        patterns.addAll(upstreamPatterns);
        patterns.addAll(everydayPatterns);
        patterns.addAll(SHARED_REGEXP_CORPUS);
        for (String pattern : patterns) {
            Slice slice = utf8Slice(pattern);
            for (ParseResult parsed : Arrays.asList(
                    parseOrNull(() -> RegexpParser.parse(slice, Regexp.LIKE_PERL)),
                    parseOrNull(() -> RegexpParser.parse(slice, Regexp.LIKE_PERL | Regexp.LATIN1)),
                    parseOrNull(() -> RegexpParser.parse(slice, Regexp.LIKE_PERL | Regexp.FOLD_CASE)),
                    parseOrNull(() -> JavaRegexpParser.parse(slice, Regexp.LIKE_PERL)),
                    parseOrNull(() -> JavaRegexpParser.parse(slice, Regexp.LIKE_PERL | Regexp.FOLD_CASE)),
                    parseOrNull(() -> TrinoRegexpParser.parse(slice, Regexp.LIKE_PERL)),
                    parseOrNull(() -> TrinoRegexpParser.parse(slice, Regexp.LIKE_PERL | Regexp.FOLD_CASE)))) {
                if (parsed == null) {
                    continue;
                }
                Regexp regexp = parsed.regexp();
                CaseFolding caseFolding = parsed.caseFolding();
                int raw = MatchLength.analyze(regexp, caseFolding).encoded();
                int normalized = ExpressionAnalysis.analyzeNormalized(Simplifier.simplify(regexp, caseFolding), caseFolding).length().encoded();
                assertThat(normalized).as("encoded length: %s", pattern).isEqualTo(raw);
            }
        }
    }

    @Test
    public void testMatchLength()
    {
        // The compiler stores the raw expression's encoded match length; the simplified
        // expression's analysis must encode the same one.
        assertMatchLength("", Regexp.LIKE_PERL, 0, 0);
        assertMatchLength("abc", Regexp.LIKE_PERL, 3, 3);
        assertMatchLength("a|é", Regexp.LIKE_PERL, 1, -1);
        assertMatchLength("a|💰", Regexp.LIKE_PERL, 1, -1);
        assertMatchLength("(?:é|💰){2}", Regexp.LIKE_PERL, 4, -1);
        assertMatchLength("a*", Regexp.LIKE_PERL, 0, -1);
        assertMatchLength("a?", Regexp.LIKE_PERL, 0, -1);
        assertMatchLength("a+", Regexp.LIKE_PERL, 1, -1);
        assertMatchLength("a{3}", Regexp.LIKE_PERL, 3, 3);
        assertMatchLength("a{2,3}", Regexp.LIKE_PERL, 2, -1);
        assertMatchLength("(?:){2,3}", Regexp.LIKE_PERL, 0, 0);
        assertMatchLength(".", Regexp.LIKE_PERL, 1, -1);
        assertMatchLength(".", Regexp.LIKE_PERL | Regexp.LATIN1, 1, 1);
        assertMatchLength("[a💰]", Regexp.LIKE_PERL, 1, -1);
        assertMatchLength("[éê]", Regexp.LIKE_PERL, 2, 2);
        assertMatchLength("(?i:K)", Regexp.LIKE_PERL, 1, -1);

        // An impossible branch adds nothing, and an impossible language repeated zero times
        // matches only the empty string.
        int parseFlags = Regexp.LIKE_PERL;
        Regexp noMatch = Regexp.noMatch(parseFlags);
        Regexp literal = Regexp.literal(parseFlags, 'a');
        assertMatchLength(noMatch, Integer.MAX_VALUE, -1);
        assertSameEncodedLength(noMatch);
        assertMatchLength(Regexp.alternate(parseFlags, List.of(noMatch, literal)), 1, 1);
        assertMatchLength(Regexp.star(parseFlags, noMatch), 0, 0);

        // A minimum past the int range saturates, so it can never match, which an alternative or
        // an optional repetition still escapes.
        Regexp moneyBag = Regexp.literal(parseFlags, 0x1F4B0);
        Regexp saturated = Regexp.repeat(parseFlags, moneyBag, Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertMatchLength(saturated, Integer.MAX_VALUE, -1);
        assertSameEncodedLength(saturated);
        assertThat(ExpressionAnalysis.analyzeNormalized(saturated, CaseFolding.RE2).length().fixed()).isEqualTo(-1);
        assertMatchLength(Regexp.concat(parseFlags, List.of(saturated, moneyBag)), Integer.MAX_VALUE, -1);
        assertMatchLength(Regexp.alternate(parseFlags, List.of(saturated, moneyBag)), 4, 4);
        assertMatchLength(Regexp.quest(parseFlags, saturated), 0, 0);
        assertMatchLength(Regexp.repeat(parseFlags, saturated, 2, 2), Integer.MAX_VALUE, -1);
    }

    @Test
    public void testLiteralSequence()
    {
        assertSequence("", false, false, List.of(), List.of(NONE));
        assertSequence("abc", false, false, List.of("abc"), List.of(NONE, NONE));
        assertSequence("(ab)(cd)", false, false, List.of("abcd"), List.of(NONE, NONE));
        assertSequence("^foo(?s:.*)bar$", true, true, List.of("foo", "bar"), List.of(NONE, ZERO_OR_MORE_CODE_POINTS, NONE));
        assertSequence("\\Afoo\\C*bar\\z", true, true, List.of("foo", "bar"), List.of(NONE, ZERO_OR_MORE_BYTES, NONE));
        assertSequence("foo.bar", false, false, List.of("foo", "bar"), List.of(NONE, ONE_NON_NEWLINE_CODE_POINT, NONE));
        assertSequence("foo\\Cbar", false, false, List.of("foo", "bar"), List.of(NONE, ONE_BYTE, NONE));
        assertSequence("foo.*bar", false, false, List.of("foo", "bar"), List.of(NONE, ZERO_OR_MORE_NON_NEWLINE_CODE_POINTS, NONE));
        assertThat(analyze("foo.*bar").literalSequence().dotStops()).isNull();

        // A class of every character but a line feed and other stops is a gap that names its
        // stops, as Java's default dot is, and the sequence's gaps share one set of stops.
        assertSequence("[^\\r\\n]*foo[^\\r\\n]bar", false, false, List.of("foo", "bar"), List.of(ZERO_OR_MORE_NON_STOP_CODE_POINTS, ONE_NON_STOP_CODE_POINT, NONE));
        assertThat(analyze("[^\\r\\n]*foo").literalSequence().dotStops())
                .isEqualTo(new ExpressionAnalysis.DotStops(List.of(new RuneRange('\n', '\n'), new RuneRange('\r', '\r')), false));
        assertSequence("[^\\r\\n]*foo[^\\t\\n]*", false, false, List.of("foo"), List.of(ZERO_OR_MORE_NON_STOP_CODE_POINTS, REQUIRES_GENERAL_ENGINE));
        ExpressionAnalysis.LiteralSequence javaDots = JavaRegexp.compile(utf8Slice(".*foo.*")).expressionAnalysisForDiagnostics().literalSequence();
        assertThat(List.of(javaDots.leadingGap(), javaDots.gapAfter(0))).containsExactly(ZERO_OR_MORE_NON_STOP_CODE_POINTS, ZERO_OR_MORE_NON_STOP_CODE_POINTS);
        assertThat(javaDots.dotStops())
                .isEqualTo(new ExpressionAnalysis.DotStops(List.of(new RuneRange('\n', '\n'), new RuneRange('\r', '\r'), new RuneRange(0x85, 0x85), new RuneRange(0x2028, 0x2029)), false));
        // A gap stops at eight characters at most, here three of them ASCII; a ninth keeps the
        // general engine.
        assertSequence("[^\\t\\n\\r\\x{85}\\x{A0}\\x{2028}\\x{2029}\\x{3000}]*foo", false, false, List.of("foo"), List.of(ZERO_OR_MORE_NON_STOP_CODE_POINTS, NONE));
        assertSequence("[^\\t\\n\\r\\x{85}\\x{A0}\\x{2028}\\x{2029}\\x{3000}\\x{FEFF}]*foo", false, false, List.of("foo"), List.of(REQUIRES_GENERAL_ENGINE, NONE));

        ExpressionAnalysis alternate = analyze("foo|bar");
        assertThat(alternate.literalSequence()).isNull();

        ExpressionAnalysis prefixOnly = analyze("foo[0-9]");
        assertThat(prefixOnly.literalSequence().requiredPrefix()).isEqualTo(utf8Slice("foo"));
        assertThat(prefixOnly.literalSequence().requiredSuffix()).isNull();
        assertThat(prefixOnly.literalSequence().gapAfter(0)).isEqualTo(REQUIRES_GENERAL_ENGINE);

        ExpressionAnalysis suffixOnly = analyze("[0-9]foo");
        assertThat(suffixOnly.literalSequence().requiredPrefix()).isNull();
        assertThat(suffixOnly.literalSequence().requiredSuffix()).isEqualTo(utf8Slice("foo"));
        assertThat(suffixOnly.literalSequence().leadingGap()).isEqualTo(REQUIRES_GENERAL_ENGINE);

        ExpressionAnalysis bothEdges = analyze("foo[0-9]bar");
        assertThat(bothEdges.literalSequence().requiredPrefix()).isEqualTo(utf8Slice("foo"));
        assertThat(bothEdges.literalSequence().requiredSuffix()).isEqualTo(utf8Slice("bar"));
        assertThat(bothEdges.literalSequence().gapAfter(0)).isEqualTo(REQUIRES_GENERAL_ENGINE);

        ExpressionAnalysis lineAssertions = analyze("(?m:^foo$)");
        assertThat(lineAssertions.hasUnsupportedPositionAssertions()).isTrue();
        assertThat(lineAssertions.literalSequence().leadingGap()).isEqualTo(REQUIRES_GENERAL_ENGINE);
        assertThat(lineAssertions.literalSequence().gapAfter(0)).isEqualTo(REQUIRES_GENERAL_ENGINE);
        assertThat(lineAssertions.literalSequence().requiredPrefix()).isNull();
        assertThat(lineAssertions.literalSequence().requiredSuffix()).isNull();

        assertThat(analyze("\\bfoo\\b").hasUnsupportedPositionAssertions()).isTrue();
        assertThat(analyze("\\Afoo\\z").hasUnsupportedPositionAssertions()).isFalse();
    }

    @Test
    public void testEquivalentSpellings()
    {
        assertEquivalentLiteralSequence("foo", "(?:foo)", "(f)(?:o)o", "((foo))");
        assertEquivalentLiteralSequence("foo(?s:.*)bar", "(?:foo)(?s:.*)(bar)");
        assertEquivalentLiteralSequence("foo(?s:.*)bar", "foo((?s:.))*bar");
        assertEquivalentLiteralSequence("foo.*bar", "(?:foo)(?:.*)(bar)");

        assertSequence("(?s:foo.bar)", false, false, List.of("foo", "bar"), List.of(NONE, ExpressionAnalysis.Gap.ONE_CODE_POINT, NONE));
        assertSequence("(?s:foo.*bar)", false, false, List.of("foo", "bar"), List.of(NONE, ZERO_OR_MORE_CODE_POINTS, NONE));
    }

    @Test
    public void testLiteralAccessors()
    {
        ExpressionAnalysis.LiteralSequence exact = analyze("^needle$").literalSequence();
        assertThat(exact.exactLiteral()).isEqualTo(utf8Slice("needle"));
        assertThat(exact.requiredPrefix()).isEqualTo(utf8Slice("needle"));
        assertThat(exact.requiredSuffix()).isEqualTo(utf8Slice("needle"));

        ExpressionAnalysis.LiteralSequence prefix = analyze("^needle(?s:.*)$").literalSequence();
        assertThat(prefix.exactLiteral()).isNull();
        assertThat(prefix.requiredPrefix()).isEqualTo(utf8Slice("needle"));
        assertThat(prefix.requiredSuffix()).isNull();

        ExpressionAnalysis.LiteralSequence suffix = analyze("^(?s:.*)needle$").literalSequence();
        assertThat(suffix.requiredPrefix()).isNull();
        assertThat(suffix.requiredSuffix()).isEqualTo(utf8Slice("needle"));

        ExpressionAnalysis.LiteralSequence contains = analyze("(?s:.*needle.*)").literalSequence();
        assertThat(contains.requiredPrefix()).isNull();
        assertThat(contains.requiredSuffix()).isNull();

        Slice mutableLiteral = exact.literal(0);
        mutableLiteral.setByte(0, 'x');
        assertThat(exact.literal(0)).isEqualTo(utf8Slice("needle"));
    }

    @Test
    public void testOptionInteractions()
    {
        ExpressionAnalysis dotAll = Re2.compile(
                        utf8Slice("foo.bar"),
                        Re2.Options.defaults().setDotMatchesNewline(true))
                .expressionAnalysisForDiagnostics();
        assertThat(dotAll.literalSequence().gapAfter(0)).isEqualTo(ExpressionAnalysis.Gap.ONE_CODE_POINT);

        ExpressionAnalysis neverNewline = Re2.compile(
                        utf8Slice("foo.bar"),
                        Re2.Options.defaults()
                                .setDotMatchesNewline(true)
                                .setNeverNewline(true))
                .expressionAnalysisForDiagnostics();
        assertThat(neverNewline.literalSequence().gapAfter(0)).isEqualTo(ONE_NON_NEWLINE_CODE_POINT);

        ExpressionAnalysis literal = Re2.compile(
                        utf8Slice("foo.*bar"),
                        Re2.Options.defaults().setLiteral(true))
                .expressionAnalysisForDiagnostics();
        assertThat(literal.literalSequence().exactLiteral()).isEqualTo(utf8Slice("foo.*bar"));
    }

    @Test
    public void testCanConsumeLineFeed()
    {
        assertThat(analyze("abc").canConsumeLineFeed()).isFalse();
        assertThat(analyze("[a-z]+").canConsumeLineFeed()).isFalse();
        assertThat(analyze(".+").canConsumeLineFeed()).isFalse();
        assertThat(analyze("\\n").canConsumeLineFeed()).isTrue();
        assertThat(analyze("a\\nb").canConsumeLineFeed()).isTrue();
        assertThat(analyze("(\\n)+").canConsumeLineFeed()).isTrue();
        assertThat(analyze("a|\\n").canConsumeLineFeed()).isTrue();
        assertThat(analyze("(?s:.)").canConsumeLineFeed()).isTrue();
        assertThat(analyze("\\C").canConsumeLineFeed()).isTrue();
    }

    @Test
    public void testCompiledPrefixSharesTheAnalysisLiteral()
    {
        // The compiled prefix is the literal analysis's copy, not a second one.
        Re2 prefixed = Re2.compile(utf8Slice("^abc[0-9]"));
        assertThat(prefixed.requiredPrefixForDiagnostics()).isSameAs(prefixed.expressionAnalysisForDiagnostics().literalSequence().retainedLiteral(0).byteArray());
    }

    @Test
    public void testForwardProgramCompilesSuffix()
    {
        Re2 prefixed = Re2.compile(utf8Slice("^abcdef(.*)$"));
        Re2 suffix = Re2.compile(utf8Slice("(.*)$"));

        assertThat(prefixed.programSize()).isEqualTo(suffix.programSize());
    }

    @Test
    public void testCaptureOffsetsIncludeStrippedPrefix()
    {
        Re2 regexp = Re2.compile(utf8Slice("^abcdef(.*)$"));
        Slice text = utf8Slice("abcdefxyz");
        int[] groups = new int[4];

        assertThat(regexp.matchInto(text, UNANCHORED, groups)).isTrue();
        assertThat(groups).containsExactly(0, 9, 6, 9);

        assertThat(regexp.matchInto(text, ANCHOR_BOTH, groups)).isTrue();
        assertThat(groups).containsExactly(0, 9, 6, 9);
    }

    @Test
    public void testRequiredPrefixRejectsMiddleWindow()
    {
        Re2 regexp = Re2.compile(utf8Slice("^abcdef(.*)$"));
        Slice text = utf8Slice("xabcdefxyz");

        assertThat(regexp.matchInto(text, 1, text.length(), UNANCHORED, new int[4])).isFalse();
    }

    @Test
    public void testMalformedUtf8()
    {
        Slice malformedPattern = wrappedBuffer(new byte[] {'a', (byte) 0xFF, 'b'});
        assertThatThrownBy(() -> Re2.compile(malformedPattern))
                .isInstanceOfSatisfying(RegexpParseException.class, exception -> {
                    assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_UTF8);
                    assertThat(exception.byteOffset()).isEqualTo(1);
                });

        Re2 wildcard = Re2.compile(utf8Slice("a.b"));
        assertThat(wildcard.find(wrappedBuffer(new byte[] {'a', (byte) 0xFF, 'b'}))).isFalse();
    }

    @Test
    public void testPrefilterLiteralEquivalence()
    {
        Slice pattern = utf8Slice("(?s:foo.*bar.*baz)");
        Re2 re2 = Re2.compile(pattern);
        ExpressionAnalysis.LiteralSequence sequence = re2.expressionAnalysisForDiagnostics().literalSequence();
        assertThat(sequence.literalCount()).isEqualTo(3);

        List<Slice> atoms = new ArrayList<>();
        collectAtoms(Prefilter.fromParsed(RegexpParser.parse(pattern, Regexp.LIKE_PERL), Compiler.Dialect.RE2, AtomCanonicalization.RE2_UTF8, Re2.Options.DEFAULT_MAX_MEMORY), atoms);
        assertThat(atoms).containsExactlyInAnyOrder(utf8Slice("foo"), utf8Slice("bar"), utf8Slice("baz"));
        for (int literalIndex = 0; literalIndex < sequence.literalCount(); literalIndex++) {
            assertThat(atoms).contains(sequence.literal(literalIndex));
        }
    }

    private static void assertMatchLength(String pattern, int parseFlags, int minimum, int fixed)
    {
        Regexp regexp = RegexpParser.parse(utf8Slice(pattern), parseFlags).regexp();
        assertMatchLength(regexp, minimum, fixed);
        assertThat(ExpressionAnalysis.analyzeNormalized(Simplifier.simplify(regexp, CaseFolding.RE2), CaseFolding.RE2).length().encoded())
                .as("encoded length: %s", pattern)
                .isEqualTo(MatchLength.analyze(regexp, CaseFolding.RE2).encoded());
    }

    private static void assertMatchLength(Regexp regexp, int minimum, int fixed)
    {
        assertThat(MatchLength.analyze(regexp, CaseFolding.RE2)).as("match length: %s", regexp).isEqualTo(new MatchLength.Analysis(minimum, fixed));
    }

    private static void assertSameEncodedLength(Regexp regexp)
    {
        assertThat(ExpressionAnalysis.analyzeNormalized(regexp, CaseFolding.RE2).length().encoded())
                .as("encoded length: %s", regexp)
                .isEqualTo(MatchLength.analyze(regexp, CaseFolding.RE2).encoded());
    }

    private static void assertLength(String pattern, int minimum, int maximum, boolean canMatchEmpty)
    {
        ExpressionAnalysis analysis = analyze(pattern);
        assertBounds(analysis.length(), minimum, maximum);
        assertThat(analysis.canMatchEmpty()).isEqualTo(canMatchEmpty);
    }

    private static void assertBounds(ExpressionAnalysis.Length length, int minimum, int maximum)
    {
        assertThat(length.minimum()).isEqualTo(minimum);
        assertThat(length.maximum()).isEqualTo(maximum);
        assertThat(length.canMatch()).isTrue();
    }

    private static void assertSequence(
            String pattern,
            boolean anchoredAtStart,
            boolean anchoredAtEnd,
            List<String> literals,
            List<ExpressionAnalysis.Gap> gaps)
    {
        ExpressionAnalysis.LiteralSequence sequence = analyze(pattern).literalSequence();
        assertThat(sequence).as(pattern).isNotNull();
        assertThat(sequence.anchoredAtStart()).isEqualTo(anchoredAtStart);
        assertThat(sequence.anchoredAtEnd()).isEqualTo(anchoredAtEnd);
        assertThat(sequence.literalCount()).isEqualTo(literals.size());
        assertThat(sequence.leadingGap()).isEqualTo(gaps.getFirst());
        for (int literalIndex = 0; literalIndex < literals.size(); literalIndex++) {
            assertThat(sequence.literal(literalIndex)).isEqualTo(utf8Slice(literals.get(literalIndex)));
            assertThat(sequence.gapAfter(literalIndex)).isEqualTo(gaps.get(literalIndex + 1));
        }
    }

    private static void assertEquivalentLiteralSequence(String expectedPattern, String... equivalentPatterns)
    {
        ExpressionAnalysis.LiteralSequence expected = analyze(expectedPattern).literalSequence();
        assertThat(expected).isNotNull();
        for (String equivalentPattern : equivalentPatterns) {
            ExpressionAnalysis.LiteralSequence actual = analyze(equivalentPattern).literalSequence();
            assertThat(actual).as(equivalentPattern).isNotNull();
            assertThat(actual.anchoredAtStart()).isEqualTo(expected.anchoredAtStart());
            assertThat(actual.anchoredAtEnd()).isEqualTo(expected.anchoredAtEnd());
            assertThat(actual.literalCount()).isEqualTo(expected.literalCount());
            assertThat(actual.leadingGap()).isEqualTo(expected.leadingGap());
            for (int literalIndex = 0; literalIndex < expected.literalCount(); literalIndex++) {
                assertThat(actual.literal(literalIndex)).isEqualTo(expected.literal(literalIndex));
                assertThat(actual.gapAfter(literalIndex)).isEqualTo(expected.gapAfter(literalIndex));
            }
        }
    }

    private static ExpressionAnalysis analyze(String pattern)
    {
        return Re2.compile(utf8Slice(pattern)).expressionAnalysisForDiagnostics();
    }

    private static int maximumSpanLength(CompiledPattern pattern)
    {
        return pattern.expressionAnalysisForDiagnostics().maximumSpanLength();
    }

    private static void collectAtoms(Prefilter prefilter, List<Slice> atoms)
    {
        assertThat(prefilter).isNotNull();
        if (prefilter.op() == ATOM) {
            atoms.add(prefilter.atom());
            return;
        }
        assertThat(prefilter.op()).isEqualTo(AND);
        for (Prefilter child : prefilter.children()) {
            collectAtoms(child, atoms);
        }
    }

    private static ParseResult parseOrNull(Supplier<ParseResult> parser)
    {
        try {
            return parser.get();
        }
        catch (RegexpParseException e) {
            // Patterns that a frontend rejects have no analysis to compare.
            return null;
        }
    }

    // Reads the upstream pattern list the way TestUpstreamCompile does: comments are skipped
    // and the empty pattern is kept.
    private static List<String> readPatterns(String resourcePath)
    {
        InputStream stream = TestExpressionAnalysis.class.getClassLoader().getResourceAsStream(resourcePath);
        assertThat(stream).as(resourcePath).isNotNull();

        List<String> patterns = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty() && line.charAt(0) == '#') {
                    continue;
                }
                patterns.add(line);
            }
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return patterns;
    }
}
