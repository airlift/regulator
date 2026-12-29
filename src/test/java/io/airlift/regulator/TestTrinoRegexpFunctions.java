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

import io.airlift.regulator.TestingTrinoBatches.Column;
import io.airlift.regulator.TestingTrinoBatches.Selection;
import io.airlift.slice.DynamicSliceOutput;
import io.airlift.slice.Slice;
import io.airlift.slice.SliceUtf8;
import io.airlift.slice.Slices;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.ORDERED_LITERALS;
import static io.airlift.regulator.TestingPatternShapes.shape;
import static io.airlift.regulator.TestingTrinoBatches.assertBitsUnchanged;
import static io.airlift.regulator.TestingTrinoBatches.assertFilterBatch;
import static io.airlift.regulator.TestingTrinoBatches.assertMatchesBatch;
import static io.airlift.regulator.TestingTrinoBatches.column;
import static io.airlift.regulator.TestingTrinoBatches.isSet;
import static io.airlift.regulator.TestingTrinoBatches.randomBits;
import static io.airlift.regulator.TestingTrinoBatches.selections;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

public class TestTrinoRegexpFunctions
{
    private static final String FUNCTION_CASES = "/io/airlift/regulator/trino-function-cases.tsv";
    // More than 64 literals take the literal set, whose filler words never occur in the sources.
    private static final String LITERAL_SET = "ERROR|WARN|FATAL|" + IntStream.range(0, 62).mapToObj(index -> "filler" + index).collect(Collectors.joining("|"));

    @Test
    public void testMemoryBudget()
    {
        assertThat(TrinoRegexp.Options.defaults().maxMemory()).isEqualTo(24L << 20);
        assertThatThrownBy(() -> TrinoRegexp.Options.defaults().setMaxMemory(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than zero");
        assertThatThrownBy(() -> TrinoRegexp.compile(
                utf8("abc"),
                TrinoRegexp.Options.defaults().setMaxMemory(1)))
                .isInstanceOf(RegexpCompileMemoryLimitException.class);
    }

    @Test
    public void testByteFrequencies()
    {
        assertThat(TrinoRegexp.Options.defaults().byteFrequencies()).isSameAs(ByteFrequencies.uniform());
        assertThatThrownBy(() -> TrinoRegexp.Options.defaults().setByteFrequencies(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("byteFrequencies is null");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("functionCases")
    public void testFunctionCorpus(FunctionCase functionCase)
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(decode(functionCase.pattern())));
        Slice source = utf8(decode(functionCase.source()));
        switch (functionCase.operation()) {
            case CONTAINS -> assertThat(regexp.contains(source)).isEqualTo(Boolean.parseBoolean(functionCase.expected()));
            case COUNT -> assertThat(regexp.count(source)).isEqualTo(Long.parseLong(functionCase.expected()));
            case POSITION -> {
                String[] arguments = functionCase.argument().split(",", -1);
                assertThat(regexp.position(source, Long.parseLong(arguments[0]), Long.parseLong(arguments[1])))
                        .isEqualTo(Long.parseLong(functionCase.expected()));
            }
            case EXTRACT -> assertThat(string(regexp.extract(source, Integer.parseInt(functionCase.argument()))))
                    .isEqualTo(decodeNullable(functionCase.expected()));
            case EXTRACT_ALL -> assertThat(strings(regexp.extractAll(source, Integer.parseInt(functionCase.argument()))))
                    .containsExactlyElementsOf(expectedList(functionCase.expected()));
            case SPLIT -> assertThat(strings(regexp.split(source)))
                    .containsExactlyElementsOf(expectedList(functionCase.expected()));
            case REPLACE -> assertThat(regexp.replace(source, utf8(decode(functionCase.argument()))).toStringUtf8())
                    .isEqualTo(decode(functionCase.expected()));
        }
    }

    @Test
    public void testLambdaReplacement()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(a)|(b)"));

        assertThat(regexp.replace(utf8("ab"), groups -> {
            if (groups.get(0) != null) {
                return utf8("A");
            }
            return utf8("B");
        }).toStringUtf8()).isEqualTo("AB");

        assertThat(regexp.replace(utf8("a"), _ -> null)).isNull();
    }

    @Test
    public void testMultilineBeginLineOperations()
    {
        Slice source = utf8("!a\n?").slice(1, 2);
        TrinoRegexp beginLine = TrinoRegexp.compile(utf8("(?m)^"));

        assertThat(beginLine.contains(source)).isTrue();
        assertThat(beginLine.count(source)).isEqualTo(1);
        assertThat(beginLine.position(source, 1, 2)).isEqualTo(-1);
        assertThat(beginLine.extract(source)).isEqualTo(utf8(""));
        assertThat(beginLine.extractAll(source)).containsExactly(utf8(""));
        assertThat(strings(beginLine.split(source))).containsExactly("", "a\n");
        assertThat(beginLine.replace(source, utf8("_"))).isEqualTo(utf8("_a\n"));
        assertThat(beginLine.replace(source, _ -> utf8("_"))).isEqualTo(utf8("_a\n"));

        assertThat(TrinoRegexp.compile(utf8("(?m)^$")).contains(source)).isFalse();
        assertThat(TrinoRegexp.compile(utf8("(?m)a\n^")).contains(source)).isFalse();
    }

    @Test
    public void testMultilineBeginLineReverseOperations()
    {
        Slice source = utf8("!abc?").slice(1, 3);
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(?m)^[a-z]+"));

        assertThat(regexp.contains(source)).isTrue();
        assertThat(regexp.count(source)).isEqualTo(1);
        assertThat(regexp.position(source)).isEqualTo(1);
        assertThat(regexp.extract(source)).isEqualTo(utf8("abc"));
        assertThat(regexp.extractAll(source)).containsExactly(utf8("abc"));
        assertThat(strings(regexp.split(source))).containsExactly("", "");
        assertThat(regexp.replace(source, utf8("_"))).isEqualTo(utf8("_"));
        assertThat(regexp.replace(source, _ -> utf8("_"))).isEqualTo(utf8("_"));

        assertThat(TrinoRegexp.compile(utf8("(?m)^\\z")).contains(source)).isFalse();
    }

    // Each direct route answers every operation on a source inside its backing array without
    // initializing a DFA or the reverse program: an exact literal, a dot-star literal, a
    // fixed-width byte pattern, literal alternations, and a class repeat.
    @Test
    public void testDirectRoutesAnswerWithoutDfa()
    {
        assertThat(TrinoRegexp.compile(utf8(LITERAL_SET)).usesLiteralSetMatcherForDiagnostics()).isTrue();
        // A case-insensitive alternation keeps its engine, but this short ASCII source runs on its
        // folded literals. Without the Vector API it has no folded literals.
        String foldedNames = "(?i)error|warn|fatal";
        assertThat(TrinoRegexp.compile(utf8(foldedNames)).fullCaseFoldAlternationForDiagnostics() != null).isEqualTo(VectorSupport.isAvailable());

        String logLine = "info WARN then ERROR and FATAL";
        List<String> logParts = List.of("info ", " then ", " and ", "");
        // pattern, source, count, position of the second match, first, all, split, replace with "_"
        List<DirectRoute> routes = new ArrayList<>(List.of(
                new DirectRoute("abc", "zabcabc", 2, 5, "abc", List.of("abc", "abc"), List.of("z", "", ""), "z__"),
                new DirectRoute(".*coolfunctionname.*", "before\nxxcoolfunctionnameyy\nafter\ncoolfunctionname!", 2, 35, "xxcoolfunctionnameyy", List.of("xxcoolfunctionnameyy", "coolfunctionname!"), List.of("before\n", "\nafter\n", ""), "before\n_\nafter\n_"),
                new DirectRoute("[0-9]{4}-[0-9]{2}-[0-9]{2}", "bad 2026/08/10 then 2025-12-09 and 2024-01-31", 2, 36, "2025-12-09", List.of("2025-12-09", "2024-01-31"), List.of("bad 2026/08/10 then ", " and ", ""), "bad 2026/08/10 then _ and _"),
                new DirectRoute("ERROR|WARN|FATAL", logLine, 3, 16, "WARN", List.of("WARN", "ERROR", "FATAL"), logParts, "info _ then _ and _"),
                new DirectRoute(LITERAL_SET, logLine, 3, 16, "WARN", List.of("WARN", "ERROR", "FATAL"), logParts, "info _ then _ and _"),
                new DirectRoute("\\p{L}{2,4}", "abéж 12 cdefgh", 3, 9, "abéж", List.of("abéж", "cdef", "gh"), List.of("", " 12 ", "", ""), "_ 12 __")));
        if (VectorSupport.isAvailable()) {
            routes.add(new DirectRoute(foldedNames, logLine, 3, 16, "WARN", List.of("WARN", "ERROR", "FATAL"), logParts, "info _ then _ and _"));
        }
        for (DirectRoute route : routes) {
            Slice backing = utf8("!" + route.source() + "?");
            Slice source = Slices.wrappedBuffer(backing.byteArray(), backing.byteArrayOffset() + 1, backing.length() - 2);
            assertDirectRoute(route.pattern(), "contains", route.source(), (regexp, description) -> assertThat(regexp.contains(source)).as(description).isTrue());
            assertDirectRoute(route.pattern(), "count", route.source(), (regexp, description) -> assertThat(regexp.count(source)).as(description).isEqualTo(route.count()));
            assertDirectRoute(route.pattern(), "position", route.source(), (regexp, description) -> assertThat(regexp.position(source, 1, 2)).as(description).isEqualTo(route.secondPosition()));
            assertDirectRoute(route.pattern(), "extract", route.source(), (regexp, description) -> assertThat(regexp.extract(source)).as(description).isEqualTo(utf8(route.first())));
            assertDirectRoute(route.pattern(), "extractAll", route.source(), (regexp, description) -> assertThat(strings(regexp.extractAll(source))).as(description).isEqualTo(route.all()));
            assertDirectRoute(route.pattern(), "split", route.source(), (regexp, description) -> assertThat(strings(regexp.split(source))).as(description).isEqualTo(route.split()));
            assertDirectRoute(route.pattern(), "replace", route.source(), (regexp, description) -> assertThat(regexp.replace(source, utf8("_"))).as(description).isEqualTo(utf8(route.replaced())));
            assertDirectRoute(route.pattern(), "replace with function", route.source(), (regexp, description) -> assertThat(regexp.replace(source, _ -> utf8("_"))).as(description).isEqualTo(utf8(route.replaced())));
        }

        // Rows of at least 64 bytes take the exact literal's prefix scan, which searches the
        // backing array, so check its offset translation too.
        Slice longBacking = utf8("!" + "z".repeat(60) + "abc" + "z".repeat(10) + "abc" + "z".repeat(64) + "?");
        Slice longSource = Slices.wrappedBuffer(longBacking.byteArray(), longBacking.byteArrayOffset() + 1, longBacking.length() - 2);
        assertDirectRoute("abc", "count", longSource.toStringUtf8(), (regexp, description) -> assertThat(regexp.count(longSource)).as(description).isEqualTo(2));
        assertDirectRoute("abc", "position", longSource.toStringUtf8(), (regexp, description) -> assertThat(regexp.position(longSource, 1, 2)).as(description).isEqualTo(74));
        String phoneNumbers = "bad 415-555-0100 then 212/555/0101 or 650/555/0142";
        assertDirectRoute("\\d{3}/\\d{3}/\\d{4}", "extractAll", phoneNumbers, (regexp, description) -> assertThat(strings(regexp.extractAll(utf8(phoneNumbers)))).as(description)
                .containsExactly("212/555/0101", "650/555/0142"));
        assertDirectRoute("\\p{L}+", "extractAll", "éж  cdef", (regexp, description) -> assertThat(strings(regexp.extractAll(utf8("éж  cdef")))).as(description).containsExactly("éж", "cdef"));
        assertDirectRoute("\\s+", "extractAll", "a \t b", (regexp, description) -> assertThat(strings(regexp.extractAll(utf8("a \t b")))).as(description).containsExactly(" \t "));
    }

    @Test
    public void testExactLiteralSpanEdgeCases()
    {
        TrinoRegexp empty = TrinoRegexp.compile(utf8(""));
        Slice multibyte = utf8("a💰");
        assertThat(empty.count(multibyte)).isEqualTo(3);
        assertThat(empty.position(multibyte, 2, 2)).isEqualTo(3);
        assertThat(strings(empty.extractAll(multibyte))).containsExactly("", "", "");
        assertThat(strings(empty.split(multibyte))).containsExactly("", "a", "💰", "");
        assertThat(empty.replace(multibyte, utf8("_"))).isEqualTo(utf8("_a_💰_"));
        assertNoCachedDfa(empty);

        byte[] malformedBacking = {'!', 'a', (byte) 0xFF, 'b', '?'};
        Slice malformed = Slices.wrappedBuffer(malformedBacking, 1, 3);
        TrinoRegexp malformedEmpty = TrinoRegexp.compile(utf8(""));
        assertThat(malformedEmpty.count(malformed)).isEqualTo(4);
        assertThat(malformedEmpty.position(malformed, 1, 4)).isEqualTo(4);
        assertNoCachedDfa(malformedEmpty);

        TrinoRegexp unicode = TrinoRegexp.compile(utf8("💰"));
        Slice unicodeBacking = utf8("!a💰💰?");
        Slice unicodeSource = Slices.wrappedBuffer(
                unicodeBacking.byteArray(),
                unicodeBacking.byteArrayOffset() + 1,
                unicodeBacking.length() - 2);
        assertThat(unicode.position(unicodeSource, 1, 2)).isEqualTo(3);
        assertThat(strings(unicode.extractAll(unicodeSource))).containsExactly("💰", "💰");
        assertNoCachedDfa(unicode);

        TrinoRegexp captured = TrinoRegexp.compile(utf8("(abc)"));
        assertThat(captured.extract(utf8("zabc"), 0)).isEqualTo(utf8("abc"));
        assertNoCachedDfa(captured);
        assertThat(captured.extract(utf8("zabc"), 1)).isEqualTo(utf8("abc"));
        assertThat(captured.replace(utf8("zabc"), utf8("$1$0"))).isEqualTo(utf8("zabcabc"));
        assertThat(captured.replace(utf8("zabc"), groups -> groups.getFirst())).isEqualTo(utf8("zabc"));

        TrinoRegexp absent = TrinoRegexp.compile(utf8("abc"));
        Slice source = utf8("zzz");
        assertThat(absent.count(source)).isZero();
        assertThat(absent.position(source)).isEqualTo(-1);
        assertThat(absent.extract(source)).isNull();
        assertThat(absent.extractAll(source)).isEmpty();
        // A capture extraction that rejects the row before building a matcher returns the list
        // the matcher loop would, which answers contains(null).
        assertThat(TrinoRegexp.compile(utf8("(\\s*)(# noqa)")).extractAll(source, 1).contains(null)).isFalse();
        assertThat(strings(absent.split(source))).containsExactly("zzz");
        assertThat(absent.replace(source, utf8("_"))).isSameAs(source);
        assertThat(absent.replace(source, _ -> utf8("_"))).isSameAs(source);
        assertNoCachedDfa(absent);

        // Each search resumes after the previous match, so an occurrence overlapping it is
        // skipped, but one at a later start position is found.
        TrinoRegexp overlapping = TrinoRegexp.compile(utf8("aba"));
        assertThat(shape(overlapping.re2())).isEqualTo(CompiledPattern.Shape.EXACT_LITERAL);
        Slice overlappingSource = utf8("ababa_aba");
        assertThat(overlapping.count(overlappingSource)).isEqualTo(2);
        assertThat(overlapping.position(overlappingSource, 1, 2)).isEqualTo(7);
        assertThat(overlapping.position(overlappingSource, 2, 1)).isEqualTo(3);
        assertThat(strings(overlapping.split(overlappingSource))).containsExactly("", "ba_", "");
        assertThat(overlapping.replace(overlappingSource, utf8("_"))).isEqualTo(utf8("_ba__"));
        assertNoCachedDfa(overlapping);
    }

    @Test
    public void testOrderedLiteralContainsUsesSharedMatcher()
    {
        Slice pattern = utf8("(first)(?s:.*)(second)(?s:.*)(third)");
        Slice backing = utf8("!xxfirst\nsecond💰thirdyy?");
        Slice source = Slices.wrappedBuffer(
                backing.byteArray(),
                backing.byteArrayOffset() + 1,
                backing.length() - 2);
        TrinoRegexp regexp = TrinoRegexp.compile(pattern);

        assertThat(regexp.usesOrderedLiteralMatcherForDiagnostics()).isTrue();
        assertThat(regexp.orderedLiteralMatcherRetainedSizeForDiagnostics()).isPositive();
        assertThat(regexp.contains(source)).isTrue();
        assertThat(regexp.contains(utf8("first third second"))).isFalse();
        assertNoCachedDfa(regexp);

        assertThat(regexp.extract(source, 1)).isEqualTo(utf8("first"));
        assertThat(regexp.extract(source, 2)).isEqualTo(utf8("second"));
        assertThat(regexp.extract(source, 3)).isEqualTo(utf8("third"));
    }

    @Test
    public void testOrderedLiteralContainsEligibility()
    {
        for (String pattern : List.of(
                "first(?s:.*)second",
                "(?s:.*)first(?s:.*)second",
                "first(?s:.*)second(?s:.*)")) {
            assertThat(TrinoRegexp.compile(utf8(pattern)).usesOrderedLiteralMatcherForDiagnostics())
                    .as(pattern)
                    .isTrue();
        }

        for (String pattern : List.of(
                "first.*second",
                "^first(?s:.*)second",
                "first(?s:.*)second$",
                "(?i:first)(?s:.*)second",
                "first.{2}second",
                "first\\b(?s:.*)second",
                "first")) {
            assertThat(TrinoRegexp.compile(utf8(pattern)).usesOrderedLiteralMatcherForDiagnostics())
                    .as(pattern)
                    .isFalse();
        }

        assertThat(TrinoRegexp.compile(utf8("first(?s:.*)second")).contains(utf8("first\nsecond"))).isTrue();
        assertThat(TrinoRegexp.compile(utf8("first.*second")).contains(utf8("first\nsecond"))).isFalse();
    }

    @Test
    public void testLiteralGapContainsKeepsDfaRoute()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(alpha)(?s:.)(omega)"));

        assertThat(regexp.usesLiteralGapMatcherForDiagnostics()).isFalse();
        assertThat(regexp.contains(utf8("xxalpha💰omegayy"))).isTrue();
        assertThat(shape(regexp.re2())).isEqualTo(CompiledPattern.Shape.ENGINE);
        assertThat(regexp.re2().forwardProgramForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH))
                .as("literal-gap contains route initialized the existing general boolean-search DFA")
                .isNotNull();
        assertThat(regexp.contains(utf8("xxalphaomegayy"))).isFalse();
        assertThat(regexp.contains(utf8("xxalpha💰-omegayy"))).isFalse();
        assertThat(regexp.extract(utf8("xxalpha💰omegayy"), 2)).isEqualTo(utf8("omega"));

        assertThat(TrinoRegexp.compile(utf8("alpha.omega")).usesLiteralGapMatcherForDiagnostics()).isFalse();
        assertThat(TrinoRegexp.compile(utf8("^alpha(?s:.)omega")).usesLiteralGapMatcherForDiagnostics()).isFalse();
        assertThat(TrinoRegexp.compile(utf8("alpha(?s:.)omega$")).usesLiteralGapMatcherForDiagnostics()).isFalse();
        assertThat(TrinoRegexp.compile(utf8("(?i:alpha)(?s:.)omega")).usesLiteralGapMatcherForDiagnostics()).isFalse();
    }

    @Test
    public void testOrderedLiteralMatcherMemoryIsReservedFromForwardDfa()
    {
        Slice pattern = utf8("first(?s:.*)second(?s:.*)third");
        ParseResult parsed = TrinoRegexpParser.parse(pattern, Regexp.LIKE_PERL);
        TrinoCompiledPattern baseline = TrinoCompiledPattern.create(CompiledPattern.analyzeParsedForTrino(pattern, parsed, Regexp.LIKE_PERL, Re2.Options.DEFAULT_MAX_MEMORY, ByteFrequencies.uniform(), CompiledPattern.ScanPlanMode.DEFAULT));
        TrinoRegexp regexp = TrinoRegexp.compile(pattern);

        long retainedSize = regexp.orderedLiteralMatcherRetainedSizeForDiagnostics();
        assertThat(regexp.usesOrderedLiteralMatcherForDiagnostics()).isTrue();
        assertThat(baseline.forwardProgramForDiagnostics().dfaMemory() - regexp.re2().forwardProgramForDiagnostics().dfaMemory())
                .isEqualTo(retainedSize);

        // The smallest budget that compiles fits the program before flattening at 72 bytes per
        // instruction, and the flattened program is charged 49. When flattening does not grow the
        // program, its DFA keeps at least 23 bytes per unflattened instruction, more when flattening
        // removes instructions, so this short pattern keeps the matcher at that budget.
        TrinoRegexp smallest = compileAtSmallestBudget(pattern);
        assertThat(smallest.usesOrderedLiteralMatcherForDiagnostics()).isTrue();
        assertThat(smallest.contains(utf8("xxfirst-second-thirdyy"))).isTrue();

        // The required bytes give way to the matcher: at its smallest budget, a 256-byte leading
        // literal leaves too little allowance after their charge for the matcher, which takes
        // their memory instead.
        TrinoRegexp shorter = compileAtSmallestBudget(utf8("a".repeat(256) + "(?s:.*)b"));
        assertThat(shorter.usesOrderedLiteralMatcherForDiagnostics()).isTrue();
        assertThat(shorter.re2().requiredBytesForDiagnostics()).isNull();
        assertThat(shorter.contains(utf8("x" + "a".repeat(256) + "yyb"))).isTrue();

        // A long leading literal whose first byte recurs keeps a prefix shift table, charged after
        // flattening, and at its smallest budget still keeps the matcher. It keeps no required
        // bytes, since its prefix scan leaves no literal to check beside it: the `a` run is its
        // start bytes, and `b` is one byte.
        String literal = "a".repeat(320);
        TrinoRegexp longPrefix = compileAtSmallestBudget(utf8(literal + "(?s:.*)b"));
        assertThat(longPrefix.usesOrderedLiteralMatcherForDiagnostics()).isTrue();
        assertThat(longPrefix.re2().requiredBytesForDiagnostics()).isNull();
        Slice source = utf8("x" + literal + "yyb\nb");
        assertThat(longPrefix.contains(source)).isTrue();
        assertThat(longPrefix.contains(utf8("x" + literal.substring(1) + " ab"))).isFalse();
        assertThat(longPrefix.count(source)).isEqualTo(1);
        assertThat(longPrefix.extract(source)).isEqualTo(utf8(literal + "yyb\nb"));

        // No Trino pattern takes the ordered-literal find plan of the other languages, whose gaps
        // must read any bytes, so the subtype's reservation is its only ordered-literal
        // reservation. Each pattern takes the subtype from the smallest budget that compiles, and
        // neither it nor the patterns above has the plan.
        List<TrinoRegexp> compiledPatterns = new ArrayList<>(List.of(smallest, longPrefix));
        for (String expression : List.of("a(?s:.*)b(?s:.*)c", "(?s)a.*b.*c")) {
            TrinoRegexp orderedLiterals = compileAtSmallestBudget(utf8(expression));
            assertThat(orderedLiterals.usesOrderedLiteralMatcherForDiagnostics()).as(expression).isTrue();
            assertThat(orderedLiterals.contains(utf8("xxfirst-a-second-b-third-cyy"))).as(expression).isTrue();
            compiledPatterns.add(orderedLiterals);
        }
        for (TrinoRegexp compiled : compiledPatterns) {
            String label = compiled.re2().pattern().toStringUtf8();
            assertThat(compiled.re2().findPlanForDiagnostics()).as(label).isNotEqualTo(ORDERED_LITERALS);
            assertThat(compiled.re2().orderedLiteralMatcherForDiagnostics()).as(label).isNull();
        }
    }

    @Test
    public void testFullCaseFoldAlternationMemoryIsReservedFromForwardDfa()
    {
        // The folded literals and escapes reserve their estimated retained size from the engine's
        // forward DFA allowance.
        Slice pattern = utf8("(?i)Sherlock|Holmes|Watson|Irene|Adler|John|Baker");
        ParseResult parsed = TrinoRegexpParser.parse(pattern, Regexp.LIKE_PERL);
        LiteralAlternationSpanMatcher.FullCaseFoldAlternation alternation = LiteralAlternationSpanMatcher.analyzeFullCaseFold(parsed.regexp(), parsed.capturingGroupCount(), parsed.caseFolding());
        TrinoRegexp regexp = TrinoRegexp.compile(pattern);
        assertThat(alternation != null).isEqualTo(VectorSupport.isAvailable());
        assertThat(regexp.fullCaseFoldAlternationForDiagnostics() != null).isEqualTo(VectorSupport.isAvailable());
        if (alternation != null) {
            TrinoCompiledPattern baseline = TrinoCompiledPattern.create(CompiledPattern.analyzeParsedForTrino(pattern, parsed, Regexp.LIKE_PERL, Re2.Options.DEFAULT_MAX_MEMORY, ByteFrequencies.uniform(), CompiledPattern.ScanPlanMode.DEFAULT));
            assertThat(baseline.forwardProgramForDiagnostics().dfaMemory() - regexp.re2().forwardProgramForDiagnostics().dfaMemory())
                    .isEqualTo(alternation.estimatedRetainedSize());
        }

        // The smallest budget that compiles leaves the engine too little DFA memory for the
        // folded literals, so the pattern keeps the engine and its answers, on text with and
        // without escapes.
        TrinoRegexp smallest = compileAtSmallestBudget(pattern);
        assertThat(smallest.fullCaseFoldAlternationForDiagnostics()).isNull();
        for (Slice source : List.of(utf8("Sherlock HOLMES, watson and IrEnE adler"), utf8("ſherlock Holmeſ, BaKer and John"))) {
            assertThat(smallest.count(source)).isEqualTo(regexp.count(source));
            assertThat(smallest.extractAll(source, 0)).isEqualTo(regexp.extractAll(source, 0));
        }
    }

    @Test
    public void testOrderedLiteralMatcherKeepsRequiredBytesOnlyWhereForwardDfasStillInitialize()
    {
        // The matcher is charged first, with the required bytes' memory handed back, and the
        // required bytes stay only where they fit what is left and every forward DFA that
        // initializes with it still does after their charge. The baseline, compiled without the
        // matcher, holds the required bytes the pattern had before the matcher's charge. The
        // budgets run from the smallest that compiles until both forward DFAs initialize beside
        // the required bytes, crossing each DFA's boundary in steps finer than the band, about
        // 150 bytes of budget wide, where the required bytes would cost that DFA.
        Slice pattern = utf8("Yeah(?s:.*)there");
        ParseResult parsed = TrinoRegexpParser.parse(pattern, Regexp.LIKE_PERL);
        List<Boolean> outcomes = new ArrayList<>();
        boolean bothInitialize = false;
        for (long maxMemory = smallestBudget(pattern); !bothInitialize; maxMemory += 16) {
            assertThat(maxMemory).isLessThan(1 << 20);
            TrinoCompiledPattern baseline = TrinoCompiledPattern.create(CompiledPattern.analyzeParsedForTrino(pattern, parsed, Regexp.LIKE_PERL, maxMemory, ByteFrequencies.uniform(), CompiledPattern.ScanPlanMode.DEFAULT));
            TrinoRegexp regexp = TrinoRegexp.compile(pattern, TrinoRegexp.Options.defaults().setMaxMemory(maxMemory));
            assertThat(regexp.usesOrderedLiteralMatcherForDiagnostics()).as("matcher at %s", maxMemory).isTrue();
            long requiredBytes = baseline.requiredBytesRetainedSizeForDiagnostics();
            if (requiredBytes == 0) {
                continue;
            }
            Prog program = regexp.re2().forwardProgramForDiagnostics();
            boolean keeps = regexp.re2().requiredBytesForDiagnostics() != null;
            long allowance = program.dfaMemory() + (keeps ? requiredBytes : 0);
            boolean costsDfa = false;
            for (Dfa.DfaInstance.Kind kind : List.of(Dfa.DfaInstance.Kind.FIRST_MATCH, Dfa.DfaInstance.Kind.LONGEST_MATCH)) {
                costsDfa |= Dfa.DfaInstance.initializes(program, kind, allowance / 2) &&
                        !Dfa.DfaInstance.initializes(program, kind, (allowance - requiredBytes) / 2);
            }
            assertThat(keeps).as("required bytes at %s", maxMemory).isEqualTo(requiredBytes <= allowance && !costsDfa);
            if (requiredBytes <= allowance) {
                outcomes.add(keeps);
            }
            bothInitialize = keeps &&
                    Dfa.DfaInstance.initializes(program, Dfa.DfaInstance.Kind.FIRST_MATCH, program.dfaMemory() / 2) &&
                    Dfa.DfaInstance.initializes(program, Dfa.DfaInstance.Kind.LONGEST_MATCH, program.dfaMemory() / 2);
        }
        assertThat(outcomes).contains(false, true);
    }

    @Test
    public void testLiteralSearchMemoryIsReservedFromForwardDfa()
    {
        Slice pattern = utf8(".*literal.*");
        // The compile builds no scan plan for this pattern, so its program and DFA allowance
        // differ from the plain program's only by the charges of the search, the dot-star matcher
        // and the required bytes.
        long defaultMaxMemory = TrinoRegexp.Options.defaults().maxMemory();
        Prog control = Compiler.compile(TrinoRegexpParser.parse(pattern, Regexp.LIKE_PERL).regexp(), false, defaultMaxMemory - defaultMaxMemory / 3);
        TrinoRegexp regexp = TrinoRegexp.compile(pattern);

        LiteralSearchKernel search = regexp.re2().literalSearchForDiagnostics();
        assertThat(search).isNotNull();
        assertThat(regexp.re2().usesScanPlanForDiagnostics()).isFalse();
        assertThat(regexp.re2().forwardProgramForDiagnostics().size()).isEqualTo(control.size());
        assertThat(regexp.re2().requiredBytesForDiagnostics()).isNotNull();
        assertThat(control.dfaMemory() - regexp.re2().forwardProgramForDiagnostics().dfaMemory())
                .isEqualTo(search.estimatedRetainedSize() +
                        regexp.re2().createDotStarLiteralSpanMatcher().estimatedRetainedSize() +
                        regexp.re2().requiredBytesRetainedSizeForDiagnostics());

        // As for the ordered literal matcher, a short pattern that does not grow when flattened
        // keeps the search at the smallest budget that fits it.
        TrinoRegexp smallest = compileAtSmallestBudget(pattern);
        assertThat(smallest.re2().literalSearchForDiagnostics()).isNotNull();
        Slice source = utf8("xxliteralyy\nliteral");
        assertThat(smallest.contains(source)).isTrue();
        assertThat(smallest.contains(utf8("xxlitera lyy"))).isFalse();
        assertThat(smallest.count(source)).isEqualTo(2);
        assertThat(smallest.extract(source)).isEqualTo(utf8("xxliteralyy"));

        // A capture's leading-literal scan plan reserves its memory before the search, and from
        // the budget at which the plan fits until the search fits beside it, it leaves the search
        // out. The plan then answers alone.
        Slice captured = utf8("(aa).*");
        long maxMemory = smallestBudget(captured);
        TrinoRegexp fallback = TrinoRegexp.compile(captured, TrinoRegexp.Options.defaults().setMaxMemory(maxMemory));
        while (!fallback.re2().usesScanPlanForDiagnostics()) {
            assertThat(maxMemory).isLessThan(1 << 20);
            maxMemory++;
            fallback = TrinoRegexp.compile(captured, TrinoRegexp.Options.defaults().setMaxMemory(maxMemory));
        }
        assertThat(fallback.re2().literalSearchForDiagnostics()).as("search at %s", maxMemory).isNull();
        assertThat(TrinoRegexp.compile(captured).re2().literalSearchForDiagnostics()).isNotNull();
        assertThat(fallback.re2().findPlanForDiagnostics()).isEqualTo(CompiledPattern.BooleanPlanKind.CONTAINS);
        Slice capturedSource = utf8("xa aayy\naa");
        assertThat(fallback.contains(capturedSource)).isTrue();
        assertThat(fallback.contains(utf8("xa ayy"))).isFalse();
        assertThat(fallback.count(capturedSource)).isEqualTo(2);
        assertThat(fallback.extract(capturedSource, 1)).isEqualTo(utf8("aa"));
        assertThat(fallback.extract(capturedSource)).isEqualTo(utf8("aayy"));
    }

    private static TrinoRegexp compileAtSmallestBudget(Slice pattern)
    {
        return TrinoRegexp.compile(pattern, TrinoRegexp.Options.defaults().setMaxMemory(smallestBudget(pattern)));
    }

    private static long smallestBudget(Slice pattern)
    {
        return TestingPatternShapes.compileAtSmallestBudget(maxMemory -> TrinoRegexp.compile(pattern, TrinoRegexp.Options.defaults().setMaxMemory(maxMemory)).re2(), _ -> true).maxMemoryBytes();
    }

    @Test
    public void testOrderedLiteralMatcherConcurrentReuse()
            throws Exception
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(first)(?s:.*)(second)"));
        Slice source = utf8("xxfirst\nsecondyy");
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int task = 0; task < 100; task++) {
                futures.add(executor.submit(() ->
                        regexp.contains(source) && regexp.extract(source, 2).equals(utf8("second"))));
            }
            for (Future<Boolean> future : futures) {
                assertThat(future.get()).isTrue();
            }
        }
    }

    @Test
    public void testFullCaseFoldFirstMatchOperationsIgnoreEscapesPastTheMatchWindow()
    {
        // The first-match operations and a matcher's first find check for escapes only in the
        // window an earlier match could use, so an escape far after the first match, here the
        // ligature ff, leaves them on the folded literals; checking the whole input would hand
        // extract, position and the find to the engine.
        String pattern = "(?i)error|warn|fatal";
        if (!VectorSupport.isAvailable()) {
            assertThat(TrinoRegexp.compile(utf8(pattern)).fullCaseFoldAlternationForDiagnostics()).isNull();
            return;
        }
        Slice lateEscape = utf8("info WARN then " + "filler text, ".repeat(5000) + "\uFB00 ERROR");
        assertDirectRoute(pattern, "contains", "a long input with a late ff ligature", (regexp, description) -> assertThat(regexp.contains(lateEscape)).as(description).isTrue());
        assertDirectRoute(pattern, "extract", "a long input with a late ff ligature", (regexp, description) -> assertThat(regexp.extract(lateEscape)).as(description).isEqualTo(utf8("WARN")));
        assertDirectRoute(pattern, "position", "a long input with a late ff ligature", (regexp, description) -> assertThat(regexp.position(lateEscape, 1, 1)).as(description).isEqualTo(6));
        assertDirectRoute(pattern, "find", "a long input with a late ff ligature", (regexp, description) -> assertThat(regexp.matcher(lateEscape).find()).as(description).isTrue());

        // An escape before the search start does not disqualify the search either.
        Slice earlyEscape = utf8("\uFB00 info WARN then ERROR " + "filler text, ".repeat(100));
        assertDirectRoute(pattern, "position", "an input with an early ff ligature", (regexp, description) -> assertThat(regexp.position(earlyEscape, 3, 1)).as(description).isEqualTo(8));
    }

    @Test
    public void testFullCaseFoldAlternationScansOnceWhereTheEngineFiltersStarts()
    {
        // Where the engine searches for its own start literal filter, an escape scan would read
        // the input a second time. A short input takes one check for bytes outside ASCII instead:
        // all ASCII runs on the folded literals, and any other byte, here e acute, which is no
        // escape, sends every operation to the engine. A long input sends the operations that read
        // every match to the engine. A pattern whose engine has no start filter, such as rebar's
        // seven names, keeps the escape scans on both.
        String filtered = "(?i)error|warn|fatal";
        String unfiltered = "(?i)Sherlock|Holmes|Watson|Irene|Adler|John|Baker";
        if (!VectorSupport.isAvailable()) {
            assertThat(TrinoRegexp.compile(utf8(filtered)).fullCaseFoldAlternationForDiagnostics()).isNull();
            return;
        }
        for (String pattern : List.of(filtered, unfiltered)) {
            Prog program = TrinoRegexp.compile(utf8(pattern)).re2().forwardProgramForDiagnostics();
            assertThat(Dfa.DfaInstance.searchesStartLiteralFilter(program, Dfa.DfaInstance.Kind.FIRST_MATCH)).as(pattern).isEqualTo(pattern.equals(filtered));
        }
        String filler = "filler text, ".repeat(100);
        Slice shortAscii = utf8("info WARN then ERROR, John");
        Slice shortOther = utf8("caf\u00E9 WARN then ERROR, John");
        Slice longAscii = utf8("info WARN then ERROR, John " + filler);
        assertThat(shortOther.length()).isLessThan(TrinoRegexp.FullCaseFoldAlternationTrinoRegexp.SHORT_INPUT_BYTES);
        assertThat(longAscii.length()).isGreaterThanOrEqualTo(TrinoRegexp.FullCaseFoldAlternationTrinoRegexp.SHORT_INPUT_BYTES);
        List<Consumer<TrinoRegexp>> shortOperations = List.of(
                regexp -> assertThat(regexp.contains(shortOther)).isTrue(),
                regexp -> assertThat(regexp.count(shortOther)).isEqualTo(2),
                regexp -> assertThat(regexp.position(shortOther, 1, 2)).isEqualTo(16),
                regexp -> assertThat(regexp.extract(shortOther)).isEqualTo(utf8("WARN")),
                regexp -> assertThat(regexp.extractAll(shortOther, 0)).containsExactly(utf8("WARN"), utf8("ERROR")),
                regexp -> assertThat(regexp.split(shortOther)).hasSize(3),
                regexp -> assertThat(regexp.replace(shortOther, utf8("x"))).isEqualTo(utf8("caf\u00E9 x then x, John")),
                regexp -> assertThat(regexp.matcher(shortOther).find()).isTrue(),
                regexp -> assertThat(regexp.matcher(shortAscii).reset(shortOther).find()).isTrue());
        for (Consumer<TrinoRegexp> operation : shortOperations) {
            assertEngineAnswers(filtered, operation);
        }
        assertDirectRoute(unfiltered, "count", shortOther.toStringUtf8(), (regexp, description) -> assertThat(regexp.count(shortOther)).as(description).isEqualTo(1));
        assertDirectRoute(unfiltered, "find", shortOther.toStringUtf8(), (regexp, description) -> assertThat(regexp.matcher(shortOther).find()).as(description).isTrue());
        assertDirectRoute(filtered, "count", shortAscii.toStringUtf8(), (regexp, description) -> assertThat(regexp.count(shortAscii)).as(description).isEqualTo(2));
        assertDirectRoute(filtered, "find", shortAscii.toStringUtf8(), (regexp, description) -> assertThat(regexp.matcher(shortAscii).find()).as(description).isTrue());
        assertEngineAnswers(filtered, regexp -> assertThat(regexp.count(longAscii)).isEqualTo(2));
        assertEngineAnswers(filtered, regexp -> assertThat(regexp.extractAll(longAscii, 0)).hasSize(2));
        assertDirectRoute(filtered, "extract", "a long ASCII input", (regexp, description) -> assertThat(regexp.extract(longAscii)).as(description).isEqualTo(utf8("WARN")));
        assertDirectRoute(unfiltered, "count", "a long ASCII input", (regexp, description) -> assertThat(regexp.count(longAscii)).as(description).isEqualTo(1));

        // The first budget that admits the folded literals leaves the engine's first-match DFA
        // too little memory to initialize, so no start filter runs and the pattern keeps the
        // escape scans: e acute, which is no escape, stays on the folded literals, and a matcher
        // creates no engine matcher, which would add to its retained size.
        long maxMemory = smallestBudget(utf8(filtered));
        TrinoRegexp starved = TrinoRegexp.compile(utf8(filtered), TrinoRegexp.Options.defaults().setMaxMemory(maxMemory));
        while (starved.fullCaseFoldAlternationForDiagnostics() == null) {
            assertThat(maxMemory).isLessThan(1 << 20);
            maxMemory += 16;
            starved = TrinoRegexp.compile(utf8(filtered), TrinoRegexp.Options.defaults().setMaxMemory(maxMemory));
        }
        assertThat(starved.re2().forwardProgramForDiagnostics().leavesDfaInitialization(0, Dfa.DfaInstance.Kind.FIRST_MATCH)).as("DFA at %s", maxMemory).isFalse();
        assertThat(starved.count(shortOther)).isEqualTo(2);
        TrinoRegexpMatcher matcher = starved.matcher(shortOther);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.retainedSizeInBytes()).isEqualTo(starved.matcher(shortAscii).retainedSizeInBytes());
    }

    // The engine initializes a DFA or the reverse program as it answers, and the folded literals
    // neither.
    private static void assertEngineAnswers(String pattern, Consumer<TrinoRegexp> operation)
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(pattern));
        operation.accept(regexp);
        Prog program = regexp.re2().forwardProgramForDiagnostics();
        assertThat(Stream.of(Dfa.DfaInstance.Kind.values()).anyMatch(kind -> program.cachedDfaIfPresent(kind) != null) || regexp.re2().isReverseProgramComputed())
                .as("engine initialized a DFA or the reverse program")
                .isTrue();
    }

    @Test
    public void testDotStarLiteralSpanEdgeCases()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(".*coolfunctionname.*"));
        Slice backing = utf8("!é💰coolfunctionnameж終?");
        Slice source = Slices.wrappedBuffer(backing.byteArray(), backing.byteArrayOffset() + 1, backing.length() - 2);
        assertThat(regexp.extract(source)).isEqualTo(source);
        assertThat(regexp.position(source)).isEqualTo(1);
        assertNoCachedDfa(regexp);

        TrinoRegexp absent = TrinoRegexp.compile(utf8(".*coolfunctionname.*"));
        assertThat(absent.extract(utf8("before\nafter"))).isNull();
        assertThat(absent.replace(utf8("before\nafter"), utf8("_"))).isEqualTo(utf8("before\nafter"));
        assertNoCachedDfa(absent);

        TrinoRegexp dotAll = TrinoRegexp.compile(utf8("(?s:.*coolfunctionname.*)"));
        assertThat(dotAll.extract(utf8("before\ncoolfunctionname\nafter")))
                .isEqualTo(utf8("before\ncoolfunctionname\nafter"));

        TrinoRegexp lazySuffix = TrinoRegexp.compile(utf8(".*coolfunctionname.*?"));
        assertThat(lazySuffix.extract(utf8("prefix-coolfunctionname-suffix")))
                .isEqualTo(utf8("prefix-coolfunctionname"));

        TrinoRegexp captured = TrinoRegexp.compile(utf8("(.*coolfunctionname.*)"));
        assertThat(captured.extract(utf8("before\ncoolfunctionname!\nafter"), 1))
                .isEqualTo(utf8("coolfunctionname!"));
        assertThat(captured.replace(utf8("coolfunctionname!"), utf8("$1")))
                .isEqualTo(utf8("coolfunctionname!"));
        assertThat(captured.replace(utf8("coolfunctionname!"), groups -> groups.getFirst()))
                .isEqualTo(utf8("coolfunctionname!"));
    }

    @Test
    public void testLateMatchOperations()
    {
        // Each pattern against a run of filler that matches nowhere, or only in its last bytes,
        // before a final line feed for the patterns that end at $. The public operations and the
        // general engine agree, and extract and replace find exactly the late match.
        Slice replacement = Slices.utf8Slice("_".repeat(128));
        List<LateMatchCase> cases = List.of(
                new LateMatchCase("[;x]", 'a', "x", false),
                new LateMatchCase("([a-z]+)-([0-9]+)", '.', "abc-123", false),
                new LateMatchCase("a$", 'b', "a", true),
                new LateMatchCase("[a-z]+$", '1', "abc", true),
                new LateMatchCase("(?:foo|bar)+$", '.', "foobar", true),
                // The space before the letter is the word boundary.
                new LateMatchCase("\\ba\\b", 'b', " a", false));
        for (LateMatchCase lateMatchCase : cases) {
            TrinoRegexp regexp = TrinoRegexp.compile(Slices.utf8Slice(lateMatchCase.pattern()));
            for (int sourceLength : new int[] {1024, 32768}) {
                for (boolean match : new boolean[] {false, true}) {
                    byte[] sourceBytes = new byte[sourceLength];
                    Arrays.fill(sourceBytes, (byte) lateMatchCase.fill());
                    int end = lateMatchCase.finalLineFeed() ? sourceLength - 1 : sourceLength;
                    if (lateMatchCase.finalLineFeed()) {
                        sourceBytes[end] = '\n';
                    }
                    byte[] matchBytes = lateMatchCase.match().getBytes(UTF_8);
                    if (match) {
                        System.arraycopy(matchBytes, 0, sourceBytes, end - matchBytes.length, matchBytes.length);
                    }
                    Slice source = Slices.wrappedBuffer(sourceBytes);
                    String description = "%s %s %s".formatted(lateMatchCase.pattern(), sourceLength, match ? "late match" : "no match");
                    Slice expectedExtract = match ? Slices.utf8Slice(lateMatchCase.match().strip()) : null;
                    Slice expectedReplacement = source;
                    if (match) {
                        DynamicSliceOutput output = new DynamicSliceOutput(sourceLength + replacement.length());
                        output.writeBytes(source, 0, end - expectedExtract.length());
                        output.writeBytes(replacement);
                        output.writeBytes(source, end, sourceLength - end);
                        expectedReplacement = output.slice();
                    }

                    assertThat(regexp.contains(source)).as(description).isEqualTo(match);
                    assertThat(regexp.re2().matchInto(source, CompiledPattern.Anchor.UNANCHORED, null)).as(description).isEqualTo(match);
                    assertThat(regexp.extract(source)).as(description).isEqualTo(expectedExtract);
                    assertThat(regexp.replace(source, replacement)).as(description).isEqualTo(expectedReplacement);
                }
            }
        }

        // A four-byte text whose final line is the class run, or holds none of it.
        TrinoRegexp finalLineClass = TrinoRegexp.compile(Slices.utf8Slice("[a-z]+$"));
        for (String text : List.of("111\n", "abc\n")) {
            Slice source = Slices.utf8Slice(text);
            boolean expected = text.startsWith("a");
            assertThat(finalLineClass.re2().lookingAt(source)).as(text).isEqualTo(expected);
            assertThat(finalLineClass.re2().matchInto(source, CompiledPattern.Anchor.ANCHOR_START, null)).as(text).isEqualTo(expected);
        }
    }

    private record LateMatchCase(String pattern, char fill, String match, boolean finalLineFeed) {}

    @Test
    public void testLargeUnicodeRepeatUsesCompactProgram()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("\\p{L}{256}"));
        assertThat(regexp.re2().usesCompactBoundedCharacterClassForDiagnostics()).isTrue();

        Slice source = utf8("!" + "δ".repeat(300) + "?" + "a".repeat(256));
        assertThat(regexp.contains(source)).isTrue();
        assertThat(regexp.count(source)).isEqualTo(2);
        assertThat(regexp.position(source)).isEqualTo(2);
        assertThat(regexp.extract(source)).isEqualTo(utf8("δ".repeat(256)));
        assertThat(strings(regexp.extractAll(source)))
                .containsExactly("δ".repeat(256), "a".repeat(256));
        assertNoCachedDfa(regexp);
    }

    @Test
    public void testUnboundedUnicodeRepeatUsesCompactProgram()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("\\p{L}+"));
        assertThat(regexp.re2().usesCompactBoundedCharacterClassForDiagnostics()).isTrue();

        Slice source = utf8("1δé!abc?");
        assertThat(regexp.contains(source)).isTrue();
        assertThat(regexp.count(source)).isEqualTo(2);
        assertThat(regexp.position(source)).isEqualTo(2);
        assertThat(regexp.extract(source)).isEqualTo(utf8("δé"));
        assertThat(strings(regexp.extractAll(source))).containsExactly("δé", "abc");
        assertNoCachedDfa(regexp);
    }

    // The check runs on a direct route: a literal alternation without an engine, or an engine
    // that initialized neither a DFA nor the reverse program. Its assertions and the route's
    // describe themselves by the operation, pattern, and source.
    private static void assertDirectRoute(String pattern, String operation, String source, BiConsumer<TrinoRegexp, String> check)
    {
        String description = "%s: %s on %s".formatted(operation, pattern, source);
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(pattern));
        check.accept(regexp, description);
        if (regexp.re2() != null) {
            assertNoCachedDfa(regexp, description);
        }
    }

    private static void assertNoCachedDfa(TrinoRegexp regexp)
    {
        assertNoCachedDfa(regexp, regexp.pattern().toStringUtf8());
    }

    private static void assertNoCachedDfa(TrinoRegexp regexp, String description)
    {
        for (Dfa.DfaInstance.Kind kind : Dfa.DfaInstance.Kind.values()) {
            assertThat(regexp.re2().forwardProgramForDiagnostics().cachedDfaIfPresent(kind))
                    .as("direct boundary operation %s initialized %s DFA", description, kind)
                    .isNull();
        }
        assertThat(regexp.re2().isReverseProgramComputed())
                .as("direct boundary operation %s computed the reverse program", description)
                .isFalse();
    }

    @Test
    public void testSingleByteRepeatOperations()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("x*"));
        Slice source = utf8("axxa💰");

        assertThat(regexp.count(source)).isEqualTo(5);
        assertThat(strings(regexp.extractAll(source))).containsExactly("", "xx", "", "", "");
        assertThat(strings(regexp.split(source))).containsExactly("", "a", "", "a", "💰", "");
        assertThat(regexp.replace(source, utf8("_")).toStringUtf8()).isEqualTo("_a__a_💰_");
        assertThat(regexp.replace(source, utf8("$0")).toStringUtf8()).isEqualTo("axxa💰");
        assertThat(regexp.replace(source, groups -> {
            assertThat(groups).isEmpty();
            return utf8("_");
        }).toStringUtf8()).isEqualTo("_a__a_💰_");

        assertThat(regexp.position(source, 1, 1)).isEqualTo(1);
        assertThat(regexp.position(source, 1, 2)).isEqualTo(2);
        assertThat(regexp.position(source, 1, 3)).isEqualTo(4);
        assertThat(regexp.position(source, 1, 4)).isEqualTo(5);
        assertThat(regexp.position(source, 1, 5)).isEqualTo(6);
        assertThat(regexp.position(source, 1, 6)).isEqualTo(-1);
        assertThat(regexp.position(source, Long.MAX_VALUE, 1)).isEqualTo(-1);

        assertThatThrownBy(() -> regexp.replace(source, utf8("$1")))
                .isInstanceOf(TrinoRegexpReplacementException.class)
                .extracting(throwable -> ((TrinoRegexpReplacementException) throwable).byteOffset())
                .isEqualTo(0);
        assertThatThrownBy(() -> regexp.replace(source, utf8("$1")))
                .hasMessageContaining("unknown group");
        assertThatThrownBy(() -> regexp.replace(source, utf8("${missing}")))
                .isInstanceOf(TrinoRegexpReplacementException.class)
                .hasMessageContaining("unknown named group");

        TrinoRegexp captured = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(strings(captured.extractAll(source, 1))).containsExactly("", "xx", "", "", "");
    }

    @Test
    public void testCompileBuildsOnlyEligibleSingleByteMatcher()
    {
        TrinoRegexp delimiter = TrinoRegexp.compile(utf8("[,;]"));
        assertThat(delimiter.isSingleByteMatcherComputed()).isTrue();
        assertThat(delimiter.contains(utf8("abc;def"))).isTrue();
        assertThat(delimiter.contains(Slices.wrappedBuffer(utf8("xxabc;defyy").getBytes(), 2, 7))).isTrue();
        assertThat(delimiter.contains(utf8("abcdef"))).isFalse();
        assertThatThrownBy(() -> delimiter.contains(null)).isInstanceOf(NullPointerException.class);

        TrinoRegexp captures = TrinoRegexp.compile(utf8("([a-z]+)-([0-9]+)"));
        assertThat(captures.contains(utf8("abc-123"))).isTrue();
        assertThat(captures.isSingleByteMatcherComputed()).isFalse();
        assertThatThrownBy(() -> captures.contains(null)).isInstanceOf(NullPointerException.class);

        for (String pattern : new String[] {"a$", "\\ba\\b"}) {
            TrinoRegexp unsupported = TrinoRegexp.compile(utf8(pattern));
            assertThat(unsupported.contains(utf8("a"))).isTrue();
            assertThat(unsupported.contains(utf8("bbb"))).isFalse();
            assertThat(unsupported.isSingleByteMatcherComputed()).isFalse();
        }
    }

    @Test
    public void testCapturedSingleByteRepeatOperations()
    {
        Slice source = utf8("axx");

        TrinoRegexp position = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(position.position(source, 1, 2)).isEqualTo(2);

        TrinoRegexp groupZero = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(strings(groupZero.extractAll(source, 0))).containsExactly("", "xx", "");

        TrinoRegexp capturedGroup = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(strings(capturedGroup.extractAll(source, 1))).containsExactly("", "xx", "");

        TrinoRegexp split = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(strings(split.split(source))).containsExactly("", "a", "", "");

        TrinoRegexp groupZeroReplacement = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(groupZeroReplacement.replace(source, utf8("$0"))).isEqualTo(source);

        TrinoRegexp capturedReplacement = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(capturedReplacement.replace(source, utf8("$1"))).isEqualTo(source);

        TrinoRegexp lambdaReplacement = TrinoRegexp.compile(utf8("(x*)"));
        assertThat(lambdaReplacement.replace(source, _ -> utf8("_"))).isEqualTo(utf8("_a__"));
    }

    @Test
    public void testSingleByteRepeatOperationsWithMalformedUtf8AndSliceOffset()
    {
        byte[] malformedBacking = {
                '!', 'a', (byte) 0xED, (byte) 0xA0, (byte) 0x80, 'x', 'x', (byte) 0xFF, '?',
        };
        assertSingleByteRepeatOperationsMatchGeneralMatcher(
                utf8("x*"),
                Slices.wrappedBuffer(malformedBacking, 1, malformedBacking.length - 2));
    }

    @Test
    public void testNamedGroupThatCannotMatch()
    {
        // Simplification removes the branch that can never match, but its group keeps its name.
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(?<x>a)[a&&b]|b"));
        assertThat(regexp.namedCapturingGroups()).isEqualTo(Map.of("x", 1));
        assertThat(regexp.replace(utf8("b"), utf8("_${x}_"))).isEqualTo(utf8("__"));

        // A named group that takes no part in the match substitutes nothing.
        assertThat(TrinoRegexp.compile(utf8("(?<name>a)?b")).replace(utf8("b"), utf8("_${name}_")))
                .isEqualTo(utf8("__"));
    }

    @Test
    public void testReplacementRetainsOnlyReferencedGroups()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)(k)(l)"));
        assertRetainedReplacementGroups(regexp, "_", 0);
        assertRetainedReplacementGroups(regexp, "$0", 0);
        assertRetainedReplacementGroups(regexp, "$00", 0);
        assertRetainedReplacementGroups(regexp, "\\$9", 0);
        assertRetainedReplacementGroups(regexp, "$01", 1);
        assertRetainedReplacementGroups(regexp, "$1", 1);
        assertRetainedReplacementGroups(regexp, "$05", 5);
        assertRetainedReplacementGroups(regexp, "$10", 10);
        assertRetainedReplacementGroups(regexp, "$12", 12);
        assertRetainedReplacementGroups(regexp, "$123", 12);
        assertRetainedReplacementGroups(regexp, "$13", 1);
        assertRetainedReplacementGroups(regexp, "$99", 9);
        assertRetainedReplacementGroups(regexp, "$2$11", 11);
        // Malformed replacements take the group-zero route and fail on the first match.
        assertRetainedReplacementGroups(regexp, "$", 0);
        assertRetainedReplacementGroups(regexp, "$12\\", 0);
        assertThat(regexp.replace(utf8("abcdefghijkl"), utf8("$123|$13|$05|$99")))
                .isEqualTo(utf8("l3|a3|e|i9"));

        TrinoRegexp oneGroup = TrinoRegexp.compile(utf8("(a)"));
        assertRetainedReplacementGroups(oneGroup, "$05", 0);
        assertRetainedReplacementGroups(oneGroup, "$9", 0);
        assertThat(oneGroup.replace(utf8("a"), utf8("$05$01$11"))).isEqualTo(utf8("a5aa1"));

        // Named references retain every group rather than resolving the name before a match.
        TrinoRegexp named = TrinoRegexp.compile(utf8("(?<first>a)(b)(?<third>c)?"));
        assertRetainedReplacementGroups(named, "${first}", 3);
        assertRetainedReplacementGroups(named, "${missing}", 3);
        assertRetainedReplacementGroups(named, "$2", 2);
        assertRetainedReplacementGroups(named, "${", 0);
        assertThat(named.replace(utf8("abab"), utf8("[${first}${third}]"))).isEqualTo(utf8("[a][a]"));
        assertRetainedReplacementGroups(TrinoRegexp.compile(utf8("x")), "${name}", 0);
    }

    @Test
    public void testMalformedReplacementReturnsNonmatchingSource()
    {
        Slice source = utf8("---");
        for (String expression : List.of("a", "(a)", "(?<name>a)", "a+", "(a)|(b)", "[a-c]", "cat|dog", "[0-9]{2}:", "\\d+", ".*x.*")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8(expression));
            for (String replacement : List.of("\\", "$", "$x", "${", "${}", "${name", "$9", "${missing}", "$0\\", "$1$")) {
                assertThat(regexp.replace(source, utf8(replacement)))
                        .as("%s with %s", expression, replacement)
                        .isSameAs(source);
            }
        }
    }

    @Test
    public void testMalformedReplacementFailsOnFirstMatch()
    {
        List<ReplacementRoute> routes = List.of(
                new ReplacementRoute("a", "-a-"),
                new ReplacementRoute("(a)", "-a-"),
                new ReplacementRoute("(?<name>a)", "-a-"),
                new ReplacementRoute("a+", "-aa-"),
                new ReplacementRoute("x*", ""),
                new ReplacementRoute("(a)|(b)", "-b-"),
                new ReplacementRoute("[a-c]", "-b-"),
                new ReplacementRoute("cat|dog", "-dog-"),
                new ReplacementRoute("[0-9]{2}:", "-12:-"),
                new ReplacementRoute("\\d+", "-12-"),
                new ReplacementRoute(".*x.*", "-x-"));
        for (ReplacementRoute route : routes) {
            String regexp = route.expression();
            String source = route.source();
            assertReplacementFailure(regexp, source, "ab\\", "backslash cannot be last in replacement", 2);
            assertReplacementFailure(regexp, source, "$0\\", "backslash cannot be last in replacement", 2);
            assertReplacementFailure(regexp, source, "x$", "dollar sign cannot be last in replacement", 1);
            assertReplacementFailure(regexp, source, "$0$", "dollar sign cannot be last in replacement", 2);
            assertReplacementFailure(regexp, source, "$x", "dollar sign must be followed by a digit or group name", 0);
            assertReplacementFailure(regexp, source, "é${", "invalid named group in replacement", 2);
            assertReplacementFailure(regexp, source, "${}", "invalid named group in replacement", 0);
            assertReplacementFailure(regexp, source, "_$9", "unknown group: 9", 1);
            assertReplacementFailure(regexp, source, "_${missing}", "unknown named group: missing", 1);
            assertReplacementFailure(regexp, source, "é${missing}", "unknown named group: missing", 2);
        }
    }

    @Test
    public void testReplacementTemplateCache()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(?<key>[a-z]+)=(?<value>[0-9]+)"));
        Slice source = utf8("a=1 bb=22 ccc=333");
        Slice named = utf8("${value}:${key}");
        assertThat(regexp.cachesReplacementForDiagnostics(named)).isFalse();
        assertThat(regexp.replace(source, named)).isEqualTo(utf8("1:a 22:bb 333:ccc"));
        assertThat(regexp.cachesReplacementForDiagnostics(named)).isTrue();
        // A hit reuses the template together with its retained groups and record size.
        assertThat(regexp.newReplacementPlan(source, named).maximumCapturingGroup()).isEqualTo(2);
        assertThat(regexp.replace(source, named)).isEqualTo(utf8("1:a 22:bb 333:ccc"));

        // Replacements of the same length are told apart by content.
        Slice forward = utf8("<$1|$2>");
        Slice reversed = utf8("<$2|$1>");
        for (int iteration = 0; iteration < 3; iteration++) {
            assertThat(regexp.replace(source, forward)).isEqualTo(utf8("<a|1> <bb|22> <ccc|333>"));
            assertThat(regexp.replace(source, reversed)).isEqualTo(utf8("<1|a> <22|bb> <333|ccc>"));
        }

        // The cache keeps its own copy, so reusing the caller's array for other content misses.
        byte[] reused = forward.getBytes();
        Slice reusedReplacement = Slices.wrappedBuffer(reused);
        assertThat(regexp.replace(source, reusedReplacement)).isEqualTo(utf8("<a|1> <bb|22> <ccc|333>"));
        System.arraycopy(reversed.getBytes(), 0, reused, 0, reused.length);
        assertThat(regexp.replace(source, reusedReplacement)).isEqualTo(utf8("<1|a> <22|bb> <333|ccc>"));

        // Views compare their own bytes, not the start of the backing array.
        byte[] backing = utf8("<$1|$2><$2|$1>").getBytes();
        Slice first = Slices.wrappedBuffer(backing, 0, forward.length());
        Slice second = Slices.wrappedBuffer(backing, forward.length(), reversed.length());
        assertThat(regexp.replace(source, first)).isEqualTo(utf8("<a|1> <bb|22> <ccc|333>"));
        assertThat(regexp.replace(source, second)).isEqualTo(utf8("<1|a> <22|bb> <333|ccc>"));
        assertThat(regexp.cachesReplacementForDiagnostics(reversed)).isTrue();
        assertThat(regexp.cachesReplacementForDiagnostics(first)).isFalse();

        // A long replacement is parsed on every call and leaves the cached entry in place.
        String padding = "-".repeat(TrinoReplacementPlan.MAXIMUM_CACHED_REPLACEMENT_LENGTH);
        Slice longReplacement = utf8("$1" + padding);
        for (int iteration = 0; iteration < 2; iteration++) {
            assertThat(regexp.replace(source, longReplacement)).isEqualTo(utf8("a%s bb%s ccc%s".formatted(padding, padding, padding)));
            assertThat(regexp.cachesReplacementForDiagnostics(longReplacement)).isFalse();
            assertThat(regexp.cachesReplacementForDiagnostics(reversed)).isTrue();
        }
        Slice longestCached = utf8("$1" + padding.substring(2));
        assertThat(regexp.replace(source, longestCached)).isEqualTo(utf8("a%s bb%s ccc%s".formatted(padding.substring(2), padding.substring(2), padding.substring(2))));
        assertThat(regexp.cachesReplacementForDiagnostics(longestCached)).isTrue();
    }

    @Test
    public void testMalformedReplacementIsNotCached()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(a)"));
        Slice source = utf8("-a-");
        Slice nonmatching = utf8("---");
        Slice cached = utf8("[$1]");
        assertThat(regexp.replace(source, cached)).isEqualTo(utf8("-[a]-"));
        for (String replacement : List.of("[$9]", "${missing}", "[\\", "$")) {
            Slice malformed = utf8(replacement);
            for (int iteration = 0; iteration < 2; iteration++) {
                assertThat(regexp.replace(nonmatching, malformed)).as(replacement).isSameAs(nonmatching);
                assertThatThrownBy(() -> regexp.replace(source, malformed))
                        .as(replacement)
                        .isInstanceOf(TrinoRegexpReplacementException.class);
                assertThat(regexp.cachesReplacementForDiagnostics(malformed)).as(replacement).isFalse();
            }
            assertThat(regexp.cachesReplacementForDiagnostics(cached)).as(replacement).isTrue();
        }
        // A cached replacement still returns a nonmatching source unchanged.
        assertThat(regexp.replace(nonmatching, cached)).isSameAs(nonmatching);
    }

    private static void assertRetainedReplacementGroups(TrinoRegexp regexp, String replacement, int expected)
    {
        assertThat(regexp.newReplacementPlan(Slices.EMPTY_SLICE, utf8(replacement)).maximumCapturingGroup())
                .as(replacement)
                .isEqualTo(expected);
    }

    private static void assertReplacementFailure(String expression, String source, String replacement, String message, int byteOffset)
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(expression));
        assertThatThrownBy(() -> regexp.replace(utf8(source), utf8(replacement)))
                .as("%s with %s", expression, replacement)
                .isInstanceOfSatisfying(TrinoRegexpReplacementException.class, exception -> {
                    assertThat(exception).hasMessage(message + " at byte offset " + byteOffset);
                    assertThat(exception.byteOffset()).isEqualTo(byteOffset);
                });
    }

    @Test
    public void testGroupValidationAndNonzeroSliceOffset()
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(abc)"));
        byte[] bytes = utf8("xxabcxx").getBytes();
        Slice source = Slices.wrappedBuffer(bytes, 2, 3);

        assertThat(regexp.extract(source, 1).toStringUtf8()).isEqualTo("abc");
        assertThatThrownBy(() -> regexp.extract(source, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> regexp.extract(source, 2)).isInstanceOf(IllegalArgumentException.class);
    }

    /// Each batch gives, for each selected row, the result of the single-value operation on an
    /// exact-length copy of the row's bytes, which has no neighboring bytes to read: `contains`
    /// for `filterBatch`, negated either way, and `contains`, `count`, `extract` of each group, and
    /// `replace` for the projections, with NULL for a NULL row and for an extraction that returns
    /// `null`. The single-value results come from the pattern compiled again without generation,
    /// so the batch does not find a replacement template that they cached. A replacement that
    /// fails on a row fails the batch there with the same exception, after the results before it.
    /// The patterns reach every [TrinoRegexp] class, interpreted and generated, including a
    /// generated delimited capture, empty matches, an unmatched group, `\b`, `^`, and `$` at row
    /// edges, and Trino's `$` before a final line feed, which the URL replacement keeps, and each
    /// matches some row. The columns are laid out as [TestingTrinoBatches#column] lays them out,
    /// over rows of multi-byte and malformed UTF-8, each run as a range and as a list of positions
    /// out of order and repeated, and the projections write over random bits and append to an
    /// output that already holds bytes. A range of 65 rows, the last of them a match, writes the
    /// second word of each bitmap.
    @Test
    public void testBatchOperations()
    {
        List<String> patterns = new ArrayList<>(List.of(
                "(?m)^",
                "first(?s:.*)second(?s:.*)third",
                ".*foo.*",
                "[0-9]{4}-[0-9]{2}-[0-9]{2}",
                "cat|dog",
                LITERAL_SET,
                "abc",
                "\\p{L}{2,4}",
                "\\bab\\b",
                "^ab$",
                "a*",
                "x?",
                "(a)|b",
                TestScanPlan.URL,
                "^([^/]*)/([^:]+):(.*)$",
                "x([a-z]+)!"));
        if (VectorSupport.isAvailable()) {
            patterns.add("(?i)error|warn|fatal");
        }
        List<byte[]> symbols = new ArrayList<>();
        for (String symbol : List.of("a", "b", "x", "ab", "abc", "é", "😀", " ", "\n", "/", ":", "!", "-", "1", "2026", "12", "foo", "cat", "dog", "WARN", "error", "first", "second", "third", "http://", "https://www.", "host")) {
            symbols.add(symbol.getBytes(UTF_8));
        }
        symbols.add(bytes(0xFF));
        symbols.add(bytes(0xC3));
        symbols.add(bytes(0xED, 0xA0, 0x80));
        // Rows that each pattern matches, among them two captures in one row and paths that the
        // anchored patterns match.
        List<String> fixedSources = List.of("", "http://host/path", "http://host/path\n", "https://www.host/\n", "https://host/x\ny", "ab", "xab", "abx", "2026-12-28", "first second third", "foo cat abc WARN", "xa!xb!", "a/b:c");
        List<String> replacements = List.of("_", "<$0>", "", "[$1]", "x$");
        Random random = new Random(20261229);
        Set<Class<?>> classes = new HashSet<>();
        boolean delimitedCapture = false;
        for (String pattern : patterns) {
            TrinoRegexp oracle = TrinoRegexp.compile(utf8(pattern));
            boolean anyMatch = false;
            for (boolean generateBytecode : new boolean[] {false, true}) {
                TrinoRegexp regexp = TrinoRegexp.compile(utf8(pattern), TrinoRegexp.Options.defaults().setGenerateBytecode(generateBytecode));
                classes.add(regexp.usesGeneratedBytecode() ? TrinoRegexp.CompiledScanTrinoRegexp.class : regexp.getClass());
                delimitedCapture |= regexp.usesGeneratedBytecode() && regexp.re2().scanPlan().operationsForDiagnostics().contains("RE2_DELIMITED_CAPTURE");
                String description = pattern + " generateBytecode=" + generateBytecode;
                for (int columnIndex = 0; columnIndex < 2; columnIndex++) {
                    List<Slice> sources = new ArrayList<>();
                    for (String source : fixedSources) {
                        sources.add(utf8(source));
                    }
                    for (int index = 0; index < 30; index++) {
                        ByteArrayOutputStream source = new ByteArrayOutputStream();
                        for (int symbol = random.nextInt(7); symbol > 0; symbol--) {
                            source.writeBytes(symbols.get(random.nextInt(symbols.size())));
                        }
                        sources.add(Slices.wrappedBuffer(source.toByteArray()));
                    }
                    Collections.shuffle(sources, random);
                    Column column = column(random, sources);
                    anyMatch |= assertBatches(description, regexp, oracle, replacements, column, selections(random, column.rowCount()), random);
                }
                assertBatches(description + " wide", regexp, oracle, replacements, wideColumn(oracle, fixedSources), List.of(new Selection(null, 0, 65)), random);
            }
            assertThat(anyMatch).as(pattern).isTrue();
        }
        Set<Class<?>> expectedClasses = new HashSet<>(Arrays.asList(TrinoRegexp.class.getPermittedSubclasses()));
        expectedClasses.add(TrinoRegexp.class);
        if (!VectorSupport.isAvailable()) {
            expectedClasses.remove(TrinoRegexp.FullCaseFoldAlternationTrinoRegexp.class);
        }
        assertThat(classes).containsExactlyInAnyOrderElementsOf(expectedClasses);
        assertThat(delimitedCapture).isTrue();
    }

    /// Each batch form checks its arguments before it reads a row, except each listed position,
    /// which it checks as it reads it, and checks each row that is not NULL before it runs the
    /// operation on it, as [TestTrinoLikeKernel#testFilterBatchArgumentChecks] checks LIKE's, both
    /// interpreted and generated. A rejected call writes nothing, apart from the results before a
    /// listed position it rejects. An extraction checks its group as `extract` does, and a
    /// replacement its template for null, even when it reads no row. A batch rejects an output
    /// that shares storage with an input that the loop reads after writing the output, or with
    /// another output.
    @Test
    public void testBatchArgumentChecks()
    {
        // The rows xa!, -, xb!, and --, in a backing array with bytes on both sides.
        Slice values = utf8("[xa!-xb!--]").slice(1, 9);
        int[] offsets = {0, 3, 4, 7, 9};
        int[] all = {0, 1, 2, 3};
        TrinoRegexp generated = TrinoRegexp.compile(utf8("x([a-z]+)!"), TrinoRegexp.Options.defaults().setGenerateBytecode(true));
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        // Each batch method, writing to outputs with room for four results.
        List<BatchCall> calls = List.of(
                (regexp, rows, rowOffsets, valid, base, positions, first, count, outputs) -> {
                    if (positions == null) {
                        regexp.filterBatch(rows, rowOffsets, valid, base, first, count, false, outputs.selected());
                    }
                    else {
                        regexp.filterBatch(rows, rowOffsets, valid, base, positions, first, count, false, outputs.selected());
                    }
                },
                (regexp, rows, rowOffsets, valid, base, positions, first, count, outputs) -> {
                    if (positions == null) {
                        regexp.containsBatch(rows, rowOffsets, valid, base, first, count, outputs.matches(), outputs.outputValid());
                    }
                    else {
                        regexp.containsBatch(rows, rowOffsets, valid, base, positions, first, count, outputs.matches(), outputs.outputValid());
                    }
                },
                (regexp, rows, rowOffsets, valid, base, positions, first, count, outputs) -> {
                    if (positions == null) {
                        regexp.countBatch(rows, rowOffsets, valid, base, first, count, outputs.counts(), outputs.outputValid());
                    }
                    else {
                        regexp.countBatch(rows, rowOffsets, valid, base, positions, first, count, outputs.counts(), outputs.outputValid());
                    }
                },
                (regexp, rows, rowOffsets, valid, base, positions, first, count, outputs) -> {
                    if (positions == null) {
                        regexp.extractBatch(rows, rowOffsets, valid, base, first, count, 1, outputs.sliceOutput(), outputs.outputOffsets(), outputs.outputValid());
                    }
                    else {
                        regexp.extractBatch(rows, rowOffsets, valid, base, positions, first, count, 1, outputs.sliceOutput(), outputs.outputOffsets(), outputs.outputValid());
                    }
                },
                (regexp, rows, rowOffsets, valid, base, positions, first, count, outputs) -> {
                    if (positions == null) {
                        regexp.replaceBatch(rows, rowOffsets, valid, base, first, count, utf8("$1"), outputs.sliceOutput(), outputs.outputOffsets(), outputs.outputValid());
                    }
                    else {
                        regexp.replaceBatch(rows, rowOffsets, valid, base, positions, first, count, utf8("$1"), outputs.sliceOutput(), outputs.outputOffsets(), outputs.outputValid());
                    }
                });
        for (TrinoRegexp regexp : List.of(TrinoRegexp.compile(utf8("x([a-z]+)!")), generated)) {
            String description = "generated=" + regexp.usesGeneratedBytecode();
            // Each output starts with the opposite of what the call writes.
            int[] output = {-1, -1, -1, -1};
            assertThat(regexp.filterBatch(values, offsets, null, 0, 0, 4, false, output)).as(description).isEqualTo(2);
            assertThat(output).as(description).containsExactly(0, 2, -1, -1);
            assertThat(regexp.filterBatch(values, offsets, new long[] {-1}, 0, all, 0, 4, true, output)).as(description).isEqualTo(2);
            assertThat(output).as(description).containsExactly(1, 3, -1, -1);
            long[] matches = {~0b0001L};
            long[] outputValid = {~0b1011L};
            assertThat(regexp.containsBatch(values, offsets, new long[] {0b1011}, 0, all, 0, 4, matches, outputValid)).as(description).isTrue();
            assertThat(matches).as(description).containsExactly(0b0001 | -16L);
            assertThat(outputValid).as(description).containsExactly(0b1011 | -16L);
            long[] counts = {0, 1, 1, 1};
            outputValid[0] = ~0b1011L;
            assertThat(regexp.countBatch(values, offsets, new long[] {0b1011}, 0, 0, 4, counts, outputValid)).as(description).isTrue();
            assertThat(counts).as(description).containsExactly(1, 0, 0, 0);
            assertThat(outputValid).as(description).containsExactly(0b1011 | -16L);

            // The base, the selection, and the validity bits the range covers. Every rejection
            // before the loop leaves the outputs as they were.
            Outputs untouched = new Outputs();
            for (BatchCall call : calls) {
                for (int[] positions : Arrays.asList(null, all)) {
                    assertThatThrownBy(() -> call.run(regexp, values, offsets, null, -1, positions, 0, 1, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                    assertThatThrownBy(() -> call.run(regexp, values, offsets, null, 5, positions, 0, 0, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                    assertThatThrownBy(() -> call.run(regexp, values, offsets, null, 0, positions, -1, 1, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                    assertThatThrownBy(() -> call.run(regexp, values, offsets, null, 0, positions, 0, -1, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                    assertThatThrownBy(() -> call.run(regexp, values, offsets, null, 0, positions, 1, 4, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                }
                assertThatThrownBy(() -> call.run(regexp, values, offsets, null, 1, null, 0, 4, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                assertThatThrownBy(() -> call.run(regexp, values, offsets, new long[0], 0, null, 0, 1, untouched)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            }
            untouched.assertUntouched(description);

            // Each row that is not NULL lies within the values, whose backing array has bytes on
            // both sides; a NULL row's offsets are not read. The validity word a listed position
            // reads is checked as the loop reads it.
            for (BatchCall call : calls) {
                for (int[] badOffsets : List.of(new int[] {0, 10}, new int[] {-1, 1}, new int[] {2, 1})) {
                    for (int[] positions : Arrays.asList(null, new int[] {0})) {
                        assertThatThrownBy(() -> call.run(regexp, values, badOffsets, null, 0, positions, 0, 1, new Outputs())).as(description).isInstanceOf(IndexOutOfBoundsException.class);
                        call.run(regexp, values, badOffsets, new long[] {0}, 0, positions, 0, 1, new Outputs());
                    }
                }
                assertThatThrownBy(() -> call.run(regexp, values, new int[67], new long[1], 1, new int[] {64}, 0, 1, new Outputs())).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            }

            // A listed position is checked when the loop reads it, after the results before it:
            // a negative position whose row, at a positive base, has readable offsets, and a
            // position past the last row whose validity bit is clear, so neither reads anything
            // the loop would reject.
            assertSecondPositionRejected(description, regexp, values, new int[] {0, 0, 3, 4, 7, 9}, null, 1, new int[] {0, -1});
            assertSecondPositionRejected(description, regexp, values, offsets, new long[] {0b0111}, 0, new int[] {0, 4});

            // The outputs: room for the selection, and a bit of each bitmap for each result.
            int[] empty = new int[66];
            int[] shortPositions = {-9, -9, -9};
            long[] shortCounts = {-9, -9, -9};
            int[] shortOffsets = {-9, -9, -9, -9};
            long[] oneWord = {5};
            DynamicSliceOutput unwritten = new DynamicSliceOutput(4);
            assertThatThrownBy(() -> regexp.filterBatch(values, offsets, null, 0, 0, 4, false, shortPositions)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.filterBatch(values, offsets, null, 0, all, 0, 4, false, shortPositions)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(regexp.containsBatch(values, empty, null, 0, 0, 64, new long[1], new long[1])).as(description).isFalse();
            assertThatThrownBy(() -> regexp.containsBatch(values, empty, null, 0, 0, 65, oneWord, new long[2])).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.containsBatch(values, empty, null, 0, 0, 65, new long[2], oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.containsBatch(values, offsets, null, 0, all, 0, 4, new long[0], oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(regexp.countBatch(values, empty, null, 0, 0, 64, new long[64], new long[1])).as(description).isFalse();
            assertThatThrownBy(() -> regexp.countBatch(values, offsets, null, 0, 0, 4, shortCounts, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.countBatch(values, offsets, null, 0, all, 0, 4, shortCounts, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.countBatch(values, empty, null, 0, 0, 65, new long[65], oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.extractBatch(values, offsets, null, 0, 0, 4, 1, unwritten, shortOffsets, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.extractBatch(values, offsets, null, 0, all, 0, 4, 1, unwritten, shortOffsets, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.extractBatch(values, empty, null, 0, 0, 65, 1, unwritten, new int[66], oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, null, 0, 0, 4, utf8("_"), unwritten, shortOffsets, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, null, 0, all, 0, 4, utf8("_"), unwritten, shortOffsets, oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.replaceBatch(values, empty, null, 0, 0, 65, utf8("_"), unwritten, new int[66], oneWord)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            long[] untouchedCounts = {-9, -9, -9, -9};
            int[] untouchedOffsets = {-9, -9, -9, -9, -9};
            assertThatThrownBy(() -> regexp.countBatch(values, offsets, null, 0, all, 0, 4, untouchedCounts, new long[0])).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.extractBatch(values, offsets, null, 0, all, 0, 4, 1, unwritten, untouchedOffsets, new long[0])).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, null, 0, all, 0, 4, utf8("_"), unwritten, untouchedOffsets, new long[0])).as(description).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(shortPositions).as(description).containsOnly(-9);
            assertThat(shortCounts).as(description).containsOnly(-9);
            assertThat(shortOffsets).as(description).containsOnly(-9);
            assertThat(untouchedCounts).as(description).containsOnly(-9);
            assertThat(untouchedOffsets).as(description).containsOnly(-9);
            assertThat(oneWord).as(description).containsOnly(5);
            assertThat(unwritten.size()).as(description).isZero();

            // The filter output may be the positions but not the offsets, and no other output may
            // share storage with an input that the loop reads after writing the output, or with
            // another output.
            int[] sharedOffsets = offsets.clone();
            int[] sharedPositions = all.clone();
            long[] sharedBits = {-1};
            assertAliasRejected(
                    description,
                    "output and offsets must be different arrays",
                    () -> regexp.filterBatch(values, sharedOffsets, null, 0, 0, 4, false, sharedOffsets),
                    () -> regexp.filterBatch(values, sharedOffsets, null, 0, all, 0, 4, false, sharedOffsets));
            assertAliasRejected(
                    description,
                    "matches and valid must be different arrays",
                    () -> regexp.containsBatch(values, offsets, sharedBits, 0, 0, 4, sharedBits, new long[1]),
                    () -> regexp.containsBatch(values, offsets, sharedBits, 0, all, 0, 4, sharedBits, new long[1]));
            assertAliasRejected(
                    description,
                    "matches and outputValid must be different arrays",
                    () -> regexp.containsBatch(values, offsets, null, 0, 0, 4, sharedBits, sharedBits),
                    () -> regexp.containsBatch(values, offsets, null, 0, all, 0, 4, sharedBits, sharedBits));
            assertAliasRejected(
                    description,
                    "counts and valid must be different arrays",
                    () -> regexp.countBatch(values, offsets, sharedBits, 0, 0, 1, sharedBits, new long[1]),
                    () -> regexp.countBatch(values, offsets, sharedBits, 0, all, 0, 1, sharedBits, new long[1]));
            assertAliasRejected(
                    description,
                    "counts and outputValid must be different arrays",
                    () -> regexp.countBatch(values, offsets, null, 0, 0, 1, sharedBits, sharedBits),
                    () -> regexp.countBatch(values, offsets, null, 0, all, 0, 1, sharedBits, sharedBits));
            assertAliasRejected(
                    description,
                    "outputValid and valid must be different arrays",
                    () -> regexp.containsBatch(values, offsets, sharedBits, 0, 0, 4, new long[1], sharedBits),
                    () -> regexp.containsBatch(values, offsets, sharedBits, 0, all, 0, 4, new long[1], sharedBits),
                    () -> regexp.countBatch(values, offsets, sharedBits, 0, 0, 4, new long[4], sharedBits),
                    () -> regexp.countBatch(values, offsets, sharedBits, 0, all, 0, 4, new long[4], sharedBits),
                    () -> regexp.extractBatch(values, offsets, sharedBits, 0, 0, 4, 1, new DynamicSliceOutput(0), new int[5], sharedBits),
                    () -> regexp.extractBatch(values, offsets, sharedBits, 0, all, 0, 4, 1, new DynamicSliceOutput(0), new int[5], sharedBits),
                    () -> regexp.replaceBatch(values, offsets, sharedBits, 0, 0, 4, utf8("_"), new DynamicSliceOutput(0), new int[5], sharedBits),
                    () -> regexp.replaceBatch(values, offsets, sharedBits, 0, all, 0, 4, utf8("_"), new DynamicSliceOutput(0), new int[5], sharedBits));
            assertAliasRejected(
                    description,
                    "outputOffsets and offsets must be different arrays",
                    () -> regexp.extractBatch(values, sharedOffsets, null, 0, 0, 3, 1, new DynamicSliceOutput(0), sharedOffsets, new long[1]),
                    () -> regexp.extractBatch(values, sharedOffsets, null, 0, all, 0, 3, 1, new DynamicSliceOutput(0), sharedOffsets, new long[1]),
                    () -> regexp.replaceBatch(values, sharedOffsets, null, 0, 0, 3, utf8("_"), new DynamicSliceOutput(0), sharedOffsets, new long[1]),
                    () -> regexp.replaceBatch(values, sharedOffsets, null, 0, all, 0, 3, utf8("_"), new DynamicSliceOutput(0), sharedOffsets, new long[1]));
            assertAliasRejected(
                    description,
                    "outputOffsets and positions must be different arrays",
                    () -> regexp.extractBatch(values, offsets, null, 0, sharedPositions, 0, 3, 1, new DynamicSliceOutput(0), sharedPositions, new long[1]),
                    () -> regexp.replaceBatch(values, offsets, null, 0, sharedPositions, 0, 3, utf8("_"), new DynamicSliceOutput(0), sharedPositions, new long[1]));
            // A DynamicSliceOutput keeps its array across reset, so a slice it returned before the
            // reset shares the array that the batch writes its results to.
            DynamicSliceOutput reused = new DynamicSliceOutput(16);
            reused.writeBytes(utf8("xa!-xb!--"));
            Slice earlier = reused.slice();
            reused.reset();
            assertAliasRejected(
                    description,
                    "values and sliceOutput must not share a backing array",
                    () -> regexp.extractBatch(earlier, offsets, null, 0, 0, 4, 1, reused, new int[5], new long[1]),
                    () -> regexp.extractBatch(earlier, offsets, null, 0, all, 0, 4, 1, reused, new int[5], new long[1]),
                    () -> regexp.replaceBatch(earlier, offsets, null, 0, 0, 4, utf8("_"), reused, new int[5], new long[1]),
                    () -> regexp.replaceBatch(earlier, offsets, null, 0, all, 0, 4, utf8("_"), reused, new int[5], new long[1]));
            assertAliasRejected(
                    description,
                    "replacement and sliceOutput must not share a backing array",
                    () -> regexp.replaceBatch(values, offsets, null, 0, 0, 4, earlier, reused, new int[5], new long[1]),
                    () -> regexp.replaceBatch(values, offsets, null, 0, all, 0, 4, earlier, reused, new int[5], new long[1]));
            assertThat(reused.size()).as(description).isZero();

            // The group and the replacement are checked first, as extract and replace check them,
            // even with no row to read.
            for (int group : new int[] {-1, 2}) {
                Throwable expected = catchThrowable(() -> regexp.extract(values, group));
                assertThat(expected).as(description).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> regexp.extractBatch(values, offsets, null, -1, 0, 0, group, new DynamicSliceOutput(0), new int[1], new long[0]))
                        .as(description)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(expected.getMessage());
                assertThatThrownBy(() -> regexp.extractBatch(values, offsets, null, -1, all, 0, 0, group, new DynamicSliceOutput(0), new int[1], new long[0]))
                        .as(description)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(expected.getMessage());
            }
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, null, -1, 0, 0, null, new DynamicSliceOutput(0), new int[1], new long[0]))
                    .as(description)
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("replacement is null");
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, null, -1, all, 0, 0, null, new DynamicSliceOutput(0), new int[1], new long[0]))
                    .as(description)
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("replacement is null");

            // A malformed replacement fails at the first row that holds a match, as replace fails
            // on a source that holds one, after the results before it: here a NULL row that
            // holds a match and a row that holds none.
            DynamicSliceOutput replaced = new DynamicSliceOutput(0);
            int[] replacedOffsets = {-7, -7, -7, -7};
            long[] replacedValid = {-7};
            assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, new long[] {0b1110}, 0, new int[] {0, 1, 2}, 0, 3, utf8("$1$"), replaced, replacedOffsets, replacedValid))
                    .as(description)
                    .isInstanceOfSatisfying(TrinoRegexpReplacementException.class, failure -> {
                        assertThat(failure).as(description).hasMessage("dollar sign cannot be last in replacement at byte offset 2");
                        assertThat(failure.byteOffset()).as(description).isEqualTo(2);
                    });
            assertThat(replaced.slice()).as(description).isEqualTo(utf8("-"));
            assertThat(replacedOffsets).as(description).containsExactly(0, 0, 1, -7);
            assertThat(replacedValid).as(description).containsExactly(-6);
        }

        // Extracting `.` from the rows b and a of an earlier slice of the output would overwrite
        // b with the first result, b, and then extract b again.
        DynamicSliceOutput output = new DynamicSliceOutput(2);
        output.writeBytes(utf8("ab"));
        Slice rows = output.slice();
        output.reset();
        assertThatThrownBy(() -> TrinoRegexp.compile(utf8(".")).extractBatch(rows, new int[] {0, 1, 2}, null, 0, new int[] {1, 0}, 0, 2, 0, output, new int[3], new long[1]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("values and sliceOutput must not share a backing array");
    }

    /// Requires each batch of `regexp` over the rows at `positions`, the first of them `xa!` and
    /// the second one that the batch rejects, to write the first result and then throw. An
    /// extraction and a replacement write the first result's end offset before they read the
    /// second position.
    private static void assertSecondPositionRejected(String description, TrinoRegexp regexp, Slice values, int[] offsets, long[] valid, int base, int[] positions)
    {
        int[] selected = {-9, -9};
        assertThatThrownBy(() -> regexp.filterBatch(values, offsets, valid, base, positions, 0, 2, false, selected)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(selected).as(description).containsExactly(0, -9);
        long[] matches = {-4};
        long[] outputValid = {-4};
        assertThatThrownBy(() -> regexp.containsBatch(values, offsets, valid, base, positions, 0, 2, matches, outputValid)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(matches).as(description).containsExactly(-3);
        assertThat(outputValid).as(description).containsExactly(-3);
        long[] counts = {-9, -9};
        outputValid[0] = -4;
        assertThatThrownBy(() -> regexp.countBatch(values, offsets, valid, base, positions, 0, 2, counts, outputValid)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(counts).as(description).containsExactly(1, -9);
        assertThat(outputValid).as(description).containsExactly(-3);
        DynamicSliceOutput extracted = new DynamicSliceOutput(0);
        int[] outputOffsets = {-7, -7, -7};
        outputValid[0] = -4;
        assertThatThrownBy(() -> regexp.extractBatch(values, offsets, valid, base, positions, 0, 2, 1, extracted, outputOffsets, outputValid)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(extracted.slice()).as(description).isEqualTo(utf8("a"));
        assertThat(outputOffsets).as(description).containsExactly(0, 1, -7);
        assertThat(outputValid).as(description).containsExactly(-3);
        DynamicSliceOutput replaced = new DynamicSliceOutput(0);
        Arrays.fill(outputOffsets, -7);
        outputValid[0] = -4;
        assertThatThrownBy(() -> regexp.replaceBatch(values, offsets, valid, base, positions, 0, 2, utf8("<$1>"), replaced, outputOffsets, outputValid)).as(description).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(replaced.slice()).as(description).isEqualTo(utf8("<a>"));
        assertThat(outputOffsets).as(description).containsExactly(0, 3, -7);
        assertThat(outputValid).as(description).containsExactly(-3);
    }

    private static void assertAliasRejected(String description, String message, ThrowingCallable... calls)
    {
        for (ThrowingCallable call : calls) {
            assertThatThrownBy(call)
                    .as(description)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(message);
        }
    }

    /// Requires every batch of `regexp` over each of `selections` of `column`, with the column's
    /// validity bits and without any, to give the results of `oracle`'s single-value operations
    /// on exact-length copies of its rows, as [#testBatchOperations()] describes, and returns
    /// whether any row matches.
    private static boolean assertBatches(String description, TrinoRegexp regexp, TrinoRegexp oracle, List<String> replacements, Column column, List<Selection> selections, Random random)
    {
        boolean[] matches = new boolean[column.rowCount()];
        boolean anyMatch = false;
        for (int position = 0; position < column.rowCount(); position++) {
            matches[position] = oracle.contains(column.rowCopy(position));
            anyMatch |= matches[position];
        }
        for (Selection selection : selections) {
            int[] rows = selection.rows();
            for (long[] valid : Arrays.asList(column.valid(), null)) {
                boolean nullable = valid != null;
                assertFilterBatch(description, column, nullable, matches, selection, (negated, batchRows, output) -> batchRows.positions() == null
                        ? regexp.filterBatch(column.values(), column.offsets(), valid, column.base(), batchRows.first(), batchRows.count(), negated, output)
                        : regexp.filterBatch(column.values(), column.offsets(), valid, column.base(), batchRows.positions(), batchRows.first(), batchRows.count(), negated, output));
                assertMatchesBatch(description + " contains", column, nullable, matches, selection, random, (results, resultsValid) -> selection.positions() == null
                        ? regexp.containsBatch(column.values(), column.offsets(), valid, column.base(), selection.first(), selection.count(), results, resultsValid)
                        : regexp.containsBatch(column.values(), column.offsets(), valid, column.base(), selection.positions(), selection.first(), selection.count(), results, resultsValid));

                String batch = "%s %s nullable=%s".formatted(description, selection.description(), nullable);
                long[] counts = new long[rows.length + 1];
                Arrays.fill(counts, -7);
                long[] countValid = randomBits(random, rows.length);
                long[] originalCountValid = countValid.clone();
                boolean anyNull = selection.positions() == null
                        ? regexp.countBatch(column.values(), column.offsets(), valid, column.base(), selection.first(), selection.count(), counts, countValid)
                        : regexp.countBatch(column.values(), column.offsets(), valid, column.base(), selection.positions(), selection.first(), selection.count(), counts, countValid);
                boolean expectedAnyNull = false;
                for (int index = 0; index < rows.length; index++) {
                    boolean isNull = nullable && column.isNull(rows[index]);
                    expectedAnyNull |= isNull;
                    assertThat(counts[index]).as("%s count %s", batch, index).isEqualTo(isNull ? 0 : oracle.count(column.rowCopy(rows[index])));
                    assertThat(isSet(countValid, index)).as("%s count %s", batch, index).isEqualTo(!isNull);
                }
                assertThat(anyNull).as("%s count", batch).isEqualTo(expectedAnyNull);
                assertThat(counts[rows.length]).as("%s count", batch).isEqualTo(-7);
                assertBitsUnchanged(batch + " count", countValid, originalCountValid, rows.length);

                for (int group = 0; group <= regexp.capturingGroupCount(); group++) {
                    int extractGroup = group;
                    assertSliceBatch(batch + " extract " + group, column, nullable, rows, random, source -> oracle.extract(source, extractGroup), (sliceOutput, outputOffsets, outputValid) -> selection.positions() == null
                            ? regexp.extractBatch(column.values(), column.offsets(), valid, column.base(), selection.first(), selection.count(), extractGroup, sliceOutput, outputOffsets, outputValid)
                            : regexp.extractBatch(column.values(), column.offsets(), valid, column.base(), selection.positions(), selection.first(), selection.count(), extractGroup, sliceOutput, outputOffsets, outputValid));
                }
                for (String replacement : replacements) {
                    Slice template = utf8(replacement);
                    assertSliceBatch(batch + " replace " + replacement, column, nullable, rows, random, source -> oracle.replace(source, template), (sliceOutput, outputOffsets, outputValid) -> selection.positions() == null
                            ? regexp.replaceBatch(column.values(), column.offsets(), valid, column.base(), selection.first(), selection.count(), template, sliceOutput, outputOffsets, outputValid)
                            : regexp.replaceBatch(column.values(), column.offsets(), valid, column.base(), selection.positions(), selection.first(), selection.count(), template, sliceOutput, outputOffsets, outputValid));
                }
            }
        }
        return anyMatch;
    }

    /// Requires a batch that appends its results to an output to give, for each of `rows`,
    /// `operation`'s result on a copy of the row, or NULL for a row that is NULL, counting no row
    /// NULL unless `nullable`, or a `null` result, up to the first row on which `operation` throws
    /// a replacement failure, and to throw that failure there. The output already holds bytes,
    /// and the batch leaves them as they were. It ends each result it completes at the size of
    /// the output and leaves the offsets and validity bits past the last such result as they
    /// were.
    private static void assertSliceBatch(String description, Column column, boolean nullable, int[] rows, Random random, Function<Slice, Slice> operation, SliceBatch batch)
    {
        List<Slice> expected = new ArrayList<>();
        TrinoRegexpReplacementException failure = null;
        for (int position : rows) {
            if (nullable && column.isNull(position)) {
                expected.add(null);
                continue;
            }
            try {
                expected.add(operation.apply(column.rowCopy(position)));
            }
            catch (TrinoRegexpReplacementException e) {
                failure = e;
                break;
            }
        }

        Slice prior = utf8("prior");
        DynamicSliceOutput sliceOutput = new DynamicSliceOutput(0);
        sliceOutput.writeBytes(prior);
        int[] outputOffsets = new int[rows.length + 2];
        Arrays.fill(outputOffsets, -7);
        long[] outputValid = randomBits(random, rows.length);
        long[] originalValid = outputValid.clone();
        if (failure != null) {
            TrinoRegexpReplacementException expectedFailure = failure;
            assertThatThrownBy(() -> batch.run(sliceOutput, outputOffsets, outputValid))
                    .as(description)
                    .isInstanceOfSatisfying(TrinoRegexpReplacementException.class, actual -> {
                        assertThat(actual).as(description).hasMessage(expectedFailure.getMessage());
                        assertThat(actual.byteOffset()).as(description).isEqualTo(expectedFailure.byteOffset());
                    });
        }
        else {
            assertThat(batch.run(sliceOutput, outputOffsets, outputValid)).as(description).isEqualTo(expected.contains(null));
        }
        int completed = expected.size();
        assertThat(sliceOutput.slice().slice(0, prior.length())).as(description).isEqualTo(prior);
        assertThat(outputOffsets[0]).as(description).isEqualTo(prior.length());
        for (int index = 0; index < completed; index++) {
            Slice result = sliceOutput.slice().slice(outputOffsets[index], outputOffsets[index + 1] - outputOffsets[index]);
            Slice expectedResult = expected.get(index);
            assertThat(isSet(outputValid, index)).as("%s result %s", description, index).isEqualTo(expectedResult != null);
            assertThat(result).as("%s result %s", description, index).isEqualTo(expectedResult == null ? Slices.EMPTY_SLICE : expectedResult);
        }
        assertThat(outputOffsets[completed]).as(description).isEqualTo(sliceOutput.size());
        assertThat(Arrays.copyOfRange(outputOffsets, completed + 1, outputOffsets.length)).as(description).containsOnly(-7);
        assertBitsUnchanged(description, outputValid, originalValid, completed);
    }

    /// Returns a column of 65 rows: 64 of `-`, the fourth of them NULL, and then the first of
    /// `sources` that `regexp` matches, whose bits lie in the second word of each bitmap.
    private static Column wideColumn(TrinoRegexp regexp, List<String> sources)
    {
        byte[] match = sources.stream()
                .map(TestTrinoRegexpFunctions::utf8)
                .filter(regexp::contains)
                .findFirst()
                .orElseThrow()
                .getBytes();
        byte[] values = new byte[64 + match.length];
        Arrays.fill(values, 0, 64, (byte) '-');
        System.arraycopy(match, 0, values, 64, match.length);
        int[] offsets = IntStream.rangeClosed(0, 65).map(position -> position == 65 ? values.length : position).toArray();
        return new Column(Slices.wrappedBuffer(values), offsets, new long[] {~(1L << 3), -1}, 0, 65);
    }

    @Test
    public void testMalformedUtf8IsNotValidated()
    {
        Slice malformed = Slices.wrappedBuffer(new byte[] {'A', (byte) 0xED, (byte) 0xA0, (byte) 0x80, 'B'});

        assertThat(TrinoRegexp.compile(utf8("B")).contains(malformed)).isTrue();
        assertThat(TrinoRegexp.compile(utf8("")).count(malformed)).isGreaterThan(0);
    }

    @Test
    public void testEveryRouteGivesTheEngineAnswerOnMalformedUtf8()
    {
        // One pattern for each route, compared on its sample with malformed UTF-8 put at every
        // byte offset: before, inside, and after its matches, and inside its characters. The
        // reference is the whole expression on the plain engine's NFA.
        TrinoRegexp.Options generating = TrinoRegexp.Options.defaults().setGenerateBytecode(true);
        List<MalformedInputRoute> routes = List.of(
                new MalformedInputRoute("fixed-width byte", TrinoRegexp.compile(utf8("\\d{3}-\\d{2}")), "123-45é", regexp -> regexp instanceof TrinoRegexp.FixedWidthByteTrinoRegexp),
                new MalformedInputRoute("character class", TrinoRegexp.compile(utf8("\\p{L}+")), "aé 中", regexp -> regexp.re2().hasCharacterClassSpan()),
                new MalformedInputRoute("inner literal first", TrinoRegexp.compile(utf8("([^ @]+)@([^ @]+)")), "é@b c@中", regexp -> regexp.re2().findsInnerLiteralFirstForDiagnostics()),
                new MalformedInputRoute("ordered literals", TrinoRegexp.compile(utf8("first(?s:.*)second")), "firsté\nsecond", TrinoRegexp::usesOrderedLiteralMatcherForDiagnostics),
                new MalformedInputRoute("dot-star literal", TrinoRegexp.compile(utf8(".*ab.*")), "éab\nab", TrinoRegexp::usesDotStarLiteralSpanMatcherForDiagnostics),
                new MalformedInputRoute("literal alternation", TrinoRegexp.compile(utf8("WARN|é中")), "WARN é中", regexp -> regexp.literalAlternationSpanMatcher() != null),
                new MalformedInputRoute("folded literal alternation", TrinoRegexp.compile(utf8("[Xx]ylophone|[Zz]ephyr")), "Xylophone ézephyr", regexp -> (regexp.literalAlternationSpanMatcher() instanceof LiteralAlternationSpanMatcher.FoldedMatcher) == VectorSupport.isAvailable()),
                new MalformedInputRoute("literal set", TrinoRegexp.compile(utf8(LITERAL_SET)), "WARN éERROR", TrinoRegexp::usesLiteralSetMatcherForDiagnostics),
                new MalformedInputRoute("exact literal", TrinoRegexp.compile(utf8("é中")), "aé中b", regexp -> regexp.re2().hasExactLiteralSpan()),
                new MalformedInputRoute("begin line", TrinoRegexp.compile(utf8("(?m)^")), "é\nb", TrinoRegexp::usesTrinoBeginLineCountForDiagnostics),
                new MalformedInputRoute("scan plan", TrinoRegexp.compile(utf8("https?://([^/]+)/")), "http://hé/", regexp -> regexp.re2().usesScanPlanForDiagnostics()),
                new MalformedInputRoute("start-anchored scan plan", TrinoRegexp.compile(utf8("^x([é中]+)/.*$")), "xé中/é", regexp -> regexp.re2().startAnchoredScanPlan() != null),
                new MalformedInputRoute("generated class", TrinoRegexp.compile(utf8("https?://([^/]+)/"), generating), "http://hé/", TrinoRegexp::usesGeneratedBytecode),
                new MalformedInputRoute("general engine", TrinoRegexp.compile(utf8("(é|中)+x")), "é中x", regexp -> regexp.getClass() == TrinoRegexp.class && !regexp.re2().usesScanPlanForDiagnostics()));
        // Every non-ASCII byte alone, then overlong forms, an encoded surrogate, and forms above
        // U+10FFFF.
        List<byte[]> malformedSequences = new ArrayList<>();
        for (int value = 0x80; value <= 0xFF; value++) {
            malformedSequences.add(new byte[] {(byte) value});
        }
        malformedSequences.addAll(List.of(
                bytes(0xC0, 0xAF),
                bytes(0xE0, 0x80, 0xAF),
                bytes(0xF0, 0x80, 0x80, 0xAF),
                bytes(0xED, 0xA0, 0x80),
                bytes(0xF4, 0x90, 0x80, 0x80),
                bytes(0xF7, 0xBF, 0xBF, 0xBF)));
        for (MalformedInputRoute route : routes) {
            String description = route.name() + " " + route.regexp().pattern().toStringUtf8();
            assertThat(route.route().test(route.regexp())).as(description).isTrue();
            byte[] sample = utf8(route.sample()).getBytes();
            List<Slice> sources = new ArrayList<>();
            for (byte[] malformed : malformedSequences) {
                for (int offset = 0; offset <= sample.length; offset++) {
                    sources.add(inserted(sample, offset, malformed));
                }
            }
            Prog program = plainEngineProgram(route.regexp().pattern());
            int groupCount = route.regexp().capturingGroupCount();
            TestingTrinoJoni.verifyOperations(description, route.regexp(), source -> plainEngineMatches(program, groupCount, source), sources);
        }
    }

    @Test
    public void testForwardOnlyCountEligibility()
    {
        TrinoCompiledPattern delimiter = TrinoRegexp.compile(utf8(",")).re2();
        assertThat(delimiter.countMatches(utf8("a,b,,c"))).isEqualTo(3);

        TrinoCompiledPattern anchored = TrinoRegexp.compile(utf8("^a")).re2();
        assertThat(anchored.countMatches(utf8("aa"))).isEqualTo(1);

        TrinoCompiledPattern nullable = TrinoRegexp.compile(utf8("x*")).re2();
        assertThat(nullable.countMatches(utf8("xxx"))).isEqualTo(-1);
    }

    @Test
    public void testTrinoBeginLineCountUsesDfa()
    {
        TrinoCompiledPattern pattern = TrinoRegexp.compile(utf8("(?m)^[a-z]+")).re2();
        Prog program = pattern.forwardProgramForDiagnostics();
        Slice input = utf8("one\ntwo\n");

        assertThat(program.hasTextDependentAssertions()).isTrue();
        assertThat(program.hasDfaUnsupportedAssertions()).isFalse();
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNull();

        assertThat(pattern.countMatches(input)).isEqualTo(2);
        assertThat(program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNotNull();
    }

    @Test
    public void testTrinoBeginLineCountPlan()
    {
        TrinoRegexp pattern = TrinoRegexp.compile(utf8("(?m)^"));
        assertThat(pattern.usesTrinoBeginLineCountForDiagnostics()).isTrue();
        assertThat(TrinoRegexp.compile(utf8("(?m)^a")).usesTrinoBeginLineCountForDiagnostics()).isFalse();

        assertThat(pattern.count(utf8(""))).isEqualTo(1);
        assertThat(pattern.count(utf8("\n"))).isEqualTo(1);
        assertThat(pattern.count(utf8("a\n"))).isEqualTo(1);
        assertThat(pattern.count(utf8("a\nb"))).isEqualTo(2);
        assertThat(pattern.count(utf8("a\n\n"))).isEqualTo(2);

        byte[] bytes = utf8("xxa\nbxx").getBytes();
        assertThat(pattern.count(Slices.wrappedBuffer(bytes, 2, 3))).isEqualTo(2);
    }

    @Test
    public void testDenseOperationsSwitchToMatchStartSet()
    {
        // Each line start is an empty match, and the one before an accented line advances by a
        // whole code point. The source starts inside its byte array.
        byte[] text = "ab cd\n\u00e9\u00e9 ef\n".repeat(16 * 1024 / 14).getBytes(UTF_8);
        byte[] padded = new byte[text.length + 6];
        System.arraycopy(text, 0, padded, 3, text.length);
        assertDenseOperationsSwitch("(?m)^|[a-z]+", Slices.wrappedBuffer(padded, 3, text.length), 1);
        // Without assertions, `bc` starts a byte after each `abc`, which a start marked a byte
        // late would extract in its place. A DFA count counts these matches without a find loop.
        assertDenseOperationsSwitch("[^ ]bc|bc", utf8("abc ".repeat(4096)), 0);
    }

    // Checks that a count, which runs `countPasses` reverse passes, and an extract-all, split,
    // and replacement, which each switch to a match start set and so run one, of `pattern` over
    // `source` return what the generic matcher's finds give.
    private static void assertDenseOperationsSwitch(String pattern, Slice source, long countPasses)
    {
        TrinoRegexp regexp = TrinoRegexp.compile(utf8(pattern));
        RegexpMatcher generic = regexp.re2().genericGroupZeroMatcherForDiagnostics(source);
        List<Slice> groups = new ArrayList<>();
        List<Slice> parts = new ArrayList<>();
        DynamicSliceOutput replaced = new DynamicSliceOutput(source.length());
        int previousEnd = 0;
        while (generic.find()) {
            groups.add(generic.group());
            parts.add(source.slice(previousEnd, generic.start() - previousEnd));
            replaced.writeBytes(source, previousEnd, generic.start() - previousEnd);
            replaced.writeByte('_');
            previousEnd = generic.end();
        }
        parts.add(source.slice(previousEnd, source.length() - previousEnd));
        replaced.writeBytes(source, previousEnd, source.length() - previousEnd);

        assertThat(regexp.count(source)).isEqualTo(groups.size());
        assertThat(TestRegexpMatcher.matchStartSetPasses(regexp.re2())).isEqualTo(countPasses);
        assertThat(regexp.extractAll(source)).containsExactlyElementsOf(groups);
        assertThat(regexp.split(source)).containsExactlyElementsOf(parts);
        assertThat(regexp.replace(source, utf8("_"))).isEqualTo(replaced.slice());
        assertThat(TestRegexpMatcher.matchStartSetPasses(regexp.re2())).isEqualTo(countPasses + 3);
    }

    @Test
    public void testCallbackReplaceReleasesStartSetOnEveryExit()
    {
        // A callback that ends the replacement after the switch, by returning null or throwing,
        // leaves no start set charged.
        TrinoRegexp regexp = TrinoRegexp.compile(utf8("(?m)^|[a-z]+"));
        Slice source = utf8("ab cd\n".repeat(3000));
        for (boolean throwing : new boolean[] {false, true}) {
            int[] calls = new int[1];
            Function<List<Slice>, Slice> replacement = _ -> {
                if (++calls[0] <= RegexpMatcher.MATCH_START_SET_SWITCH_FINDS) {
                    return utf8("_");
                }
                if (throwing) {
                    throw new IllegalStateException("stop");
                }
                return null;
            };
            if (throwing) {
                assertThatThrownBy(() -> regexp.replace(source, replacement)).hasMessage("stop");
            }
            else {
                assertThat(regexp.replace(source, replacement)).isNull();
            }
            Prog reverse = regexp.re2().reverseProgramIfComputedForDiagnostics();
            assertThat(reverse.cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH).matchStartSetReservationForDiagnostics()).isZero();
            assertThat(reverse.cachedDfaIfPresent(Dfa.DfaInstance.Kind.MANY_MATCH).matchStartSetPassCount()).isEqualTo(throwing ? 2 : 1);
        }
    }

    private static void assertSingleByteRepeatOperationsMatchGeneralMatcher(Slice pattern, Slice source)
    {
        TrinoRegexp regexp = TrinoRegexp.compile(pattern);
        RegexpMatcher matcher = regexp.re2().matcher(source);
        List<MatchBoundary> matches = new ArrayList<>();
        List<Slice> groups = new ArrayList<>();
        while (matcher.find()) {
            matches.add(new MatchBoundary(matcher.start(), matcher.end()));
            groups.add(matcher.group());
        }

        assertThat(regexp.count(source)).isEqualTo(matches.size());
        for (int occurrence = 0; occurrence < matches.size(); occurrence++) {
            assertThat(regexp.position(source, 1, occurrence + 1L))
                    .isEqualTo(SliceUtf8.countCodePoints(source, 0, matches.get(occurrence).start()) + 1L);
        }
        assertThat(regexp.position(source, 1, matches.size() + 1L)).isEqualTo(-1);

        int byteStart = SliceUtf8.offsetOfCodePoint(source, 1);
        RegexpMatcher offsetMatcher = regexp.re2().matcher(source);
        long expectedOffsetPosition = offsetMatcher.find(byteStart)
                ? SliceUtf8.countCodePoints(source, 0, offsetMatcher.start()) + 1L
                : -1;
        assertThat(regexp.position(source, 2, 1)).isEqualTo(expectedOffsetPosition);
        assertThat(regexp.extractAll(source)).containsExactlyElementsOf(groups);

        List<Slice> expectedParts = new ArrayList<>();
        DynamicSliceOutput expectedReplacement = new DynamicSliceOutput(source.length() + matches.size());
        int previousEnd = 0;
        for (MatchBoundary match : matches) {
            expectedParts.add(source.slice(previousEnd, match.start() - previousEnd));
            expectedReplacement.writeBytes(source, previousEnd, match.start() - previousEnd);
            expectedReplacement.writeByte('_');
            previousEnd = match.end();
        }
        expectedParts.add(source.slice(previousEnd, source.length() - previousEnd));
        expectedReplacement.writeBytes(source, previousEnd, source.length() - previousEnd);

        assertThat(regexp.split(source)).containsExactlyElementsOf(expectedParts);
        assertThat(regexp.replace(source, utf8("_"))).isEqualTo(expectedReplacement.slice());
        assertThat(regexp.replace(source, _ -> utf8("_"))).isEqualTo(expectedReplacement.slice());
    }

    private static List<FunctionCase> functionCases()
    {
        return TsvTestData.load(FUNCTION_CASES, 5, 109).stream()
                .map(row -> new FunctionCase(
                        Operation.valueOf(row.field(0)),
                        row.field(1),
                        row.field(2),
                        row.field(3),
                        row.field(4)))
                .toList();
    }

    private static List<String> expectedList(String value)
    {
        return Stream.of(value.split("\\|", -1))
                .map(TestTrinoRegexpFunctions::decodeNullable)
                .toList();
    }

    private static List<String> strings(List<Slice> values)
    {
        return values.stream()
                .map(TestTrinoRegexpFunctions::string)
                .toList();
    }

    private static String string(Slice value)
    {
        return value == null ? null : value.toStringUtf8();
    }

    private static String decodeNullable(String value)
    {
        return value.equals("<null>") ? null : decode(value);
    }

    private static String decode(String value)
    {
        if (value.equals("<empty>")) {
            return "";
        }
        return value.replace("<newline>", "\n");
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }

    private static byte[] bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }

    /// Returns `sample` with `malformed` inserted at `offset`, as a Slice with a nonzero offset.
    private static Slice inserted(byte[] sample, int offset, byte[] malformed)
    {
        DynamicSliceOutput output = new DynamicSliceOutput(sample.length + malformed.length + 2);
        output.writeByte('!');
        output.writeBytes(sample, 0, offset);
        output.writeBytes(malformed);
        output.writeBytes(sample, offset, sample.length - offset);
        output.writeByte('!');
        Slice written = output.slice();
        return written.slice(1, written.length() - 2);
    }

    /// Compiles the whole of Trino `pattern` for the plain engine, with no route of its own.
    private static Prog plainEngineProgram(Slice pattern)
    {
        ParseResult parsed = TrinoRegexpParser.parse(pattern, Regexp.LIKE_PERL);
        Regexp simplified = Simplifier.simplify(parsed.regexp(), parsed.caseFolding(), Compiler.Dialect.TRINO, 64 << 20);
        return Compiler.compileNormalized(simplified, false, 64 << 20, Compiler.Dialect.TRINO, parsed.caseFolding());
    }

    /// Returns every non-overlapping match of `program`'s NFA in `source`, with an empty match
    /// advancing by one character as a matcher does.
    private static List<int[]> plainEngineMatches(Prog program, int groupCount, Slice source)
    {
        List<int[]> matches = new ArrayList<>();
        int next = 0;
        while (next <= source.length()) {
            int[] match = new int[2 * (groupCount + 1)];
            if (!Nfa.search(program, source, next, source.length(), false, Prog.MatchKind.FIRST_MATCH, match)) {
                break;
            }
            // The NFA reports offsets from the search start.
            for (int index = 0; index < match.length; index++) {
                if (match[index] >= 0) {
                    match[index] += next;
                }
            }
            matches.add(match);
            next = match[1];
            if (match[0] == match[1]) {
                next += next < source.length() ? SliceUtf8.lengthOfCodePointSafe(source, next) : 1;
            }
        }
        return matches;
    }

    private enum Operation
    {
        CONTAINS,
        COUNT,
        POSITION,
        EXTRACT,
        EXTRACT_ALL,
        SPLIT,
        REPLACE,
    }

    private record FunctionCase(Operation operation, String pattern, String source, String argument, String expected) {}

    private record MatchBoundary(int start, int end) {}

    private record ReplacementRoute(String expression, String source) {}

    private record DirectRoute(String pattern, String source, long count, long secondPosition, String first, List<String> all, List<String> split, String replaced) {}

    private record MalformedInputRoute(String name, TrinoRegexp regexp, String sample, Predicate<TrinoRegexp> route) {}

    /// A batch that appends its results to `sliceOutput`.
    private interface SliceBatch
    {
        boolean run(DynamicSliceOutput sliceOutput, int[] outputOffsets, long[] outputValid);
    }

    /// A batch method over a column and a selection, a range from `first` when `positions` is
    /// null, that writes to `outputs`.
    private interface BatchCall
    {
        void run(TrinoRegexp regexp, Slice values, int[] offsets, long[] valid, int base, int[] positions, int first, int count, Outputs outputs);
    }

    /// Outputs with room for four results, holding values that a batch over the rows of
    /// [#testBatchArgumentChecks()] would change.
    private record Outputs(int[] selected, long[] matches, long[] counts, DynamicSliceOutput sliceOutput, int[] outputOffsets, long[] outputValid)
    {
        Outputs()
        {
            this(new int[] {-9, -9, -9, -9}, new long[] {0b1010}, new long[] {-9, -9, -9, -9}, new DynamicSliceOutput(4), new int[] {-9, -9, -9, -9, -9}, new long[] {-16});
        }

        void assertUntouched(String description)
        {
            assertThat(selected).as(description).containsOnly(-9);
            assertThat(matches).as(description).containsExactly(0b1010);
            assertThat(counts).as(description).containsOnly(-9);
            assertThat(sliceOutput.size()).as(description).isZero();
            assertThat(outputOffsets).as(description).containsOnly(-9);
            assertThat(outputValid).as(description).containsExactly(-16);
        }
    }
}
