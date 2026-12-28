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

import io.airlift.regulator.CompiledPattern.Shape;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.LongFunction;

import static io.airlift.regulator.CompiledPattern.Anchor.ANCHOR_BOTH;
import static io.airlift.regulator.CompiledPattern.Anchor.ANCHOR_START;
import static io.airlift.regulator.CompiledPattern.Anchor.UNANCHORED;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.CONTAINS;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.ENDS_WITH;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.EQUALS;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.GENERAL;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.LITERAL_SEARCH;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.NULLABLE_START;
import static io.airlift.regulator.CompiledPattern.BooleanPlanKind.STARTS_WITH;
import static io.airlift.regulator.CompiledPattern.Shape.BYTE_TABLE;
import static io.airlift.regulator.CompiledPattern.Shape.CLASS_RUN;
import static io.airlift.regulator.CompiledPattern.Shape.ENGINE;
import static io.airlift.regulator.CompiledPattern.Shape.EXACT_LITERAL;
import static io.airlift.regulator.CompiledPattern.Shape.FIXED_WIDTH;
import static io.airlift.regulator.CompiledPattern.Shape.LITERAL_ALTERNATION;
import static io.airlift.regulator.CompiledPattern.Shape.LITERAL_KERNEL;
import static io.airlift.regulator.CompiledPattern.Shape.SCAN_PLAN;
import static io.airlift.regulator.TestingPatternShapes.assertNoProgramSearch;
import static io.airlift.regulator.TestingPatternShapes.compileAtSmallestDfaBudget;
import static io.airlift.regulator.TestingPatternShapes.rowsAroundMinimumSearchWindow;
import static io.airlift.regulator.TestingPatternShapes.shape;
import static io.airlift.slice.SizeOf.instanceSize;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;

/// Boolean plans and pattern shapes: which plan and shape each pattern takes, and that every
/// boolean answer agrees with the general engine.
public class TestBooleanPlans
{
    @Test
    public void testInstanceLayout()
    {
        // The shape class fixes the full-Slice routes, while the base pattern keeps a few
        // per-pattern ordinary-engine flags and its required bytes, and the RE2 pattern the
        // inputs of its compile and their hash, which decide equality. The scan-plan shape adds
        // its count, short-match, and literal find facts, which fit in the padding the base
        // pattern's flags leave.
        assertThat(instanceSize(Re2.class)).isEqualTo(128);
        assertThat(instanceSize(Re2.ScanPlanRe2.class)).isEqualTo(128);
    }

    @Test
    public void testPlanSelection()
    {
        assertPlans("foo", LITERAL_SEARCH, STARTS_WITH, EQUALS);
        assertPlans("foo{1}", LITERAL_SEARCH, STARTS_WITH, EQUALS);
        assertPlans("(foo)", LITERAL_SEARCH, STARTS_WITH, EQUALS);
        assertPlans("^foo", STARTS_WITH, STARTS_WITH, EQUALS);
        assertPlans("foo$", ENDS_WITH, EQUALS, EQUALS);
        assertPlans("^foo$", EQUALS, EQUALS, EQUALS);

        assertPlans("(?s:.*foo.*)", CONTAINS, GENERAL, GENERAL);
        assertPlans("(?s:.*?foo.*?)", CONTAINS, GENERAL, GENERAL);
        assertPlans(".*foo.*", CONTAINS, GENERAL, GENERAL);
        assertPlans(".*?foo.*?", CONTAINS, GENERAL, GENERAL);
        assertPlans(".*(foo).*", CONTAINS, GENERAL, GENERAL);
        assertPlans(".*foo", CONTAINS, GENERAL, GENERAL);
        assertPlans("foo.*", CONTAINS, STARTS_WITH, GENERAL);
        assertPlans("^foo(?s:.*)$", GENERAL, GENERAL, GENERAL);
        assertPlans("(?s:.*)foo$", GENERAL, GENERAL, GENERAL);
        assertPlans("^foo\\C*$", GENERAL, STARTS_WITH, STARTS_WITH);

        assertPlans("foo.*", Re2.Options.defaults().setLiteral(true), LITERAL_SEARCH, STARTS_WITH, EQUALS);
        assertPlans("foo", Re2.Options.posix(), LITERAL_SEARCH, STARTS_WITH, EQUALS);
        assertPlans(
                "^foo.*$",
                Re2.Options.defaults().setDotMatchesNewline(true),
                GENERAL,
                GENERAL,
                GENERAL);
        assertPlans("^foo.*$", Re2.Options.defaults().setNeverNewline(true), GENERAL, GENERAL, GENERAL);
        assertPlans("(?m:^foo$)", Re2.Options.defaults().setOneLine(false), GENERAL, GENERAL, GENERAL);

        Re2 latin1Prefix = Re2.compile(Slices.utf8Slice("^foo(?s:.*)$"), Re2.Options.latin1());
        assertThat(latin1Prefix.matchesPlanForDiagnostics()).isEqualTo(STARTS_WITH);
        Re2 latin1Suffix = Re2.compile(Slices.utf8Slice("(?s:.*)foo$"), Re2.Options.latin1());
        assertThat(latin1Suffix.matchesPlanForDiagnostics()).isEqualTo(ENDS_WITH);
    }

    @Test
    public void testShapeSelection()
    {
        // Each row lists the shape the pattern takes in RE2, Java, Rust, and Trino, where no
        // Trino shape means Trino answers a literal alternation without a compiled pattern. Each
        // shape class declares the overrides its shape promises.
        record ShapeRow(String pattern, Shape re2, Shape java, Shape rust, Shape trino) {}

        for (ShapeRow row : List.of(
                new ShapeRow("(?i:foo)", ENGINE, ENGINE, ENGINE, ENGINE),
                new ShapeRow("literal", EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL),
                new ShapeRow("(foo)", EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL),
                new ShapeRow("foo{1}", EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL, EXACT_LITERAL),
                new ShapeRow("^GET /", LITERAL_KERNEL, LITERAL_KERNEL, LITERAL_KERNEL, LITERAL_KERNEL),
                // A Java `$` matches before any final line terminator, so no literal kernel serves it.
                new ShapeRow("^foo$", LITERAL_KERNEL, ENGINE, LITERAL_KERNEL, LITERAL_KERNEL),
                new ShapeRow("(?s).*timeout.*", LITERAL_KERNEL, LITERAL_KERNEL, LITERAL_KERNEL, LITERAL_KERNEL),
                new ShapeRow("ERROR|WARN|FATAL", LITERAL_ALTERNATION, LITERAL_ALTERNATION, LITERAL_ALTERNATION, null),
                new ShapeRow("[a-z]{8}-[0-9]{4}", FIXED_WIDTH, FIXED_WIDTH, FIXED_WIDTH, FIXED_WIDTH),
                new ShapeRow("\\p{L}+", CLASS_RUN, CLASS_RUN, CLASS_RUN, CLASS_RUN),
                new ShapeRow("[,;]", BYTE_TABLE, BYTE_TABLE, BYTE_TABLE, BYTE_TABLE),
                new ShapeRow("https?://([^/]+)/", SCAN_PLAN, SCAN_PLAN, SCAN_PLAN, SCAN_PLAN),
                // Patterns more than one shape could serve.
                // A Rust `\s` is Unicode, so it is no byte run.
                new ShapeRow("\\s+", BYTE_TABLE, BYTE_TABLE, ENGINE, BYTE_TABLE),
                // A literal led plan keeps literal kernels for find and lookingAt; its other
                // operations run the plan.
                new ShapeRow("(?s)abc(.*)", SCAN_PLAN, SCAN_PLAN, SCAN_PLAN, SCAN_PLAN),
                new ShapeRow("abc|def", LITERAL_ALTERNATION, LITERAL_ALTERNATION, LITERAL_ALTERNATION, null),
                // Patterns that can match empty, which only the engine shape accepts.
                new ShapeRow("", ENGINE, ENGINE, ENGINE, ENGINE),
                new ShapeRow("[,;]*", ENGINE, ENGINE, ENGINE, ENGINE),
                new ShapeRow("(?:foo)?", ENGINE, ENGINE, ENGINE, ENGINE),
                new ShapeRow(".*$", ENGINE, ENGINE, ENGINE, ENGINE))) {
            Slice pattern = utf8(row.pattern());
            assertShape(Re2.compile(pattern), row.re2(), "RE2: " + row.pattern());
            assertShape(JavaRegexp.compile(pattern), row.java(), "Java: " + row.pattern());
            assertShape(RustRegexp.compile(pattern), row.rust(), "Rust: " + row.pattern());
            TrinoCompiledPattern trino = TrinoRegexp.compile(pattern).re2();
            if (row.trino() == null) {
                assertThat(trino).as("Trino: %s", row.pattern()).isNull();
            }
            else {
                assertShape(trino, row.trino(), "Trino: " + row.pattern());
            }
        }
    }

    @Test
    public void testRejectedPlans()
    {
        assertPlans("", LITERAL_SEARCH, GENERAL, GENERAL);
        assertPlans("a*", NULLABLE_START, GENERAL, GENERAL);
        assertPlans("(?i:foo)", GENERAL, GENERAL, GENERAL);
        assertPlans("foo.*bar", GENERAL, GENERAL, GENERAL);
        assertPlans("foo.bar", GENERAL, GENERAL, GENERAL);
        assertPlans("foo.", GENERAL, GENERAL, GENERAL);
        assertPlans("foo[0-9]", GENERAL, GENERAL, GENERAL);
        assertPlans("foo(?s:.*)bar", GENERAL, GENERAL, GENERAL);
        assertPlans("(?m:^foo$)", GENERAL, GENERAL, GENERAL);
        assertPlans("\\bfoo\\b", GENERAL, GENERAL, GENERAL);
    }

    @Test
    public void testContainedLiteralUsesLiteralSearch()
    {
        // Every language finds a contained literal of two or more bytes with the literal search
        // and a one-byte literal with Slice.indexOf. In a run of the literal's first byte,
        // Slice.indexOf would compare half of the long literal at every position; the search
        // continues with KMP once its failed candidates pass the comparison budget. Here each
        // candidate compares 33 bytes and covers one, so the second passes the budget.
        String half = "a".repeat(LiteralSearchKernel.CANDIDATE_COMPARISON_BUDGET / 2);
        String literal = half + "b" + half;
        Slice input = utf8(half.repeat(64) + literal);
        for (String contained : List.of("b", "ab", literal)) {
            Slice pattern = utf8("(?s:.*" + contained + ".*)");
            for (CompiledPattern compiledPattern : List.of(Re2.compile(pattern), JavaRegexp.compile(pattern), RustRegexp.compile(pattern))) {
                assertThat(compiledPattern.findPlanForDiagnostics()).isEqualTo(CONTAINS);
                assertThat(compiledPattern.literalSearchForDiagnostics() != null).isEqualTo(contained.length() >= 2);
                if (contained.equals(literal)) {
                    assertThat(compiledPattern.literalSearchForDiagnostics().kmpHandoffOffsetForDiagnostics(input, 0, input.length())).isEqualTo(2);
                }
                assertThat(compiledPattern.find(input)).isTrue();
                assertNoProgramSearch(compiledPattern, compiledPattern.getClass().getSimpleName() + " " + contained);
            }
        }

        // The search yields to the forward DFAs: at the least budget at which a DFA initializes,
        // the search's reservation would leave it too little, so the search is left out. A
        // literal longer than the comparison budget had the search in release 2.0, which reserved
        // it whenever it fit, and keeps it.
        for (String contained : List.of("ab", literal)) {
            Slice pattern = utf8("(?s:.*" + contained + ".*)");
            List<LongFunction<CompiledPattern>> compilers = List.of(
                    maxMemory -> Re2.compile(pattern, Re2.Options.defaults().setMaxMemory(maxMemory)),
                    maxMemory -> JavaRegexp.compile(pattern, JavaRegexp.Options.defaults().setMaxMemory(maxMemory)),
                    maxMemory -> RustRegexp.compile(pattern, RustRegexp.Options.defaults().setMaxMemory(maxMemory)));
            for (LongFunction<CompiledPattern> compiler : compilers) {
                for (Dfa.DfaInstance.Kind kind : List.of(Dfa.DfaInstance.Kind.FIRST_MATCH, Dfa.DfaInstance.Kind.LONGEST_MATCH)) {
                    CompiledPattern compiledPattern = compileAtSmallestDfaBudget(compiler, kind);
                    String label = compiledPattern.getClass().getSimpleName() + " " + contained + " " + kind;
                    assertThat(compiledPattern.literalSearchForDiagnostics() != null).as(label).isEqualTo(contained.length() > LiteralSearchKernel.CANDIDATE_COMPARISON_BUDGET);
                    assertThat(compiledPattern.find(input)).as(label).isTrue();
                }
            }
        }
    }

    @Test
    public void testContainedLiteralSearchWindowBoundary()
    {
        String half = "a".repeat(LiteralSearchKernel.CANDIDATE_COMPARISON_BUDGET / 2);
        String literal = half + "b" + half;

        // In every language, Trino included, a row of at least the search's minimum window takes
        // the search, and a shorter row Slice.indexOf. A literal longer than the comparison budget
        // fits only the longest row.
        for (String contained : List.of("literal", literal)) {
            Slice pattern = utf8("(?s:.*" + contained + ".*)");
            for (CompiledPattern compiledPattern : List.of(Re2.compile(pattern), JavaRegexp.compile(pattern), RustRegexp.compile(pattern), TrinoRegexp.compile(pattern).re2())) {
                assertThat(compiledPattern.findPlanForDiagnostics()).isEqualTo(CONTAINS);
                for (String row : rowsAroundMinimumSearchWindow(contained)) {
                    String label = "%s %s %s".formatted(compiledPattern.getClass().getSimpleName(), contained.length(), row);
                    long searches = LiteralSearchKernel.windowSearchCountForDiagnostics();
                    assertThat(compiledPattern.find(utf8(row))).as(label).isEqualTo(row.contains(contained));
                    assertThat(LiteralSearchKernel.windowSearchCountForDiagnostics() - searches).as(label).isEqualTo(row.length() >= LiteralSearchKernel.MINIMUM_SEARCH_WINDOW_BYTES ? 1 : 0);
                }
            }
        }
    }

    @Test
    public void testPlansAgreeWithGeneralEngine()
    {
        for (TestingBooleanPlanInputs.Workload workload : TestingBooleanPlanInputs.Workload.values()) {
            TestingBooleanPlanInputs.Input input = TestingBooleanPlanInputs.create(workload);
            assertThat(shape(input.literal())).as("%s", workload).isEqualTo(EXACT_LITERAL);
            assertThat(shape(input.contains())).as("%s", workload).isEqualTo(LITERAL_KERNEL);
            assertThat(shape(input.ordered())).as("%s", workload).isEqualTo(input.orderedShape());
            assertThat(input.literal().findPlanForDiagnostics()).isEqualTo(LITERAL_SEARCH);
            assertThat(input.literal().lookingAtPlanForDiagnostics()).isEqualTo(STARTS_WITH);
            assertThat(input.literal().matchesPlanForDiagnostics()).isEqualTo(EQUALS);
            assertThat(input.contains().findPlanForDiagnostics()).isEqualTo(CONTAINS);
            assertThat(input.prefix().matchesPlanForDiagnostics()).isEqualTo(GENERAL);
            assertThat(input.suffix().matchesPlanForDiagnostics()).isEqualTo(GENERAL);
            assertThat(input.unsupported().findPlanForDiagnostics()).isEqualTo(GENERAL);
            assertThat(input.unsupported().lookingAtPlanForDiagnostics()).isEqualTo(GENERAL);
            assertThat(input.unsupported().matchesPlanForDiagnostics()).isEqualTo(GENERAL);

            Slice literalSource = input.literalSource();
            Slice orderedSource = input.orderedSource();
            TestingBooleanPlanInputs.Expected expected = input.expected();
            assertSameAsGeneral(workload + " literal find", input.literal(), literalSource, UNANCHORED, expected.findLiteral());
            assertSameAsGeneral(workload + " contains find", input.contains(), literalSource, UNANCHORED, expected.findContains());
            assertSameAsGeneral(workload + " ordered find", input.ordered(), orderedSource, UNANCHORED, expected.findOrdered());
            assertSameAsGeneral(workload + " literal lookingAt", input.literal(), literalSource, ANCHOR_START, expected.lookingAtLiteral());
            assertSameAsGeneral(workload + " literal matches", input.literal(), literalSource, ANCHOR_BOTH, expected.matchesLiteral());
            assertSameAsGeneral(workload + " prefix matches", input.prefix(), literalSource, ANCHOR_BOTH, expected.matchesPrefix());
            assertSameAsGeneral(workload + " suffix matches", input.suffix(), literalSource, ANCHOR_BOTH, expected.matchesSuffix());
            for (CompiledPattern.Anchor anchor : CompiledPattern.Anchor.values()) {
                assertSameAsGeneral(workload + " unsupported " + anchor, input.unsupported(), literalSource, anchor, input.unsupported().matchInto(literalSource, anchor, null));
            }
        }
    }

    @Test
    public void testProtectedControlsAgreeWithGeneralEngine()
    {
        // Patterns kept off the boolean plans: captures, case folding, a nullable match, and
        // anchors for find; and for a complete match, a newline, malformed UTF-8 beside a
        // literal, and Latin-1 bytes beside one.
        assertSameAsGeneral("capture", Re2.compile(Slices.utf8Slice("(foo)")), Slices.utf8Slice("xxfooyy"), UNANCHORED, true);
        assertSameAsGeneral("capture contains", Re2.compile(Slices.utf8Slice(".*(foo).*")), Slices.utf8Slice("xxfooyy"), UNANCHORED, true);
        assertSameAsGeneral("folding", Re2.compile(Slices.utf8Slice("(?i:foo)")), Slices.utf8Slice("xxFOOyy"), UNANCHORED, true);
        assertSameAsGeneral("nullable", Re2.compile(Slices.utf8Slice("a*")), Slices.utf8Slice("zzz"), UNANCHORED, true);
        assertSameAsGeneral("anchor start", Re2.compile(Slices.utf8Slice("^foo")), Slices.utf8Slice("fooyy"), UNANCHORED, true);
        assertSameAsGeneral("anchor end", Re2.compile(Slices.utf8Slice("foo$")), Slices.utf8Slice("xxfoo"), UNANCHORED, true);
        assertSameAsGeneral("anchor both", Re2.compile(Slices.utf8Slice("^foo$")), Slices.utf8Slice("foo"), UNANCHORED, true);

        assertSameAsGeneral("newline", Re2.compile(Slices.utf8Slice("^foo.*$")), Slices.utf8Slice("foo\nbar"), ANCHOR_BOTH, false);
        assertSameAsGeneral("malformed UTF-8 prefix", Re2.compile(Slices.utf8Slice("(?s:.*)foo$")), Slices.wrappedBuffer(new byte[] {(byte) 0xFF, 'f', 'o', 'o'}), ANCHOR_BOTH, false);
        assertSameAsGeneral("malformed UTF-8 suffix", Re2.compile(Slices.utf8Slice("^foo(?s:.*)$")), Slices.wrappedBuffer(new byte[] {'f', 'o', 'o', (byte) 0xFF}), ANCHOR_BOTH, false);
        assertSameAsGeneral("Latin-1 prefix", Re2.compile(Slices.utf8Slice("(?s:.*)foo$"), Re2.Options.latin1()), Slices.wrappedBuffer(new byte[] {(byte) 0xE9, 'f', 'o', 'o'}), ANCHOR_BOTH, true);
        assertSameAsGeneral("Latin-1 suffix", Re2.compile(Slices.utf8Slice("^foo(?s:.*)$"), Re2.Options.latin1()), Slices.wrappedBuffer(new byte[] {'f', 'o', 'o', (byte) 0xE9}), ANCHOR_BOTH, true);
    }

    // The public operation for the anchor returns the expected answer, and so does the general
    // engine.
    private static void assertSameAsGeneral(String description, Re2 pattern, Slice source, CompiledPattern.Anchor anchor, boolean expected)
    {
        boolean actual = switch (anchor) {
            case UNANCHORED -> pattern.find(source);
            case ANCHOR_START -> pattern.lookingAt(source);
            case ANCHOR_BOTH -> pattern.matches(source);
        };
        assertThat(actual).as(description).isEqualTo(expected);
        assertThat(pattern.matchInto(source, anchor, null)).as(description + " on the general engine").isEqualTo(expected);
    }

    @Test
    public void testCaptureOperationsRemainOnGeneralEngine()
    {
        Re2 re2 = Re2.compile(utf8("(foo)"));
        assertThat(re2.findPlanForDiagnostics()).isEqualTo(LITERAL_SEARCH);

        int[] groups = new int[4];
        assertThat(re2.findInto(utf8("xxfooyy"), groups)).isTrue();
        assertThat(groups).containsExactly(2, 5, 2, 5);
        assertThat(re2.findResult(utf8("xxfooyy")).groupUtf8(1)).isEqualTo("foo");

        Re2 contains = Re2.compile(utf8("(.*)(foo)(.*)"));
        assertThat(contains.findPlanForDiagnostics()).isEqualTo(CONTAINS);
        assertThat(contains.findResult(utf8("xxfooyy")).groupUtf8(2)).isEqualTo("foo");
    }

    @Test
    public void testExactLiteralEligibility()
    {
        assertThat(exactLiteral("(💰)")).isEqualTo(utf8("💰"));
        assertThat(exactLiteral("(ab)(💰)")).isEqualTo(utf8("ab💰"));
        assertThat(exactLiteral("")).isEqualTo(Slices.EMPTY_SLICE);

        assertThat(exactLiteral("(?i)abc")).isNull();
        assertThat(exactLiteral("abc?")).isNull();
        assertThat(exactLiteral("^abc")).isNull();
        assertThat(exactLiteral("abc$")).isNull();
        assertThat(exactLiteral("a|b")).isNull();
    }

    @Test
    public void testExactLiteralPartialMatch()
    {
        Re2 pattern = compile("(ab)(💰)");
        assertThat(shape(pattern)).isEqualTo(EXACT_LITERAL);
        assertThat(pattern.find(utf8("xxab💰yy"))).isTrue();
        assertThat(pattern.find(utf8("xxabyy"))).isFalse();
        assertThat(compile("abc").find(utf8("xxaxcyy"))).isFalse();

        Slice backing = utf8("ignored-ab💰-ignored");
        Slice region = backing.slice(8, 6);
        assertThat(pattern.find(region)).isTrue();

        int[] groups = new int[6];
        assertThat(pattern.matchInto(region, CompiledPattern.Anchor.UNANCHORED, groups)).isTrue();
        assertThat(groups).containsExactly(0, 6, 0, 2, 2, 6);
    }

    @Test
    public void testLatin1ExactLiteralPartialMatch()
    {
        Slice expression = Slices.wrappedBuffer(new byte[] {'(', (byte) 0xE9, ')'});
        Re2 pattern = Re2.compile(expression, Re2.Options.latin1());
        assertThat(RegexpParser.parse(expression, Re2.Options.latin1().parseFlags()).regexp().exactLiteral()).isEqualTo(Slices.wrappedBuffer(new byte[] {(byte) 0xE9}));
        assertThat(pattern.find(Slices.wrappedBuffer(new byte[] {0, (byte) 0xE9, 1}))).isTrue();
        assertThat(pattern.find(Slices.wrappedBuffer(new byte[] {0, (byte) 0xE8, 1}))).isFalse();
    }

    @Test
    public void testEmptyAtStartPartialMatch()
    {
        Re2 pattern = compile("x*");
        assertThat(pattern.canReturnEmptyAtStartForBooleanMatch(utf8("aaa"), 0)).isTrue();
        assertThat(pattern.find(utf8("aaa"))).isTrue();

        assertThat(pattern.canReturnEmptyAtStartForBooleanMatch(utf8("xxx"), 0)).isFalse();
        assertThat(pattern.find(utf8("xxx"))).isTrue();

        Re2 captured = compile("(x*)");
        assertThat(captured.canReturnEmptyAtStartForBooleanMatch(utf8("aaa"), 0)).isTrue();
        assertThat(captured.find(utf8("aaa"))).isTrue();

        assertThat(compile("x*$").canReturnEmptyAtStartForBooleanMatch(utf8("aaa"), 0)).isFalse();
        assertThat(compile("\\b|x").canReturnEmptyAtStartForBooleanMatch(utf8("aaa"), 0)).isFalse();
    }

    @Test
    public void testBooleanResultsAgreeWithGeneralEngine()
    {
        assertParity("foo", utf8("xxfooyy"));
        assertParity("(foo)", utf8("xxfooyy"));
        assertParity("^foo", utf8("foobar"));
        assertParity("foo$", utf8("xxfoo"));
        assertParity("^foo$", utf8("foo"));
        assertParity("(?s:.*foo.*)", utf8("xx\nfoo\nyy"));
        assertParity(".*foo.*", utf8("xx\nfoo\nyy"));
        assertParity(".*foo.*", utf8("xx\nbar\nyy"));
        assertParity("foo.*", utf8("foo\nbar"));
        assertParity("^foo(?s:.*)$", utf8("foo\n💰"));
        assertParity("(?s:.*)foo$", utf8("💰\nfoo"));
        assertParity("^foo\\C*$", Slices.wrappedBuffer(new byte[] {'f', 'o', 'o', (byte) 0xFF}));

        byte[] malformedSuffix = {'f', 'o', 'o', (byte) 0xFF};
        assertParity("^foo(?s:.*)$", Slices.wrappedBuffer(malformedSuffix));
        assertThat(Re2.compile(utf8("^foo(?s:.*)$")).matches(Slices.wrappedBuffer(malformedSuffix))).isFalse();

        byte[] malformedPrefix = {(byte) 0xFF, 'f', 'o', 'o'};
        assertParity("(?s:.*)foo$", Slices.wrappedBuffer(malformedPrefix));
        assertThat(Re2.compile(utf8("(?s:.*)foo$")).matches(Slices.wrappedBuffer(malformedPrefix))).isFalse();

        byte[] malformedAroundLiteral = {(byte) 0xFF, 'f', 'o', 'o', (byte) 0xFF};
        assertParity("(?s:.*foo.*)", Slices.wrappedBuffer(malformedAroundLiteral));
        assertThat(Re2.compile(utf8("(?s:.*foo.*)")).find(Slices.wrappedBuffer(malformedAroundLiteral))).isTrue();
    }

    @Test
    public void testNonZeroSliceOffset()
    {
        Slice backing = utf8("ignored-foo\n💰-ignored");
        Slice input = backing.slice(8, 8);
        assertParity("^foo(?s:.*)$", input);
        assertThat(Re2.compile(utf8("^foo(?s:.*)$")).matches(input)).isTrue();
    }

    @Test
    public void testNormalizedSpellingsAndOptionsAgreeWithGeneralEngine()
    {
        List<PatternCase> patterns = List.of(
                new PatternCase(utf8("foo{1}"), Re2.Options.defaults()),
                new PatternCase(utf8("(?:foo){1,1}"), Re2.Options.defaults()),
                new PatternCase(utf8("(foo)"), Re2.Options.defaults()),
                new PatternCase(utf8("(?s:.*?foo.*?)"), Re2.Options.defaults()),
                new PatternCase(utf8(".*?foo.*?"), Re2.Options.defaults()),
                new PatternCase(utf8("^foo(?s:.*?)$"), Re2.Options.defaults()),
                new PatternCase(utf8("(?s:.*?)foo$"), Re2.Options.defaults()),
                new PatternCase(utf8("foo.*"), Re2.Options.defaults().setLiteral(true)),
                new PatternCase(utf8("^foo.*$"), Re2.Options.defaults().setDotMatchesNewline(true)),
                new PatternCase(utf8("^foo.*$"), Re2.Options.defaults().setNeverNewline(true)),
                new PatternCase(utf8("(?m:^foo$)"), Re2.Options.defaults().setOneLine(false)),
                new PatternCase(utf8("foo"), Re2.Options.defaults().setLongestMatch(true)),
                new PatternCase(utf8("foo"), Re2.Options.posix()),
                new PatternCase(utf8("foo"), Re2.Options.latin1()),
                new PatternCase(Slices.wrappedBuffer(new byte[] {(byte) 0xE9}), Re2.Options.latin1()));

        Slice offsetInput = utf8("ignored-xxfoo\n💰-ignored").slice(8, 12);
        List<Slice> inputs = List.of(
                Slices.EMPTY_SLICE,
                utf8("foo"),
                utf8("xxfooyy"),
                utf8("foo\n💰"),
                utf8("💰\nfoo"),
                Slices.wrappedBuffer(new byte[] {(byte) 0xFF, 'f', 'o', 'o', (byte) 0xFF}),
                Slices.wrappedBuffer(new byte[] {(byte) 0xE9}),
                offsetInput);

        for (PatternCase pattern : patterns) {
            Re2 re2 = Re2.compile(pattern.pattern(), pattern.options());
            for (Slice input : inputs) {
                assertParity(re2, input);
            }
        }
    }

    @Test
    public void testOptionalDotGapsExhaustivelyAgreeWithGeneralEngine()
    {
        List<Re2> patterns = List.of(
                Re2.compile(utf8(".*foo.*")),
                Re2.compile(utf8(".*?foo.*?")),
                Re2.compile(utf8(".*foo")),
                Re2.compile(utf8("foo.*")));
        byte[] alphabet = {'f', 'o', 'x', '\n', (byte) 0xFF};

        int combinationCount = 1;
        for (int length = 0; length <= 5; length++) {
            for (int combination = 0; combination < combinationCount; combination++) {
                byte[] bytes = new byte[length];
                int value = combination;
                for (int position = 0; position < length; position++) {
                    bytes[position] = alphabet[value % alphabet.length];
                    value /= alphabet.length;
                }
                Slice input = Slices.wrappedBuffer(bytes);
                for (Re2 pattern : patterns) {
                    assertParity(pattern, input);
                }
            }
            combinationCount *= alphabet.length;
        }
    }

    /// Asserts that `pattern` has `expected` shape and that its class declares the overrides of
    /// that shape, which a lost override would otherwise leave to the shared engine routes.
    private static void assertShape(CompiledPattern pattern, Shape expected, String description)
    {
        assertThat(shape(pattern)).as(description).isEqualTo(expected);
        if (expected == ENGINE) {
            // The language class itself, whose routes every shape class shares.
            return;
        }
        Set<String> overrides = switch (expected) {
            case ENGINE -> throw new IllegalArgumentException("the engine shape has no shape class");
            // An exact literal runs its unanchored one-shot searches on its span search; Trino's
            // runs them on the engine, and its TrinoRegexp answers them on the span search itself.
            case EXACT_LITERAL -> pattern instanceof TrinoCompiledPattern ? Set.of("find", "countMatches", "matches", "lookingAt") : Set.of("find", "countMatches", "matches", "lookingAt", "matchInto");
            // A literal kernel counts a dot-star literal's spans and runs its unanchored one-shot
            // searches and program calls on the dot-star literal matcher; Trino counts them on its
            // own dot-star subtype, so its literal-kernel class counts and runs its searches and
            // program calls on the engine.
            case LITERAL_KERNEL -> pattern instanceof TrinoCompiledPattern ? Set.of("find", "matches", "lookingAt") : Set.of("find", "countMatches", "matches", "lookingAt", "matchInto", "matchInternal");
            case LITERAL_ALTERNATION, BYTE_TABLE -> Set.of("find", "countMatches");
            // A fixed-width pattern runs its unanchored one-shot searches on the matcher; Trino's
            // fixed-width class instead overrides the program hook for every pattern, which runs
            // the matcher where the pattern compiled no program.
            case FIXED_WIDTH -> pattern instanceof TrinoCompiledPattern ? Set.of("find", "countMatches", "matchInternal") : Set.of("find", "countMatches", "matchInto");
            case CLASS_RUN -> Set.of("find", "countMatches", "matchInternal");
            case SCAN_PLAN -> Set.of("find", "countMatches", "matches", "lookingAt", "matchInternal");
        };
        Set<String> routes = Set.of("find", "countMatches", "matches", "lookingAt");
        Set<String> declared = Arrays.stream(pattern.getClass().getDeclaredMethods())
                .filter(method -> (routes.contains(method.getName()) && Arrays.equals(method.getParameterTypes(), new Class<?>[] {Slice.class})) ||
                        (method.getName().equals("matchInto") && (method.getParameterCount() == 8 || method.getParameterCount() == 5)) ||
                        (method.getName().equals("matchInternal") && method.getParameterCount() == 9))
                .map(Method::getName)
                .collect(toSet());
        assertThat(declared).as(description).isEqualTo(overrides);
    }

    private static void assertPlans(
            String pattern,
            CompiledPattern.BooleanPlanKind find,
            CompiledPattern.BooleanPlanKind lookingAt,
            CompiledPattern.BooleanPlanKind matches)
    {
        assertPlans(pattern, Re2.Options.defaults(), find, lookingAt, matches);
    }

    private static void assertPlans(
            String pattern,
            Re2.Options options,
            CompiledPattern.BooleanPlanKind find,
            CompiledPattern.BooleanPlanKind lookingAt,
            CompiledPattern.BooleanPlanKind matches)
    {
        Re2 re2 = Re2.compile(utf8(pattern), options);
        assertThat(re2.findPlanForDiagnostics()).as("find: %s", pattern).isEqualTo(find);
        assertThat(re2.lookingAtPlanForDiagnostics()).as("lookingAt: %s", pattern).isEqualTo(lookingAt);
        assertThat(re2.matchesPlanForDiagnostics()).as("matches: %s", pattern).isEqualTo(matches);
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }

    private static Re2 compile(String pattern)
    {
        return Re2.compile(utf8(pattern));
    }

    // A compiled pattern keeps no parse tree, so eligibility is read from the parse.
    private static Slice exactLiteral(String pattern)
    {
        return RegexpParser.parse(utf8(pattern), Re2.Options.defaults().parseFlags()).regexp().exactLiteral();
    }

    private static void assertParity(String pattern, Slice input)
    {
        assertParity(Re2.compile(utf8(pattern)), input);
    }

    private static void assertParity(Re2 re2, Slice input)
    {
        String pattern = re2.pattern().toStringUtf8();
        assertThat(re2.find(input)).as("find: %s", pattern).isEqualTo(re2.matchInto(input, UNANCHORED, null));
        assertThat(re2.lookingAt(input)).as("lookingAt: %s", pattern).isEqualTo(re2.matchInto(input, ANCHOR_START, null));
        assertThat(re2.matches(input)).as("matches: %s", pattern).isEqualTo(re2.matchInto(input, ANCHOR_BOTH, null));
    }

    private record PatternCase(Slice pattern, Re2.Options options) {}
}
