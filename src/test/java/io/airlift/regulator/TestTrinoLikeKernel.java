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
import io.airlift.slice.Slice;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.airlift.regulator.LiteralSearchKernel.CANDIDATE_COMPARISON_BUDGET;
import static io.airlift.regulator.TestScanKernel.classfile;
import static io.airlift.regulator.TestScanKernel.invokedMethods;
import static io.airlift.regulator.TestingTrinoBatches.assertFilterBatch;
import static io.airlift.regulator.TestingTrinoBatches.assertMatchesBatch;
import static io.airlift.regulator.TestingTrinoBatches.column;
import static io.airlift.regulator.TestingTrinoBatches.selections;
import static io.airlift.regulator.TrinoLikeKernelGenerator.HUGE_METHOD_LIMIT;
import static io.airlift.regulator.TrinoLikePattern.AARCH64;
import static io.airlift.regulator.TrinoLikePattern.Plan.CONTAINS;
import static io.airlift.regulator.TrinoLikePattern.Plan.EMPTY;
import static io.airlift.regulator.TrinoLikePattern.Plan.ENDS_WITH;
import static io.airlift.regulator.TrinoLikePattern.Plan.EQUALS;
import static io.airlift.regulator.TrinoLikePattern.Plan.LITERAL_GAPS;
import static io.airlift.regulator.TrinoLikePattern.Plan.ORDERED_LITERALS;
import static io.airlift.regulator.TrinoLikePattern.Plan.STARTS_WITH;
import static io.airlift.regulator.TrinoLikePattern.Plan.TRINO_WILDCARD;
import static io.airlift.slice.Slices.EMPTY_SLICE;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestTrinoLikeKernel
{
    private static final TrinoLikePattern.Options GENERATED = TrinoLikePattern.Options.defaults().setGenerateBytecode(true);
    // Every method of another class in this package that generated classes and their helpers
    // call. Generated code calls copies of the interpreter's helpers, because C2 compiles a
    // shared helper from the generated callers' profiles and the interpreter can then no longer
    // inline it. Methods outside this package belong to Slice or the JDK.
    private static final Set<String> GENERATED_CODE_CALLS = Set.of(
            "TrinoLikeKernelSupport.characterWidth",
            "TrinoLikeKernelSupport.findKmp",
            "TrinoLikeKernelSupport.matchingPrefixLength",
            "TrinoLikeKernelSupport.nonAsciiCodePoint",
            "TrinoLikeKernelSupport.readInt",
            "TrinoLikeKernelSupport.readLong",
            "TrinoLikeKernelSupport.readShort",
            "TrinoLikePattern$CompiledTrinoLikePattern.<init>");
    // Patterns of every plan, with the plan each compiles to, for testEveryPlanShape and
    // testFilterBatch.
    private static final List<Shape> PLAN_SHAPES = List.of(
            new Shape("", EMPTY),
            new Shape("%", CONTAINS),
            new Shape("a", EQUALS),
            new Shape("ab", EQUALS),
            new Shape("abc", EQUALS),
            new Shape("abcdefg", EQUALS),
            new Shape("abcdefgh", EQUALS),
            new Shape("abcdefghijklmnop", EQUALS),
            new Shape("abcdefghijklmnopq", EQUALS),
            new Shape("é😀", EQUALS),
            new Shape("ab%", STARTS_WITH),
            new Shape("abcdefghijk%", STARTS_WITH),
            new Shape("abcdefghijklmnopqrs%", STARTS_WITH),
            new Shape("%x", ENDS_WITH),
            new Shape("%xyzw", ENDS_WITH),
            new Shape("%abcdefghijklmnopqrs", ENDS_WITH),
            new Shape("%x%", CONTAINS),
            new Shape("%needle%", CONTAINS),
            new Shape("%abcdefghijklmnopqrs%", CONTAINS),
            new Shape("a%b%c", CONTAINS),
            new Shape("a%b", ORDERED_LITERALS),
            new Shape("%a%bc%x😀%", ORDERED_LITERALS),
            new Shape("ab%abcdefghijklmnopqrs%cd%", ORDERED_LITERALS),
            new Shape("%ab_c%", LITERAL_GAPS),
            new Shape("%ab__é_😀%", LITERAL_GAPS),
            new Shape("%ab_____cd%", LITERAL_GAPS),
            new Shape("%ab__________cd______é%", LITERAL_GAPS),
            new Shape("_", TRINO_WILDCARD),
            new Shape("____", TRINO_WILDCARD),
            new Shape("_____", TRINO_WILDCARD),
            new Shape("a_b", TRINO_WILDCARD),
            new Shape("%a%_b%", TRINO_WILDCARD),
            new Shape("_%é_😀%", TRINO_WILDCARD),
            new Shape("x%a_%b_c", TRINO_WILDCARD));
    private static final List<String> SYMBOLS = List.of("a", "b", "c", "x", "_", "%", "é", "€", "😀", "\u0000");
    private static final List<byte[]> MALFORMED_SEQUENCES = List.of(
            bytes(0xFF),
            bytes(0x80),
            bytes(0xC0, 0xAF),
            bytes(0xC2),
            bytes(0xE2, 0x82),
            bytes(0xED, 0xA0, 0x80),
            bytes(0xF0, 0x9F, 0x98));

    /// Patterns of every plan, with literals on either side of each inline comparison width, a
    /// literal longer than the inline comparisons, contained literals of one and of several bytes,
    /// gaps short enough to unroll and longer ones, and wildcards with and without non-ASCII code
    /// points. Each generated class declares its own `matches`, which gives the interpreted
    /// [TrinoLikePattern#matches(Slice)] result, and its own batch loops, and the same pattern
    /// compiled without the option keeps no generated code. In this package, the generated
    /// classes and the helpers they call invoke only [#GENERATED_CODE_CALLS]. Each runs with both
    /// emitter variants, and each search of a literal of two or more bytes verifies its candidates
    /// in a separate method and reads its broadcasts from fields only as on aarch64.
    @Test
    public void testEveryPlanShape()
            throws NoSuchMethodException
    {
        Set<String> invoked = new LinkedHashSet<>(invokedMethods(classfile(TrinoLikeKernelSupport.class)));
        List<Method> batchLoops = Arrays.stream(TrinoLikePattern.class.getDeclaredMethods())
                .filter(method -> method.getName().endsWith("Rows"))
                .toList();
        assertThat(batchLoops).extracting(Method::getName).containsExactlyInAnyOrder("filterRows", "matchesRows");
        String matchesRange = "matchesRange" + MethodType.methodType(boolean.class, byte[].class, int.class, int.class).toMethodDescriptorString();
        Random random = new Random(20261016);
        int splitSearches = 0;
        for (Shape shape : PLAN_SHAPES) {
            String pattern = shape.pattern();
            TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
            assertThat(interpreted.planForDiagnostics()).as(pattern).isEqualTo(shape.plan());
            assertThat(interpreted.usesGeneratedBytecode()).as(pattern).isFalse();

            List<Slice> sources = sources(random, pattern, 200);
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), options);
                assertThat(generated.usesGeneratedBytecode()).as(pattern).isTrue();
                assertThat(generated.pattern()).as(pattern).isEqualTo(utf8Slice(pattern));
                assertThat(generated.getClass().getMethod("matches", Slice.class).getDeclaringClass()).as(pattern).isEqualTo(generated.getClass());
                byte[] classfile = TrinoLikeKernelGenerator.classfileForDiagnostics(generated.kernelForDiagnostics(), aarch64);
                // The class overrides each batch loop with its own, whose only call on the class is
                // to its own matchesRange, so that call sees one class.
                ClassModel model = ClassFile.of().parse(classfile);
                for (Method batchLoop : batchLoops) {
                    MethodModel loop = method(model, batchLoop.getName());
                    assertThat(loop.methodTypeSymbol().descriptorString()).as(pattern).isEqualTo(MethodType.methodType(batchLoop.getReturnType(), batchLoop.getParameterTypes()).toMethodDescriptorString());
                    assertThat(code(loop)
                            .filter(InvokeInstruction.class::isInstance)
                            .map(InvokeInstruction.class::cast)
                            .filter(invoke -> invoke.owner().equals(model.thisClass()))
                            .map(invoke -> invoke.name().stringValue() + invoke.typeSymbol().descriptorString()))
                            .as("%s %s", pattern, batchLoop.getName())
                            .containsExactly(matchesRange);
                }
                invoked.addAll(invokedMethods(classfile));
                int patternSplitSearches = assertSplitSearches(pattern, classfile, generated.kernelForDiagnostics(), aarch64);
                splitSearches += patternSplitSearches;
                // The defined class declares broadcast fields exactly when the options ask for
                // aarch64 searches.
                Field[] fields = generated.getClass().getDeclaredFields();
                assertThat(Arrays.stream(fields).anyMatch(field -> field.getName().startsWith("broadcast")))
                        .as("%s aarch64=%s", pattern, aarch64)
                        .isEqualTo(aarch64 && patternSplitSearches > 0);
                verifySameMatches(pattern, generated, interpreted, sources);
            }
        }
        assertThat(splitSearches).isPositive();
        assertThat(invoked.stream().filter(method -> !method.startsWith("java.") && !method.startsWith("jdk.") && !method.startsWith("io.airlift.slice.")))
                .containsExactlyInAnyOrderElementsOf(GENERATED_CODE_CALLS);
    }

    @Test
    public void testShortLiteralSelection()
    {
        for (int length = 0; length <= 33; length++) {
            for (String pattern : new String[] {"a".repeat(length), "a".repeat(length) + "%", "%" + "a".repeat(length)}) {
                assertThat(TrinoLikePattern.compile(utf8Slice(pattern)).usesShortLiteralForDiagnostics())
                        .as("pattern %s", pattern)
                        .isEqualTo(length > 0 && length <= 16);
            }
        }
        assertThat(TrinoLikePattern.compile(utf8Slice("%needle%")).usesShortLiteralForDiagnostics()).isFalse();
        assertThat(TrinoLikePattern.compile(utf8Slice("π😀")).usesShortLiteralForDiagnostics()).isTrue();
        assertThat(TrinoLikePattern.compile(utf8Slice("a!_b%"), TrinoLikePattern.Options.defaults().setEscape('!')).usesShortLiteralForDiagnostics()).isTrue();
    }

    @Test
    public void testLiteralLikeBoundaries()
    {
        // Trino LIKE's literal prefix/suffix checks compare bytes, including malformed input.
        for (int length = 1; length <= 33; length++) {
            for (String value : new String[] {"a".repeat(length), "π" + "a".repeat(length), "😀" + "a".repeat(length)}) {
                for (int shape = 0; shape < 3; shape++) {
                    String pattern = (shape == 2 ? "%" : "") + value + (shape == 1 ? "%" : "");
                    TrinoLikePattern compiled = TrinoLikePattern.compile(offsetSlice(pattern));
                    Slice literal = utf8Slice(value);
                    assertThat(compiled.matches(literal.slice(0, literal.length() - 1))).isFalse();
                    for (int padding : new int[] {0, 1, 7, 16}) {
                        Slice input = offsetSlice((shape == 2 ? "z".repeat(padding) : "") + value + (shape == 1 ? "z".repeat(padding) : ""));
                        assertThat(compiled.matches(input)).isTrue();
                        int start = shape == 2 ? padding : 0;
                        for (int mismatch = 0; mismatch < literal.length(); mismatch++) {
                            byte original = input.getByte(start + mismatch);
                            input.setByte(start + mismatch, original ^ 0xFF);
                            assertThat(compiled.matches(input)).as("%s byte %s", pattern, mismatch).isFalse();
                            input.setByte(start + mismatch, original);
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testLiteralComparisons()
    {
        assertComparisons("1234567", "1234567", true);
        assertComparisons("1234567", "1234568", false);
        assertComparisons("12345678", "12345678", true);
        assertComparisons("12345678", "12345679", false);
        assertComparisons("π-value", "π-value", true);
        assertComparisons("π-value", "ρ-value", false);
    }

    @Test
    public void testContainsAndFind()
    {
        Slice input = offsetSlice("head-π-tail");
        Slice literal = utf8Slice("π");

        assertThat(LiteralMatchKernel.contains(input, literal)).isTrue();
        assertThat(LiteralMatchKernel.find(input, literal, 0)).isEqualTo(5);
        assertThat(LiteralMatchKernel.find(input, literal, 6)).isNegative();
        assertThat(LiteralMatchKernel.contains(input, utf8Slice("ρ"))).isFalse();
    }

    /// A generated pattern rejects a `null` input as the interpreter does.
    @Test
    public void testNullInput()
    {
        TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice("%a_b%"), GENERATED);
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        assertThatThrownBy(() -> generated.matches(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("input is null");
    }

    /// A batch selects exactly the rows that are not NULL and that
    /// [TrinoLikePattern#matches(Slice)] matches, or with `negated` does not match, and a value
    /// batch gives that result for each row, NULL for a NULL row, for every plan and for escaped
    /// literals, interpreted and with both generated emitter variants. The columns are laid out as
    /// Trino's `VariableWidthBlock` lays one out: a non-zero base into the offsets and validity
    /// bits, a values slice at a non-zero array offset, empty rows, NULL rows that keep bytes
    /// between their offsets, and rows split from one source, so that a literal spans the boundary
    /// between two rows. Each column runs as a range and as a list of positions, which may be out
    /// of order, repeat, or be empty, selecting to a separate output and in place, and writing
    /// values over random bits.
    @Test
    public void testFilterBatch()
    {
        record Case(String pattern, OptionalInt escape) {}

        List<Case> cases = new ArrayList<>();
        for (Shape shape : PLAN_SHAPES) {
            cases.add(new Case(shape.pattern(), OptionalInt.empty()));
        }
        cases.add(new Case("%a!%_b%", OptionalInt.of('!')));
        cases.add(new Case("x!_%", OptionalInt.of('!')));
        cases.add(new Case("%é#%#_é%", OptionalInt.of('#')));
        Random random = new Random(20261228);
        for (Case testCase : cases) {
            TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults();
            testCase.escape().ifPresent(options::setEscape);
            TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(testCase.pattern()), options);
            Map<String, TrinoLikePattern> compiles = new LinkedHashMap<>();
            compiles.put(testCase.pattern() + " interpreted", interpreted);
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(testCase.pattern()), options.setGenerateBytecode(true).setAarch64ForTesting(aarch64));
                assertThat(generated.usesGeneratedBytecode()).as(testCase.pattern()).isTrue();
                compiles.put(testCase.pattern() + " generated aarch64=" + aarch64, generated);
            }
            for (int columnIndex = 0; columnIndex < 4; columnIndex++) {
                Column column = column(random, sources(random, testCase.pattern(), testCase.escape(), 40));
                boolean[] matches = new boolean[column.rowCount()];
                for (int position = 0; position < column.rowCount(); position++) {
                    matches[position] = interpreted.matches(column.rowCopy(position));
                }
                List<Selection> selections = selections(random, column.rowCount());
                compiles.forEach((description, pattern) -> assertBatches(description, pattern, column, matches, selections, random));
            }
        }
    }

    /// A batch checks its arguments before it reads a row, except each listed position, which it
    /// checks as it reads it, and checks each row that is not NULL before it matches it, both
    /// interpreted and generated. A rejected call writes nothing, apart from the results before a
    /// listed position it rejects. A batch rejects an output that is the offsets or the validity
    /// bits, and value outputs that are one array.
    @Test
    public void testFilterBatchArgumentChecks()
    {
        Slice values = offsetSlice("abcb");
        int[] offsets = {0, 1, 2, 3, 4};
        int[] all = {0, 1, 2, 3};
        TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice("%b%"), GENERATED);
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        for (TrinoLikePattern pattern : List.of(TrinoLikePattern.compile(utf8Slice("%b%")), generated)) {
            String description = "generated=" + pattern.usesGeneratedBytecode();
            // Each output starts with the opposite of what the call writes. Validity bits that
            // are all set select as no validity bits do.
            int[] output = {-1, -1, -1, -1};
            assertThat(pattern.filterBatch(values, offsets, new long[] {-1}, 0, 0, 4, false, output)).as(description).isEqualTo(2);
            assertThat(output).as(description).containsExactly(1, 3, -1, -1);
            assertThat(pattern.filterBatch(values, offsets, null, 0, all, 0, 4, true, output)).as(description).isEqualTo(2);
            assertThat(output).as(description).containsExactly(0, 2, -1, -1);
            assertThat(pattern.filterBatch(values, offsets, null, 4, 0, 0, false, output)).as(description).isZero();
            long[] matches = {~0b1010L};
            long[] outputValid = {~0b1011L};
            assertThat(pattern.matchesBatch(values, offsets, new long[] {0b1011}, 0, 0, 4, matches, outputValid)).as(description).isTrue();
            assertThat(matches).as(description).containsExactly(0b1010 | -16L);
            assertThat(outputValid).as(description).containsExactly(0b1011 | -16L);
            matches[0] = ~0b1010L;
            outputValid[0] = ~0b1111L;
            assertThat(pattern.matchesBatch(values, offsets, new long[] {-1}, 0, all, 0, 4, matches, outputValid)).as(description).isFalse();
            assertThat(matches).as(description).containsExactly(0b1010 | -16L);
            assertThat(outputValid).as(description).containsExactly(-1L);

            // Every rejection before the loop leaves these outputs as they were.
            int[] untouched = {-9, -9, -9, -9};
            int[] shortOutput = {-9, -9, -9};
            long[] untouchedBits = {5, 5};
            int[] empty = new int[66];
            // The base, the selection, the output, and the validity bits the range covers.
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, -1, 0, 1, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 5, 0, 0, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 1, 0, 4, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 0, -1, 1, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 0, 0, -1, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 0, 0, 4, true, shortOutput)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, new long[0], 0, 0, 1, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 0, all, 1, 4, false, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, null, 0, all, 0, 4, true, shortOutput)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, -1, 0, 1, untouchedBits, outputValid)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 1, 0, 4, untouchedBits, outputValid)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, new long[0], 0, 0, 1, untouchedBits, outputValid)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 0, all, 1, 4, untouchedBits, outputValid)).isInstanceOf(IndexOutOfBoundsException.class);
            // A value batch has a bit of each output for each result.
            assertThat(pattern.matchesBatch(values, empty, null, 0, 0, 64, new long[1], new long[1])).isFalse();
            long[] oneWord = {5};
            assertThatThrownBy(() -> pattern.matchesBatch(values, empty, null, 0, 0, 65, oneWord, new long[2])).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, empty, null, 0, 0, 65, new long[2], oneWord)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 0, all, 0, 4, new long[0], untouchedBits)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 0, all, 0, 4, untouchedBits, new long[0])).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(untouched).as(description).containsOnly(-9);
            assertThat(shortOutput).as(description).containsOnly(-9);
            assertThat(untouchedBits).as(description).containsOnly(5);
            assertThat(oneWord).as(description).containsOnly(5);

            // A listed position is checked when the loop reads it, after the results before it:
            // a negative position whose row, at a positive base, has readable offsets, and a
            // position past the last row whose validity bit is clear, so neither reads anything
            // the loop would reject.
            int[] shifted = {0, 0, 1, 2, 3, 4};
            int[] written = {-9, -9};
            assertThatThrownBy(() -> pattern.filterBatch(values, shifted, null, 1, new int[] {0, -1}, 0, 2, true, written)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(written).as(description).containsExactly(0, -9);
            assertThatThrownBy(() -> pattern.filterBatch(values, offsets, new long[] {0b0111}, 0, new int[] {1, 4}, 0, 2, false, written)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(written).as(description).containsExactly(1, -9);
            long[] partial = {-4};
            assertThatThrownBy(() -> pattern.matchesBatch(values, shifted, null, 1, new int[] {1, -1}, 0, 2, partial, new long[1])).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(partial).as(description).containsExactly(-3);
            partial[0] = -4;
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, new long[] {0b0111}, 0, new int[] {1, 4}, 0, 2, partial, new long[1])).isInstanceOf(IndexOutOfBoundsException.class);
            assertThat(partial).as(description).containsExactly(-3);
            // The validity word a position reads.
            assertThatThrownBy(() -> pattern.filterBatch(values, new int[67], new long[1], 1, new int[] {64}, 0, 1, false, written)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> pattern.matchesBatch(values, new int[67], new long[1], 1, new int[] {64}, 0, 1, new long[1], new long[1])).isInstanceOf(IndexOutOfBoundsException.class);

            // The output may be the positions but not the offsets, and the value outputs must
            // not be each other or the validity bits, which the loop reads after it writes them.
            int[] sharedOffsets = offsets.clone();
            long[] sharedBits = {-1};
            assertThatThrownBy(() -> pattern.filterBatch(values, sharedOffsets, null, 0, 0, 4, false, sharedOffsets))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("output and offsets must be different arrays");
            assertThatThrownBy(() -> pattern.filterBatch(values, sharedOffsets, null, 0, all, 0, 4, false, sharedOffsets))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("output and offsets must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, sharedBits, 0, 0, 4, sharedBits, new long[1]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("matches and valid must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, sharedBits, 0, all, 0, 4, sharedBits, new long[1]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("matches and valid must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 0, 0, 4, sharedBits, sharedBits))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("matches and outputValid must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, null, 0, all, 0, 4, sharedBits, sharedBits))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("matches and outputValid must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, sharedBits, 0, 0, 4, new long[1], sharedBits))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("outputValid and valid must be different arrays");
            assertThatThrownBy(() -> pattern.matchesBatch(values, offsets, sharedBits, 0, all, 0, 4, new long[1], sharedBits))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("outputValid and valid must be different arrays");

            // Each row that is not NULL lies within the values, whose backing array has bytes on
            // both sides; a NULL row's offsets are not read.
            for (int[] badOffsets : List.of(new int[] {0, 5}, new int[] {-1, 1}, new int[] {2, 1})) {
                assertThatThrownBy(() -> pattern.filterBatch(values, badOffsets, null, 0, 0, 1, true, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
                assertThatThrownBy(() -> pattern.filterBatch(values, badOffsets, null, 0, new int[] {0}, 0, 1, true, untouched)).isInstanceOf(IndexOutOfBoundsException.class);
                assertThat(pattern.filterBatch(values, badOffsets, new long[] {0}, 0, 0, 1, true, untouched)).isZero();
                assertThatThrownBy(() -> pattern.matchesBatch(values, badOffsets, null, 0, 0, 1, untouchedBits, new long[1])).isInstanceOf(IndexOutOfBoundsException.class);
                assertThatThrownBy(() -> pattern.matchesBatch(values, badOffsets, null, 0, new int[] {0}, 0, 1, untouchedBits, new long[1])).isInstanceOf(IndexOutOfBoundsException.class);
                assertThat(pattern.matchesBatch(values, badOffsets, new long[] {0}, 0, 0, 1, new long[1], new long[1])).isTrue();
            }
            assertThat(untouched).as(description).containsOnly(-9);
            assertThat(untouchedBits).as(description).containsOnly(5);
        }
    }

    /// A wildcard automaton of more positions than one word holds carries its states between
    /// words. Patterns cross one and two word boundaries, with positions that loop and positions
    /// that match any character on either side of each boundary.
    @Test
    public void testMultiWordWildcard()
    {
        Random random = new Random(64);
        for (String pattern : List.of(
                "%" + "ab_%".repeat(22) + "c",
                "_%" + "é_%x".repeat(25) + "%",
                "%" + "a_%b".repeat(33) + "😀_",
                "x" + "_%ab".repeat(45) + "%")) {
            TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
            assertThat(interpreted.planForDiagnostics()).as(pattern).isEqualTo(TRINO_WILDCARD);
            TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), GENERATED);
            assertThat(generated.usesGeneratedBytecode()).as(pattern).isTrue();
            assertThat(((TrinoLikeKernelGenerator.Wildcard) generated.kernelForDiagnostics().region()).positions().length)
                    .as(pattern)
                    .isGreaterThan(Long.SIZE);
            verifySameMatches(pattern, generated, interpreted, sources(random, pattern, 300));
        }
        int[] positions = ((TrinoLikeKernelGenerator.Wildcard) TrinoLikePattern.compile(utf8Slice("x" + "_%ab".repeat(45) + "%")).kernelForDiagnostics().region()).positions();
        assertThat(positions.length).isGreaterThan(2 * Long.SIZE);
    }

    /// A run of the first byte of a contained literal that also ends with that byte makes every
    /// position a candidate that compares several bytes before failing, so the search switches to
    /// KMP and continues from the next position. Generated kernels find the literal where the
    /// interpreter does. The test checks results only, not whether or where the generated copy
    /// switches; TestLiteralSearchKernel checks that for the interpreted copy. The run can overlap
    /// the literal. Each runs with both emitter variants.
    @Test
    public void testCandidateBudgetSwitchesToKmp()
    {
        record Search(String pattern, List<String> tails) {}

        String longRun = "a".repeat(38);
        List<Search> searches = List.of(
                new Search("%aaaaaaba%", List.of("", "aaaaaaba", "aaaaaab", "aaa-aaba")),
                new Search("%aaaaaaba%zz", List.of("zz", "aaaaaabazz", "aaaaaabzz", "aaaaaaba")),
                new Search("%aaaaaaaaaaaaaaaaaaba%", List.of("", "aaaaaaaaaaaaaaaaaaba", "aaaaaaaaaaaaaaaaaab")),
                new Search("%" + longRun + "ba%", List.of("", longRun + "ba", "aa" + longRun + "ba", longRun + "b")),
                new Search("%aaaba%aaba%", List.of("", "aaaba", "aaabaaaba", "aaaba-aaba", "aaabaa-ba")),
                new Search("%aaaba_aaba%", List.of("", "aaaba-aaba", "aaabaéaaba", "aaaba-a-ba")));
        for (Search search : searches) {
            String pattern = search.pattern();
            TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
            List<Slice> sources = new ArrayList<>();
            // Each run position compares at least two more bytes than it covers, so the longer
            // runs overrun the budget. For the 40-byte literal, the one-byte run and the
            // "aa" + literal tail make a 43-byte input with four possible starts, fewer than a
            // word, so the scan's one-start-at-a-time tail switches to KMP just before the match.
            for (int length : new int[] {1, 9, CANDIDATE_COMPARISON_BUDGET, 3 * CANDIDATE_COMPARISON_BUDGET}) {
                String run = "a".repeat(length);
                for (String tail : search.tails()) {
                    sources.add(view(run + tail));
                    sources.add(view(tail + run + tail));
                }
            }
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), options);
                assertThat(generated.usesGeneratedBytecode()).as(pattern).isTrue();
                verifySameMatches(pattern, generated, interpreted, sources);
            }
        }
    }

    /// Short sources of every length up to 40 leave every remainder after the searches' word
    /// loops, so the one-byte and the first-and-last-byte searches finish with every overlapping
    /// final word and every one-at-a-time tail. Each source holds the literal once at each
    /// position in turn, at each pair of positions for `%x%x%`, or nowhere, and appears as an
    /// exact-length array, where a read outside it throws, and as a view whose neighbors are copies
    /// of the literal, where a read outside it can find a match the source does not hold. The
    /// second search of `%x%x%` starts just after the first `x`. Each runs with both emitter
    /// variants.
    @Test
    public void testShortSearchTails()
    {
        record Search(String pattern, TrinoLikePattern.Plan plan, String literal, int occurrences) {}

        for (Search search : List.of(
                new Search("%x%", CONTAINS, "x", 1),
                new Search("%needle%", CONTAINS, "needle", 1),
                new Search("%x%x%", ORDERED_LITERALS, "x", 2))) {
            String pattern = search.pattern();
            byte[] literal = search.literal().getBytes(UTF_8);
            TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
            assertThat(interpreted.planForDiagnostics()).as(pattern).isEqualTo(search.plan());
            List<Slice> sources = new ArrayList<>();
            for (int length = 0; length <= 40; length++) {
                List<int[]> placements = new ArrayList<>();
                placements.add(new int[0]);
                for (int first = 0; first <= length - literal.length; first++) {
                    placements.add(new int[] {first});
                    for (int second = first + literal.length; search.occurrences() > 1 && second <= length - literal.length; second++) {
                        placements.add(new int[] {first, second});
                    }
                }
                for (int[] positions : placements) {
                    byte[] text = new byte[length];
                    Arrays.fill(text, (byte) '-');
                    for (int position : positions) {
                        System.arraycopy(literal, 0, text, position, literal.length);
                    }
                    for (Slice source : List.of(wrappedBuffer(text), view(text, literal))) {
                        assertThat(interpreted.matches(source))
                                .as("%s on %s", pattern, HexFormat.of().formatHex(source.getBytes()))
                                .isEqualTo(positions.length >= search.occurrences());
                        sources.add(source);
                    }
                }
            }
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), options);
                assertThat(generated.usesGeneratedBytecode()).as(pattern).isTrue();
                verifySameMatches(pattern, generated, interpreted, sources);
            }
        }

        // In "-------a`bab" the final word of the `%ab%` search flags a false candidate at 8, a
        // borrow above the partial match at 7, before the match at 10; verification rejects it
        // and goes on.
        String pattern = "%ab%";
        byte[] falseCandidate = "-------a`bab".getBytes(UTF_8);
        List<Slice> sources = List.of(wrappedBuffer(falseCandidate), view(falseCandidate, "ab".getBytes(UTF_8)));
        TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
        for (Slice source : sources) {
            assertThat(interpreted.matches(source)).as(pattern).isTrue();
        }
        for (boolean aarch64 : new boolean[] {false, true}) {
            TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
            TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), options);
            assertThat(generated.usesGeneratedBytecode()).as(pattern).isTrue();
            verifySameMatches(pattern, generated, interpreted, sources);
        }
    }

    /// A pattern whose class would have a method longer than HotSpot compiles stays interpreted,
    /// while a smaller pattern of the same shape has a class.
    @Test
    public void testHugeMethodFallsBackToInterpreter()
    {
        String large = wildcardOfDistinctCodePoints(0x4E00, 1_000);
        TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(large));
        assertThat(TrinoLikeKernelGenerator.largestMethodBytesForDiagnostics(interpreted.kernelForDiagnostics(), AARCH64)).isGreaterThan(HUGE_METHOD_LIMIT);
        TrinoLikePattern fallback = TrinoLikePattern.compile(utf8Slice(large), GENERATED);
        assertThat(fallback.usesGeneratedBytecode()).isFalse();
        assertThat(fallback.matches(utf8Slice("x" + large.substring(2)))).isTrue();

        String small = wildcardOfDistinctCodePoints(0x4E00, 200);
        TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(small), GENERATED);
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        assertThat(TrinoLikeKernelGenerator.largestMethodBytesForDiagnostics(generated.kernelForDiagnostics(), AARCH64)).isLessThanOrEqualTo(HUGE_METHOD_LIMIT);
        Slice match = view("x" + small.substring(2, small.length() - 1));
        assertThat(generated.matches(match)).isTrue();
        List<Slice> sources = new ArrayList<>(sources(new Random(200), small, 100));
        sources.add(match);
        verifySameMatches(small, generated, TrinoLikePattern.compile(utf8Slice(small)), sources);
    }

    /// The generator builds a wildcard automaton of 500 state words, the most that its size
    /// estimate admits, without exhausting a small thread stack, and the pattern, whose class is
    /// too large, matches as the interpreter does.
    @Test
    public void testLargestBuiltWildcardFitsSmallStack()
            throws InterruptedException
    {
        String pattern = "%" + "_".repeat(500 * Long.SIZE - 1) + "%";
        TrinoLikePattern interpreted = TrinoLikePattern.compile(utf8Slice(pattern));
        assertThat(TrinoLikeKernelGenerator.certainlyExceedsLimitForDiagnostics(interpreted.kernelForDiagnostics())).isFalse();
        String nextWord = "%" + "_".repeat(501 * Long.SIZE - 1) + "%";
        assertThat(TrinoLikeKernelGenerator.certainlyExceedsLimitForDiagnostics(TrinoLikePattern.compile(utf8Slice(nextWord)).kernelForDiagnostics())).isTrue();
        AtomicReference<Object> compiled = new AtomicReference<>();
        AtomicReference<Integer> methodBytes = new AtomicReference<>();
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), GENERATED);
                        methodBytes.set(TrinoLikeKernelGenerator.largestMethodBytesForDiagnostics(generated.kernelForDiagnostics(), AARCH64));
                        compiled.set(generated);
                    }
                    catch (Throwable e) {
                        compiled.set(e);
                    }
                },
                "small-stack",
                256 * 1024);
        thread.start();
        thread.join();
        assertThat(compiled.get()).isInstanceOf(TrinoLikePattern.class);
        assertThat(methodBytes.get()).isGreaterThan(HUGE_METHOD_LIMIT);
        TrinoLikePattern generated = (TrinoLikePattern) compiled.get();
        assertThat(generated.planForDiagnostics()).isEqualTo(TRINO_WILDCARD);
        assertThat(generated.usesGeneratedBytecode()).isFalse();
        for (String input : List.of("x".repeat(pattern.length() - 3), "x".repeat(pattern.length() - 2), "é".repeat(pattern.length() - 2))) {
            assertThat(generated.matches(utf8Slice(input))).isEqualTo(interpreted.matches(utf8Slice(input)));
        }
    }

    /// A wildcard of more distinct code points than its class could hold, whose masks would take
    /// a word per state for each code point, stays interpreted and matches as the interpreter does.
    @Test
    public void testOversizedWildcardStaysInterpreted()
    {
        String pattern = wildcardOfDistinctCodePoints(0x20000, 40_000);
        TrinoLikePattern generated = TrinoLikePattern.compile(utf8Slice(pattern), GENERATED);
        assertThat(generated.planForDiagnostics()).isEqualTo(TRINO_WILDCARD);
        assertThat(generated.usesGeneratedBytecode()).isFalse();
        String literal = pattern.substring(2, pattern.length() - 1);
        assertThat(generated.matches(utf8Slice("x" + literal))).isTrue();
        assertThat(generated.matches(utf8Slice(literal))).isFalse();
        assertThat(generated.matches(utf8Slice("x" + literal.substring(2)))).isFalse();
    }

    /// Returns a wildcard pattern of `count` distinct code points from `first` between
    /// a leading `_%` and a trailing `%`, so each code point selects its own mask.
    private static String wildcardOfDistinctCodePoints(int first, int count)
    {
        StringBuilder pattern = new StringBuilder("_%");
        for (int index = 0; index < count; index++) {
            pattern.appendCodePoint(first + index);
        }
        return pattern.append('%').toString();
    }

    /// Requires each search of a literal of two or more bytes in `classfile` to call the
    /// method that verifies its candidates, and the search and that method to read broadcast fields
    /// exactly when `aarch64` is true, and returns the number of such searches. A one-byte
    /// search has no candidates to verify.
    private static int assertSplitSearches(String pattern, byte[] classfile, TrinoLikeKernelGenerator.Kernel kernel, boolean aarch64)
    {
        ClassModel model = ClassFile.of().parse(classfile);
        List<LiteralSearchKernel> literals = searchedLiterals(kernel);
        int splitSearches = 0;
        for (int index = 0; index < literals.size(); index++) {
            if (literals.get(index).literalLength() < 2) {
                continue;
            }
            String description = "%s aarch64=%s".formatted(pattern, aarch64);
            MethodModel search = method(model, "find" + index);
            String verifyName = "verifyCandidates" + index;
            MethodModel verifyCandidates = method(model, verifyName);
            assertThat(code(search)
                    .filter(InvokeInstruction.class::isInstance)
                    .map(InvokeInstruction.class::cast)
                    .anyMatch(invoke -> invoke.owner().equals(model.thisClass()) && invoke.name().equalsString(verifyName)))
                    .as("%s %s", description, search.methodName().stringValue())
                    .isTrue();
            for (MethodModel method : List.of(search, verifyCandidates)) {
                assertThat(code(method)
                        .filter(FieldInstruction.class::isInstance)
                        .map(FieldInstruction.class::cast)
                        .anyMatch(field -> field.opcode() == Opcode.GETSTATIC && field.name().stringValue().startsWith("broadcast")))
                        .as("%s %s", description, method.methodName().stringValue())
                        .isEqualTo(aarch64);
            }
            splitSearches++;
        }
        return splitSearches;
    }

    /// Returns the literals the generated class of `kernel` has a search method for, in the
    /// order of their numbers.
    private static List<LiteralSearchKernel> searchedLiterals(TrinoLikeKernelGenerator.Kernel kernel)
    {
        return switch (kernel.region()) {
            case TrinoLikeKernelGenerator.OrderedLiterals ordered -> ordered.literals();
            case TrinoLikeKernelGenerator.LiteralGaps gaps -> gaps.literals().subList(0, 1);
            case null, default -> List.of();
        };
    }

    private static MethodModel method(ClassModel model, String name)
    {
        return model.methods().stream()
                .filter(method -> method.methodName().equalsString(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("generated class lacks " + name));
    }

    private static Stream<CodeElement> code(MethodModel method)
    {
        return method.code().orElseThrow().elementStream();
    }

    /// Requires the generated pattern to give the interpreted result on each source.
    private static void verifySameMatches(String pattern, TrinoLikePattern generated, TrinoLikePattern interpreted, List<Slice> sources)
    {
        for (Slice source : sources) {
            String description = pattern + " on " + HexFormat.of().formatHex(source.getBytes());
            boolean expected = interpreted.matches(source);
            assertThat(generated.matches(source)).as(description).isEqualTo(expected);
        }
    }

    /// Requires every batch of `pattern` over each of `selections` of `column`, with the column's
    /// validity bits and without any, to give the results in `matches`.
    private static void assertBatches(String description, TrinoLikePattern pattern, Column column, boolean[] matches, List<Selection> selections, Random random)
    {
        for (Selection selection : selections) {
            for (long[] valid : Arrays.asList(column.valid(), null)) {
                assertFilterBatch(description, column, valid != null, matches, selection, (negated, rows, output) -> rows.positions() == null
                        ? pattern.filterBatch(column.values(), column.offsets(), valid, column.base(), rows.first(), rows.count(), negated, output)
                        : pattern.filterBatch(column.values(), column.offsets(), valid, column.base(), rows.positions(), rows.first(), rows.count(), negated, output));
                assertMatchesBatch(description, column, valid != null, matches, selection, random, (results, resultsValid) -> selection.positions() == null
                        ? pattern.matchesBatch(column.values(), column.offsets(), valid, column.base(), selection.first(), selection.count(), results, resultsValid)
                        : pattern.matchesBatch(column.values(), column.offsets(), valid, column.base(), selection.positions(), selection.first(), selection.count(), results, resultsValid));
            }
        }
    }

    /// Returns `count` sources built from `pattern`: each `%` becomes up to three
    /// random symbols or malformed sequences, each `_` one, and each other character itself
    /// or, occasionally, a random one. Each source appears as a view inside a larger array and as
    /// an exact-length copy, which has no readable byte past its end.
    private static List<Slice> sources(Random random, String pattern, int count)
    {
        return sources(random, pattern, OptionalInt.empty(), count);
    }

    /// Returns sources as [#sources(Random,String,int)] does for a pattern with the escape
    /// character `escape`, after which a character is itself.
    private static List<Slice> sources(Random random, String pattern, OptionalInt escape, int count)
    {
        List<Slice> sources = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            boolean escaped = false;
            for (int codePoint : pattern.codePoints().toArray()) {
                if (!escaped && escape.isPresent() && codePoint == escape.orElseThrow()) {
                    escaped = true;
                    continue;
                }
                if (escaped) {
                    text.writeBytes(Character.toString(codePoint).getBytes(UTF_8));
                }
                else if (codePoint == '%') {
                    for (int repetition = random.nextInt(4); repetition > 0; repetition--) {
                        text.writeBytes(randomCharacter(random));
                    }
                }
                else if (codePoint == '_' || random.nextInt(16) == 0) {
                    text.writeBytes(randomCharacter(random));
                }
                else {
                    text.writeBytes(Character.toString(codePoint).getBytes(UTF_8));
                }
                escaped = false;
            }
            if (random.nextInt(4) == 0) {
                text.writeBytes(randomCharacter(random));
            }
            byte[] bytes = text.toByteArray();
            sources.add(view(bytes));
            sources.add(wrappedBuffer(bytes));
        }
        return sources;
    }

    private static byte[] randomCharacter(Random random)
    {
        if (random.nextInt(4) == 0) {
            return MALFORMED_SEQUENCES.get(random.nextInt(MALFORMED_SEQUENCES.size()));
        }
        return SYMBOLS.get(random.nextInt(SYMBOLS.size())).getBytes(UTF_8);
    }

    private static void assertComparisons(String value, String candidate, boolean expected)
    {
        Slice input = offsetSlice("head-" + value + "-tail");
        Slice literal = utf8Slice(candidate);
        int valueLength = utf8Slice(value).length();

        assertThat(LiteralMatchKernel.equals(offsetSlice(value), literal)).isEqualTo(expected);
        assertThat(LiteralMatchKernel.startsWith(input, utf8Slice("head-" + candidate))).isEqualTo(expected);
        assertThat(LiteralMatchKernel.endsWith(input, utf8Slice(candidate + "-tail"))).isEqualTo(expected);
        assertThat(LiteralMatchKernel.matchesAt(input, 5, literal)).isEqualTo(expected);
        assertThat(LiteralMatchKernel.matchesAt(input, 5 + valueLength, EMPTY_SLICE)).isTrue();
    }

    private static Slice offsetSlice(String value)
    {
        Slice logicalValue = utf8Slice(value);
        return utf8Slice("ignored-" + value + "-ignored").slice(8, logicalValue.length());
    }

    private static Slice view(String value)
    {
        return view(value.getBytes(UTF_8));
    }

    /// Returns a view of `text` at a non-zero offset of a larger array whose neighbors are
    /// continuation bytes, which a stray read would consume.
    private static Slice view(byte[] text)
    {
        byte[] bytes = new byte[text.length + 6];
        Arrays.fill(bytes, (byte) 0x80);
        System.arraycopy(text, 0, bytes, 3, text.length);
        return wrappedBuffer(bytes, 3, text.length);
    }

    /// Returns a view of `text` at a non-zero offset of a larger array whose neighbors are
    /// copies of `neighbor`: the bytes before the view end with it and the bytes after begin with it.
    private static Slice view(byte[] text, byte[] neighbor)
    {
        int padding = 2 * Long.BYTES;
        byte[] bytes = new byte[padding + text.length + padding];
        for (int index = 0; index < padding; index++) {
            bytes[padding - 1 - index] = neighbor[neighbor.length - 1 - index % neighbor.length];
            bytes[padding + text.length + index] = neighbor[index % neighbor.length];
        }
        System.arraycopy(text, 0, bytes, padding, text.length);
        return wrappedBuffer(bytes, padding, text.length);
    }

    private static byte[] bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }

    private record Shape(String pattern, TrinoLikePattern.Plan plan) {}
}
