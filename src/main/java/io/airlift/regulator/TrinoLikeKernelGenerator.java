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

import io.airlift.classfile.BytecodeExpression;
import io.airlift.classfile.ClassCompiler;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.ClassModel;
import io.airlift.classfile.CodeBlock;
import io.airlift.classfile.CodeLabel;
import io.airlift.classfile.CompilationReport;
import io.airlift.classfile.CompiledUnit;
import io.airlift.classfile.DefinedUnit;
import io.airlift.classfile.FieldDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.IfStatement;
import io.airlift.classfile.MethodDefinition;
import io.airlift.classfile.Parameter;
import io.airlift.classfile.Statement;
import io.airlift.classfile.SwitchStatement;
import io.airlift.classfile.Variable;
import io.airlift.slice.Slice;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

import static io.airlift.classfile.BytecodeExpressions.boundConstant;
import static io.airlift.classfile.BytecodeExpressions.constantFalse;
import static io.airlift.classfile.BytecodeExpressions.constantInt;
import static io.airlift.classfile.BytecodeExpressions.constantLong;
import static io.airlift.classfile.BytecodeExpressions.constantString;
import static io.airlift.classfile.BytecodeExpressions.constantTrue;
import static io.airlift.classfile.BytecodeExpressions.getStatic;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static io.airlift.classfile.BytecodeExpressions.setStatic;
import static io.airlift.classfile.Parameter.arg;
import static io.airlift.regulator.LiteralSearchKernel.CANDIDATE_COMPARISON_BUDGET;
import static io.airlift.regulator.TrinoLikeWildcardMatcher.MATCH_ANY;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Objects.requireNonNull;

/// Compiles one [TrinoLikePattern] to a hidden class in this package, with every literal,
/// length bound, and wildcard position as a constant. Every plan has a class, which extends
/// [TrinoLikePattern.CompiledTrinoLikePattern], so the pattern a caller holds is an instance of
/// it. Its public `matches` checks the input as [TrinoLikePattern#matches(Slice)] does, the
/// length bounds, and the anchored prefix and suffix with constant word comparisons, or
/// `Arrays.equals` for one of more than 16 bytes, and calls the static method of the pattern's
/// middle: a copy of the literal search for contained and ordered literals, a literal search with
/// constant character gaps, or a bit-parallel automaton for other wildcard patterns. A static
/// `matchesRange` holds the same steps for the class's own batch loops, which override the
/// interpreted ones, so each class's rows call its own `matchesRange`.
///
/// Every generated method must stay within HotSpot's huge-method limit, because HotSpot never
/// compiles a larger method. A pattern whose class would exceed it has no class.
final class TrinoLikeKernelGenerator
{
    // HotSpot does not JIT-compile a method of more than HugeMethodLimit bytecode bytes, which is
    // 8,000 by default.
    static final int HUGE_METHOD_LIMIT = 8_000;
    // Literals of up to this many bytes compare with at most two overlapping reads, and the
    // candidate verification of a search compares them byte by byte without a loop.
    private static final int INLINE_LITERAL_BYTES = 2 * Long.BYTES;
    // A gap of up to this many characters steps over each character without a loop.
    private static final int UNROLLED_GAP_CHARACTERS = 4;
    private static final long LOW_BITS = 0x0101010101010101L;
    private static final long HIGH_BITS = 0x8080808080808080L;
    private static final Method REQUIRE_NON_NULL = requireNonNullMethod();

    private TrinoLikeKernelGenerator() {}

    /// What one compiled LIKE pattern matches, in the terms of its interpreted plan: input length
    /// bounds, with `maximumSize` negative when unbounded, an anchored prefix and suffix,
    /// either of which may be empty, and the matcher of the remaining middle, or `null` when
    /// the prefix and suffix decide the match.
    record Kernel(TrinoLikePattern.Plan plan, int minimumSize, int maximumSize, byte[] prefix, byte[] suffix, Region region)
    {
        Kernel
        {
            requireNonNull(plan, "plan is null");
            requireNonNull(prefix, "prefix is null");
            requireNonNull(suffix, "suffix is null");
        }
    }

    /// The matcher of the middle of a pattern, between its prefix and suffix.
    sealed interface Region
            permits LiteralGaps,
                    OrderedLiterals,
                    Wildcard {}

    /// Literals that occur in order, each searched after the end of the previous one, as
    /// [OrderedLiteralMatcher] searches them; one literal is a contains search.
    record OrderedLiterals(List<LiteralSearchKernel> literals)
            implements Region
    {
        OrderedLiterals
        {
            literals = List.copyOf(literals);
            if (literals.isEmpty()) {
                throw new IllegalArgumentException("literals is empty");
            }
        }
    }

    /// Literals separated by fixed numbers of characters, as [LiteralGapMatcher] finds them.
    record LiteralGaps(List<LiteralSearchKernel> literals, int[] codePointGaps)
            implements Region
    {
        LiteralGaps
        {
            literals = List.copyOf(literals);
            requireNonNull(codePointGaps, "codePointGaps is null");
            if (codePointGaps.length != literals.size() - 1) {
                throw new IllegalArgumentException("a gap must separate each pair of literals");
            }
        }
    }

    /// The automaton of [TrinoLikeWildcardMatcher]: what each position matches, a code point
    /// or [TrinoLikeWildcardMatcher#MATCH_ANY], and which states loop on any character.
    record Wildcard(int[] positions, boolean[] loopback, boolean exact)
            implements Region
    {
        Wildcard
        {
            requireNonNull(positions, "positions is null");
            requireNonNull(loopback, "loopback is null");
            if (loopback.length != positions.length + 1) {
                throw new IllegalArgumentException("loopback must have one entry per state");
            }
        }
    }

    /// Generates and defines the class for the kernel of `pattern`, searching literals as on
    /// aarch64 when `aarch64` is true, and returns the copy of `pattern` that is an instance of
    /// it, or `null` when a method of the class would exceed [#HUGE_METHOD_LIMIT]. The generated
    /// constructor has the type of the copy constructor of
    /// [TrinoLikePattern.CompiledTrinoLikePattern] and passes its argument to it. Other failures
    /// propagate.
    static TrinoLikePattern.CompiledTrinoLikePattern generate(TrinoLikePattern pattern, boolean aarch64)
    {
        Kernel kernel = TrinoLikePattern.CompiledTrinoLikePattern.kernel(pattern);
        // Building the class of a large pattern costs time and memory that grow with the
        // pattern, so a pattern certain to exceed the limit is rejected before it is built.
        if (certainlyExceedsLimit(kernel.region())) {
            return null;
        }
        HiddenClassDefiner definer = HiddenClassDefiner.builder(MethodHandles.lookup()).build();
        CompiledUnit unit = compile(definer, kernel, aarch64);
        if (largestMethodBytes(unit.report()) > HUGE_METHOD_LIMIT) {
            return null;
        }
        DefinedUnit defined = definer.defineUnit(unit);
        Class<? extends TrinoLikePattern.CompiledTrinoLikePattern> likeClass = defined.primaryClass(TrinoLikePattern.CompiledTrinoLikePattern.class);
        try {
            return likeClass.getConstructor(TrinoLikePattern.class).newInstance(pattern);
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot instantiate generated LIKE class", e);
        }
    }

    /// Returns the class file generated for `kernel`, as [#generate] generates it for
    /// `aarch64`, without defining it or checking its method sizes.
    static byte[] classfileForDiagnostics(Kernel kernel, boolean aarch64)
    {
        CompiledUnit unit = compile(HiddenClassDefiner.builder(MethodHandles.lookup()).build(), kernel, aarch64);
        return unit.classfile(unit.primaryType());
    }

    /// Returns the size in bytecode bytes of the largest method generated for `kernel`, as
    /// [#generate] generates it for `aarch64`.
    static int largestMethodBytesForDiagnostics(Kernel kernel, boolean aarch64)
    {
        return largestMethodBytes(compile(HiddenClassDefiner.builder(MethodHandles.lookup()).build(), kernel, aarch64).report());
    }

    /// Returns true when the size estimate rejects `kernel` before its class is built.
    static boolean certainlyExceedsLimitForDiagnostics(Kernel kernel)
    {
        return certainlyExceedsLimit(kernel.region());
    }

    private static boolean certainlyExceedsLimit(Region region)
    {
        return minimumMiddleBytes(region) > HUGE_METHOD_LIMIT;
    }

    /// A lower bound on the bytecode bytes of the method of `region`: every literal of
    /// ordered literals and every gap of literal gaps emits at least 16 bytes of checks, every
    /// state word of a wildcard automaton at least 16 bytes of state update, and every distinct
    /// code point of a wildcard at least a 4-byte switch entry. An exact run of `_` steps
    /// over its characters in constant code.
    private static long minimumMiddleBytes(Region region)
    {
        return switch (region) {
            case null -> 0;
            case OrderedLiterals orderedLiterals -> 16L * orderedLiterals.literals().size();
            case LiteralGaps literalGaps -> 16L * literalGaps.codePointGaps().length;
            case Wildcard wildcard -> {
                if (isExactUnderscoreRun(wildcard)) {
                    yield 0;
                }
                long words = (long) wildcard.positions().length / Long.SIZE + 1;
                long distinctCodePoints = Arrays.stream(wildcard.positions())
                        .filter(position -> position != MATCH_ANY)
                        .distinct()
                        .count();
                yield 16L * words + 4L * distinctCodePoints;
            }
        };
    }

    /// Returns true when `region` is an exact run of `_`, which matches a fixed number
    /// of characters.
    private static boolean isExactUnderscoreRun(Wildcard region)
    {
        for (int position : region.positions()) {
            if (position != MATCH_ANY) {
                return false;
            }
        }
        for (boolean loops : region.loopback()) {
            if (loops) {
                return false;
            }
        }
        return region.exact();
    }

    private static Method requireNonNullMethod()
    {
        try {
            return Objects.class.getMethod("requireNonNull", Object.class, String.class);
        }
        catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private static CompiledUnit compile(HiddenClassDefiner definer, Kernel kernel, boolean aarch64)
    {
        return ClassCompiler.forTarget(definer.compilationTarget())
                .compileUnit(new LikeEmitter(kernel, aarch64).define());
    }

    private static int largestMethodBytes(CompilationReport report)
    {
        int largest = 0;
        for (CompilationReport.ClassInfo classInfo : report.classes()) {
            for (CompilationReport.MethodInfo method : classInfo.methods()) {
                largest = Math.max(largest, method.codeBytes());
            }
        }
        return largest;
    }

    /// Emits the class of one pattern: `matches`, `matchesRange`, the batch loops, the method of
    /// its middle, a search method for each literal the middle searches for, a method
    /// that finishes each search of a one-byte literal, a method that verifies the candidates of
    /// each search of a literal of two or more bytes, and a class initializer that sets the
    /// constant fields those searches read.
    private static final class LikeEmitter
    {
        private final Kernel kernel;
        private final boolean aarch64;
        // Constants the first-and-last-byte searches read from static fields, by field name, set
        // by the class initializer that define writes last.
        private final Map<String, ConstantField> constantFields = new LinkedHashMap<>();

        private ClassDefinition definition;
        private int labels;

        private LikeEmitter(Kernel kernel, boolean aarch64)
        {
            this.kernel = requireNonNull(kernel, "kernel is null");
            this.aarch64 = aarch64;
        }

        private ClassModel define()
        {
            definition = ClassDefinition.define(ClassDesc.of(className(kernel.plan()))).access(PUBLIC, FINAL).superClass(TrinoLikePattern.CompiledTrinoLikePattern.class);
            Parameter pattern = arg("pattern", TrinoLikePattern.class);
            definition.constructor(pattern).access(PUBLIC).body().invokeSuperConstructor(pattern).ret();

            MethodDefinition middle = switch (kernel.region()) {
                case null -> null;
                case OrderedLiterals orderedLiterals -> defineOrderedLiterals(orderedLiterals);
                case LiteralGaps literalGaps -> defineLiteralGaps(literalGaps);
                case Wildcard wildcard -> defineWildcard(wildcard);
            };
            defineMatches(middle);
            MethodDefinition matchesRange = defineMatchesRange(middle);
            defineFilterRows(matchesRange);
            defineMatchesRows(matchesRange);
            if (!constantFields.isEmpty()) {
                CodeBlock.Builder initializer = definition.classInitializer().body();
                for (ConstantField constant : constantFields.values()) {
                    initializer.append(setStatic(constant.field(), constantLong(constant.value())));
                }
                initializer.ret();
            }
            return definition.build();
        }

        private static String className(TrinoLikePattern.Plan plan)
        {
            String classPrefix = switch (plan) {
                case EMPTY -> "Empty";
                case EQUALS -> "Equals";
                case STARTS_WITH -> "StartsWith";
                case ENDS_WITH -> "EndsWith";
                case CONTAINS -> "Contains";
                case ORDERED_LITERALS -> "OrderedLiterals";
                case TRINO_WILDCARD -> "TrinoWildcard";
                case LITERAL_GAPS -> "LiteralGaps";
            };
            return TrinoLikePattern.class.getPackageName() + "." + classPrefix + "CompiledTrinoLikePattern";
        }

        /// The steps of `TrinoLikePattern.matches`: the input check, then the steps
        /// [#emitMatchSteps] emits over the whole input, so the entry calls only the pattern's
        /// middle.
        private void defineMatches(MethodDefinition middle)
        {
            Parameter input = arg("input", Slice.class);
            MethodDefinition method = definition.method("matches", boolean.class, input).access(PUBLIC);
            CodeBlock.Builder body = method.body();
            body.append(invokeStatic(REQUIRE_NON_NULL, input, constantString("input is null")).pop());
            Variable length = body.declare("length", input.invoke("length", int.class));
            emitMatchSteps(body, length, input.invoke("byteArray", byte[].class), input.invoke("byteArrayOffset", int.class), middle);
        }

        /// `matchesRange`, a copy of `TrinoLikePattern.matchesRange`: a static method over the
        /// `length` bytes of `input` from the array index `offset`, which the batch loops check.
        private MethodDefinition defineMatchesRange(MethodDefinition middle)
        {
            Parameter input = arg("input", byte[].class);
            Parameter offset = arg("offset", int.class);
            Parameter length = arg("length", int.class);
            MethodDefinition method = definition.method("matchesRange", boolean.class, input, offset, length)
                    .access(PRIVATE, STATIC);
            emitMatchSteps(method.body(), length, input, offset, middle);
            return method;
        }

        /// The filter loop, a copy of `TrinoLikePattern.filterRows` that calls this class's
        /// `matchesRange`. Each generated class runs its rows through its own batch loops, so
        /// the call to `matchesRange` in each sees one target.
        private void defineFilterRows(MethodDefinition matchesRange)
        {
            BatchColumn column = BatchColumn.create();
            Parameter negated = arg("negated", boolean.class);
            Parameter output = arg("output", int[].class);
            MethodDefinition method = batchLoop("filterRows", int.class, column, negated, output);
            CodeBlock.Builder body = method.body();
            Variable selected = body.declare("selected", constantInt(0));
            Variable index = body.declare("index", constantInt(0));
            Variable position = body.declare(int.class, "position");
            // A row that is not selected skips to the next, as a NULL row does.
            emitBatchRows(body, column, index, position, matchesRange, (matched, skip) -> CodeBlock.blockBuilder()
                    .append(ifThenJump(matched.equal(negated), skip))
                    .append(output.setElement(selected, position))
                    .append(selected.increment())
                    .build(), null);
            body.ret(selected);
        }

        /// The value loop, a copy of `TrinoLikePattern.matchesRows` that calls this class's
        /// `matchesRange`.
        private void defineMatchesRows(MethodDefinition matchesRange)
        {
            BatchColumn column = BatchColumn.create();
            Parameter matches = arg("matches", long[].class);
            Parameter outputValid = arg("outputValid", long[].class);
            MethodDefinition method = batchLoop("matchesRows", boolean.class, column, matches, outputValid);
            CodeBlock.Builder body = method.body();
            Variable anyNull = body.declare("anyNull", constantFalse());
            Variable index = body.declare("index", constantInt(0));
            Variable position = body.declare(int.class, "position");
            emitBatchRows(
                    body,
                    column,
                    index,
                    position,
                    matchesRange,
                    (matched, _) -> CodeBlock.blockBuilder()
                            .append(IfStatement.builder()
                                    .condition(matched)
                                    .then(setResultBit(matches, index))
                                    .otherwise(clearResultBit(matches, index))
                                    .build())
                            .append(setResultBit(outputValid, index))
                            .build(),
                    CodeBlock.blockBuilder()
                            .append(clearResultBit(matches, index))
                            .append(clearResultBit(outputValid, index))
                            .append(anyNull.set(constantTrue()))
                            .build());
            body.ret(anyNull);
        }

        /// Declares the batch loop `name`, a package-private final override taking the column
        /// and the selection, then `parameters`.
        private MethodDefinition batchLoop(String name, Class<?> returnType, BatchColumn column, Parameter... parameters)
        {
            List<Parameter> allParameters = new ArrayList<>(column.parameters());
            allParameters.addAll(Arrays.asList(parameters));
            return definition.method(name, returnType, allParameters.toArray(Parameter[]::new)).access(FINAL);
        }

        /// Emits the row loop of a batch copy over the selection of `column`, which takes the
        /// backing array, offset, and length of the values once before the loop: for each `index`
        /// below the count, its `position`, checked against the row count for a list, and its
        /// row; then for a row that is not NULL, its bounds checked within the values and
        /// `nonNullRow` on the result of `matchesRange` for its bytes, and for a NULL row
        /// `nullRow`, if any. `nonNullRow` may jump to the label it is given to run `nullRow`
        /// instead, or fall through to the next index.
        private static void emitBatchRows(
                CodeBlock.Builder body,
                BatchColumn column,
                Variable index,
                Variable position,
                MethodDefinition matchesRange,
                BiFunction<BytecodeExpression, CodeLabel, Statement> nonNullRow,
                Statement nullRow)
        {
            Variable bytes = body.declare("bytes", column.values().invoke("byteArray", byte[].class));
            Variable valuesOffset = body.declare("valuesOffset", column.values().invoke("byteArrayOffset", int.class));
            Variable valuesLength = body.declare("valuesLength", column.values().invoke("length", int.class));
            Variable row = body.declare(int.class, "row");
            Variable rowStart = body.declare(int.class, "rowStart");
            Variable rowEnd = body.declare(int.class, "rowEnd");
            CodeLabel nextRow = body.label("nextRow");
            CodeLabel nullRowLabel = body.label("nullRow");
            CodeLabel nextIndex = body.label("nextIndex");
            CodeLabel done = body.label("done");

            body.mark(nextRow);
            body.append(ifThenJump(index.greaterThanOrEqual(column.count()), done));
            body.append(IfStatement.builder()
                    .condition(column.positions().isNull())
                    .then(position.set(column.first().add(index)))
                    .otherwise(position.set(invokeStatic(Objects.class, "checkIndex", int.class, column.positions().getElement(column.first().add(index)), column.rowCount())))
                    .build());
            body.append(row.set(column.base().add(position)));
            body.append(ifThenJump(
                    column.valid().isNotNull().and(column.valid().getElement(row.shiftRightUnsigned(constantInt(6)))
                            .bitwiseAnd(constantLong(1).shiftLeft(row))
                            .equal(constantLong(0))),
                    nullRowLabel));
            body.append(rowStart.set(column.offsets().getElement(row)));
            body.append(rowEnd.set(column.offsets().getElement(row.add(constantInt(1)))));
            body.append(invokeStatic(Objects.class, "checkFromToIndex", int.class, rowStart, rowEnd, valuesLength).pop());
            body.append(nonNullRow.apply(invokeStatic(matchesRange, bytes, valuesOffset.add(rowStart), rowEnd.subtract(rowStart)), nullRowLabel));
            if (nullRow != null) {
                body.jump(nextIndex);
                body.mark(nullRowLabel);
                body.append(nullRow);
            }
            else {
                body.mark(nullRowLabel);
            }
            body.mark(nextIndex);
            body.append(index.increment());
            body.jump(nextRow);
            body.mark(done);
        }

        /// Result `index` is bit `index % 64` of `bits[index >>> 6]`, and a `long` shift uses only
        /// the low six bits of its count, so `1L << index` is the result's bit in its word.
        private static BytecodeExpression setResultBit(Parameter bits, Variable index)
        {
            BytecodeExpression word = index.shiftRightUnsigned(constantInt(6));
            return bits.setElement(word, bits.getElement(word).bitwiseOr(constantLong(1).shiftLeft(index)));
        }

        private static BytecodeExpression clearResultBit(Parameter bits, Variable index)
        {
            BytecodeExpression word = index.shiftRightUnsigned(constantInt(6));
            return bits.setElement(word, bits.getElement(word).bitwiseAnd(constantLong(1).shiftLeft(index).bitwiseXor(constantLong(-1))));
        }

        /// The parameters every batch loop takes first: the column, as the values slice and the
        /// other arguments the public batch method has checked, its row count from the
        /// base, and the selection, a range from `first` when `positions` is null or else the
        /// positions from index `first`.
        private record BatchColumn(
                Parameter values,
                Parameter offsets,
                Parameter valid,
                Parameter base,
                Parameter rowCount,
                Parameter positions,
                Parameter first,
                Parameter count)
        {
            static BatchColumn create()
            {
                return new BatchColumn(
                        arg("values", Slice.class),
                        arg("offsets", int[].class),
                        arg("valid", long[].class),
                        arg("base", int.class),
                        arg("rowCount", int.class),
                        arg("positions", int[].class),
                        arg("first", int.class),
                        arg("count", int.class));
            }

            List<Parameter> parameters()
            {
                return List.of(values, offsets, valid, base, rowCount, positions, first, count);
            }
        }

        /// The steps of `TrinoLikePattern.matches` and `matchesRange` over `length` bytes: the
        /// length bounds, the prefix at the start, the suffix at the end, and the middle between
        /// them. Past the length bounds the steps read the backing array `bytesValue` from the
        /// array index `offsetValue`.
        private void emitMatchSteps(CodeBlock.Builder body, BytecodeExpression length, BytecodeExpression bytesValue, BytecodeExpression offsetValue, MethodDefinition middle)
        {
            int minimumSize = kernel.minimumSize();
            int maximumSize = kernel.maximumSize();
            if (minimumSize == maximumSize) {
                body.append(ifReturnFalse(length.notEqual(constantInt(minimumSize))));
            }
            else {
                if (minimumSize > 0) {
                    body.append(ifReturnFalse(length.lessThan(constantInt(minimumSize))));
                }
                if (maximumSize >= 0) {
                    body.append(ifReturnFalse(length.greaterThan(constantInt(maximumSize))));
                }
            }
            byte[] prefix = kernel.prefix();
            byte[] suffix = kernel.suffix();
            if (prefix.length == 0 && suffix.length == 0 && middle == null) {
                body.ret(constantTrue());
                return;
            }

            Variable bytes = body.declare("bytes", bytesValue);
            Variable base = body.declare("base", offsetValue);
            // The length bounds leave room for the prefix and suffix.
            if (prefix.length > 0) {
                body.append(ifReturnFalse(literalDiffers(bytes, base, prefix)));
            }
            if (suffix.length > 0) {
                Variable suffixStart = body.declare("suffixStart", base.add(length).subtract(constantInt(suffix.length)));
                body.append(ifReturnFalse(literalDiffers(bytes, suffixStart, suffix)));
            }
            if (middle == null) {
                body.ret(constantTrue());
            }
            else {
                body.ret(invokeStatic(
                        middle,
                        bytes,
                        base.add(constantInt(prefix.length)),
                        base.add(length).subtract(constantInt(suffix.length))));
            }
        }

        /// A copy of `OrderedLiteralMatcher.matches` over the middle `[start, end)` of
        /// the backing array.
        private MethodDefinition defineOrderedLiterals(OrderedLiterals region)
        {
            List<MethodDefinition> searches = defineSearches(region.literals());
            Parameter bytes = arg("bytes", byte[].class);
            Parameter start = arg("start", int.class);
            Parameter end = arg("end", int.class);
            MethodDefinition method = definition.method("matchesMiddle", boolean.class, bytes, start, end)
                    .access(PRIVATE, STATIC);
            CodeBlock.Builder body = method.body();
            Variable searchOffset = body.declare("searchOffset", start);
            Variable match = body.declare(int.class, "match");
            for (int literalIndex = 0; literalIndex < searches.size(); literalIndex++) {
                body.append(ifReturnFalse(searchOffset.equal(end)));
                body.append(match.set(invokeStatic(searches.get(literalIndex), bytes, searchOffset, end)));
                body.append(ifReturnFalse(match.lessThan(constantInt(0))));
                body.append(searchOffset.set(match.add(constantInt(region.literals().get(literalIndex).literalLength()))));
            }
            body.ret(constantTrue());
            return method;
        }

        /// A copy of `LiteralGapMatcher.matches` over the middle `[start, end)` of the
        /// backing array: each candidate of the first literal, then each gap and literal after it,
        /// retrying from the next candidate when one fails.
        private MethodDefinition defineLiteralGaps(LiteralGaps region)
        {
            List<LiteralSearchKernel> literals = region.literals();
            MethodDefinition firstSearch = defineSearches(literals.subList(0, 1)).getFirst();
            Parameter bytes = arg("bytes", byte[].class);
            Parameter start = arg("start", int.class);
            Parameter end = arg("end", int.class);
            MethodDefinition method = definition.method("matchesMiddle", boolean.class, bytes, start, end)
                    .access(PRIVATE, STATIC);
            CodeBlock.Builder body = method.body();
            Variable searchOffset = body.declare("searchOffset", start);
            Variable match = body.declare(int.class, "match");
            Variable position = body.declare(int.class, "position");
            Variable remaining = null;
            for (int gap : region.codePointGaps()) {
                if (gap > UNROLLED_GAP_CHARACTERS && remaining == null) {
                    remaining = body.declare(int.class, "remaining");
                }
            }
            CodeLabel candidate = body.label("candidate");
            CodeLabel retry = body.label("retry");

            int firstLength = literals.getFirst().literalLength();
            body.mark(candidate);
            body.append(ifReturnFalse(searchOffset.greaterThan(end.subtract(constantInt(firstLength)))));
            body.append(match.set(invokeStatic(firstSearch, bytes, searchOffset, end)));
            body.append(ifReturnFalse(match.lessThan(constantInt(0))));
            body.append(position.set(match.add(constantInt(firstLength))));
            for (int literalIndex = 1; literalIndex < literals.size(); literalIndex++) {
                int gap = region.codePointGaps()[literalIndex - 1];
                if (gap <= UNROLLED_GAP_CHARACTERS) {
                    for (int character = 0; character < gap; character++) {
                        body.append(ifThenJump(position.greaterThanOrEqual(end), retry));
                        body.append(stepCharacter(bytes, position, end));
                    }
                }
                else {
                    CodeLabel step = body.label(nextLabel("step"));
                    CodeLabel stepped = body.label(nextLabel("stepped"));
                    body.append(remaining.set(constantInt(gap)));
                    body.mark(step);
                    body.append(ifThenJump(remaining.equal(constantInt(0)), stepped));
                    body.append(ifThenJump(position.greaterThanOrEqual(end), retry));
                    body.append(stepCharacter(bytes, position, end));
                    body.append(remaining.set(remaining.subtract(constantInt(1))));
                    body.jump(step);
                    body.mark(stepped);
                }
                byte[] literal = literals.get(literalIndex).literal();
                body.append(ifThenJump(position.greaterThan(end.subtract(constantInt(literal.length))), retry));
                body.append(ifThenJump(literalDiffers(bytes, position, literal), retry));
                body.append(position.set(position.add(constantInt(literal.length))));
            }
            body.ret(constantTrue());

            body.mark(retry);
            body.append(searchOffset.set(match.add(constantInt(1))));
            body.jump(candidate);
            return method;
        }

        /// A bit-parallel shift-and automaton equivalent to `TrinoLikeWildcardMatcher.matches`
        /// over the middle `[start, end)` of the backing array. Bit `s` of the state
        /// words is set when the matcher can be in state `s`; state 0 starts, and the state
        /// after the last position accepts. Each character keeps the states that loop on any
        /// character and advances each state whose position matches the character by one bit,
        /// carrying between words. A position matches its code point, and a `_` position
        /// matches any character; a malformed character has no code point, so it matches only
        /// `_` positions. The match fails once no state remains, succeeds at the first
        /// accepting character unless the middle must end at the accepting state, and otherwise
        /// succeeds when the middle ends in it.
        private MethodDefinition defineWildcard(Wildcard region)
        {
            int[] positions = region.positions();
            boolean[] loopback = region.loopback();
            Parameter bytes = arg("bytes", byte[].class);
            Parameter start = arg("start", int.class);
            Parameter end = arg("end", int.class);
            MethodDefinition method = definition.method("matchesMiddle", boolean.class, bytes, start, end)
                    .access(PRIVATE, STATIC);
            CodeBlock.Builder body = method.body();
            if (isExactUnderscoreRun(region)) {
                if (positions.length == 1) {
                    // One _ is one character, without a loop, as TrinoLikeWildcardMatcher.matches
                    // checks it: with one profiled character width, C2 makes the loop below a
                    // counted loop, and its range check setup costs more than the character.
                    body.ret(start.lessThan(end).and(start.add(invokeStatic(TrinoLikeKernelSupport.class, "characterWidth", int.class, bytes, start, end)).equal(end)));
                    return method;
                }
                Variable position = body.declare("position", start);
                // A longer run of _ steps over its characters as a gap of LiteralGaps does: up to
                // UNROLLED_GAP_CHARACTERS without a loop, for the same reason as one _.
                if (positions.length <= UNROLLED_GAP_CHARACTERS) {
                    for (int character = 0; character < positions.length; character++) {
                        body.append(ifReturnFalse(position.greaterThanOrEqual(end)));
                        body.append(stepCharacter(bytes, position, end));
                    }
                }
                else {
                    Variable remaining = body.declare("remaining", constantInt(positions.length));
                    CodeLabel step = body.label("step");
                    CodeLabel stepped = body.label("stepped");
                    body.mark(step);
                    body.append(ifThenJump(remaining.equal(constantInt(0)), stepped));
                    body.append(ifReturnFalse(position.greaterThanOrEqual(end)));
                    body.append(stepCharacter(bytes, position, end));
                    body.append(remaining.set(remaining.subtract(constantInt(1))));
                    body.jump(step);
                    body.mark(stepped);
                }
                body.ret(position.equal(end));
                return method;
            }

            int acceptState = positions.length;
            int words = acceptState / Long.SIZE + 1;
            long[] anyMasks = new long[words];
            long[] loopMasks = new long[words];
            Map<Integer, long[]> codePointMasks = new LinkedHashMap<>();
            for (int state = 0; state < positions.length; state++) {
                if (positions[state] == MATCH_ANY) {
                    anyMasks[state / Long.SIZE] |= 1L << state;
                }
            }
            for (int state = 0; state < positions.length; state++) {
                if (positions[state] != MATCH_ANY) {
                    codePointMasks.computeIfAbsent(positions[state], _ -> anyMasks.clone())[state / Long.SIZE] |= 1L << state;
                }
            }
            for (int state = 0; state <= acceptState; state++) {
                if (loopback[state]) {
                    loopMasks[state / Long.SIZE] |= 1L << state;
                }
            }
            boolean nonAsciiCodePoints = codePointMasks.keySet().stream().anyMatch(codePoint -> codePoint >= 0x80);

            Variable position = body.declare("position", start);
            Variable[] states = new Variable[words];
            Variable[] masks = new Variable[words];
            for (int word = 0; word < words; word++) {
                states[word] = body.declare("states" + word, constantLong(word == 0 ? 1 : 0));
                masks[word] = body.declare(long.class, "mask" + word);
            }
            Variable advanced = body.declare(long.class, "advanced");
            Variable carry = words > 1 ? body.declare(long.class, "carry") : null;
            // The class compiler plans an expression recursively, so one expression ORing every
            // word would nest as deeply as there are words; the words accumulate here instead.
            Variable anyState = words > 1 ? body.declare(long.class, "anyState") : null;
            Variable codePoint = body.declare(int.class, "codePoint");
            Variable width = body.declare(int.class, "width");
            CodeLabel character = body.label("character");
            CodeLabel finish = body.label("finish");

            body.mark(character);
            body.append(ifThenJump(position.greaterThanOrEqual(end), finish));
            // An ASCII byte is its own code point. Without a non-ASCII code point in the pattern,
            // the negative byte that leads any other character selects no code point.
            body.append(codePoint.set(bytes.getElement(position).cast(int.class)));
            CodeBlock.Builder nonAscii = CodeBlock.blockBuilder()
                    .append(width.set(invokeStatic(TrinoLikeKernelSupport.class, "characterWidth", int.class, bytes, position, end)));
            if (nonAsciiCodePoints) {
                nonAscii.append(codePoint.set(invokeStatic(TrinoLikeKernelSupport.class, "nonAsciiCodePoint", int.class, bytes, position, width)));
            }
            nonAscii.append(position.set(position.add(width)));
            body.append(IfStatement.builder()
                    .condition(codePoint.greaterThanOrEqual(constantInt(0)))
                    .then(position.set(position.add(constantInt(1))))
                    .otherwise(nonAscii.build())
                    .build());

            for (int word = 0; word < words; word++) {
                body.append(masks[word].set(constantLong(anyMasks[word])));
            }
            if (!codePointMasks.isEmpty()) {
                SwitchStatement.Builder select = SwitchStatement.builder()
                        .description("positions that match the character")
                        .expression(codePoint);
                codePointMasks.forEach((value, codePointMask) -> {
                    CodeBlock.Builder assign = CodeBlock.blockBuilder();
                    for (int word = 0; word < words; word++) {
                        if (codePointMask[word] != anyMasks[word]) {
                            assign.append(masks[word].set(constantLong(codePointMask[word])));
                        }
                    }
                    select.caseValue(value, assign.build());
                });
                body.append(select.build());
            }

            for (int word = 0; word < words; word++) {
                Variable state = states[word];
                body.append(advanced.set(state.bitwiseAnd(masks[word])));
                BytecodeExpression next = advanced.shiftLeft(constantInt(1));
                if (word > 0) {
                    next = next.bitwiseOr(carry.shiftRightUnsigned(constantInt(Long.SIZE - 1)));
                }
                if (loopMasks[word] != 0) {
                    next = state.bitwiseAnd(constantLong(loopMasks[word])).bitwiseOr(next);
                }
                body.append(state.set(next));
                if (word < words - 1) {
                    body.append(carry.set(advanced));
                }
                if (anyState != null) {
                    body.append(anyState.set(word == 0 ? state : anyState.bitwiseOr(state)));
                }
            }
            body.append(ifReturnFalse((anyState == null ? states[0] : anyState).equal(constantLong(0))));
            BytecodeExpression accepted = states[acceptState / Long.SIZE]
                    .bitwiseAnd(constantLong(1L << acceptState))
                    .notEqual(constantLong(0));
            if (!region.exact()) {
                body.append(IfStatement.builder()
                        .condition(accepted)
                        .then(constantTrue().ret())
                        .build());
            }
            body.jump(character);

            body.mark(finish);
            body.ret(region.exact() ? accepted : constantFalse());
            return method;
        }

        /// Defines a search method for each of `literals`, numbered in order: a copy of
        /// `LiteralSearchKernel.findSingleByte` for a one-byte literal, with a method that
        /// copies `findSingleByteTail` to finish it, and for a literal of two or more bytes, a
        /// copy of `LiteralSearchKernel.skipToContainsCandidate` with a method that copies
        /// `verifyContainsCandidates` to verify its candidates. A search takes the backing array
        /// and the absolute range to search, and returns the absolute position of the first
        /// occurrence or `-1`.
        private List<MethodDefinition> defineSearches(List<LiteralSearchKernel> literals)
        {
            List<MethodDefinition> searches = new ArrayList<>();
            for (LiteralSearchKernel literal : literals) {
                Parameter bytes = arg("bytes", byte[].class);
                Parameter start = arg("start", int.class);
                Parameter end = arg("end", int.class);
                MethodDefinition method = definition.method("find" + searches.size(), int.class, bytes, start, end)
                        .access(PRIVATE, STATIC);
                CodeBlock.Builder body = method.body();
                byte[] literalBytes = literal.literal();
                body.append(IfStatement.builder()
                        .condition(end.subtract(start).lessThan(constantInt(literalBytes.length)))
                        .then(constantInt(-1).ret())
                        .build());
                if (literalBytes.length == 1) {
                    MethodDefinition findTail = defineFindTail(searches.size(), literalBytes[0]);
                    emitFindSingleByte(body, bytes, start, end, literalBytes[0], findTail);
                }
                else {
                    // Each search splits its loop as the interpreter's searches do: a word scan
                    // that makes no call until it finds a possible candidate, and a separate
                    // method that verifies candidates from there.
                    MethodDefinition verifyCandidates = defineVerifyCandidates(searches.size(), literalBytes, literal.prefixShifts());
                    emitSkipToCandidate(body, bytes, start, end, literalBytes, verifyCandidates);
                }
                searches.add(method);
            }
            return searches;
        }

        /// A copy of `LiteralSearchKernel.findSingleByte`, two words at a time, which returns
        /// `findTail` from where the word loop ends. The word loop reads LOW_BITS from
        /// [#lowBitsField].
        private void emitFindSingleByte(CodeBlock.Builder body, Parameter bytes, Parameter start, Parameter end, byte target, MethodDefinition findTail)
        {
            long broadcast = broadcast(target);
            Variable position = body.declare("position", start);
            Variable wordEnd = body.declare("wordEnd", start.add(end.subtract(start)
                    .divide(constantInt(2 * Long.BYTES))
                    .multiply(constantInt(2 * Long.BYTES))));
            Variable lowBits = body.declare("lowBits", getStatic(lowBitsField()));
            Variable firstMatches = body.declare(long.class, "firstMatches");
            Variable secondMatches = body.declare(long.class, "secondMatches");
            Variable difference = body.declare(long.class, "difference");
            CodeLabel word = body.label("word");
            CodeLabel tail = body.label("tail");

            body.mark(word);
            body.append(ifThenJump(position.greaterThanOrEqual(wordEnd), tail));
            body.append(difference.set(readLong(bytes, position).bitwiseXor(constantLong(broadcast))));
            body.append(firstMatches.set(zeroByteMask(difference, lowBits)));
            body.append(difference.set(readLong(bytes, position.add(constantInt(Long.BYTES))).bitwiseXor(constantLong(broadcast))));
            body.append(secondMatches.set(zeroByteMask(difference, lowBits)));
            body.append(IfStatement.builder()
                    .condition(firstMatches.bitwiseOr(secondMatches).notEqual(constantLong(0)))
                    .then(CodeBlock.block(
                            IfStatement.builder()
                                    .condition(firstMatches.notEqual(constantLong(0)))
                                    .then(position.add(firstByte(firstMatches)).ret())
                                    .build(),
                            position.add(constantInt(Long.BYTES)).add(firstByte(secondMatches)).ret()))
                    .build());
            body.append(position.set(position.add(constantInt(2 * Long.BYTES))));
            body.jump(word);

            body.mark(tail);
            body.append(invokeStatic(findTail, bytes, start, position, end).ret());
        }

        /// Defines the method that finishes the search of a one-byte literal, numbered as its
        /// search, which takes the backing array, the start of the search, the position where its
        /// word loop ended, and the end of the search. Callers inline the search only while it fits
        /// C2's 325-byte FreqInlineSize, so the finish lives in its own method.
        private MethodDefinition defineFindTail(int index, byte target)
        {
            Parameter bytes = arg("bytes", byte[].class);
            Parameter start = arg("start", int.class);
            Parameter tailStart = arg("tailStart", int.class);
            Parameter end = arg("end", int.class);
            MethodDefinition method = definition.method("findTail" + index, int.class, bytes, start, tailStart, end)
                    .access(PRIVATE, STATIC);
            emitFindTail(method.body(), bytes, start, tailStart, end, target);
            return method;
        }

        /// A copy of `LiteralSearchKernel.findSingleByteTail`, which finishes the search from
        /// `tailStart`, where its word loop ended.
        private static void emitFindTail(CodeBlock.Builder body, Parameter bytes, Parameter start, Parameter tailStart, Parameter end, byte target)
        {
            long broadcast = broadcast(target);
            Variable position = body.declare("position", tailStart);
            Variable matches = body.declare(long.class, "matches");
            Variable difference = body.declare(long.class, "difference");
            CodeLabel tailByte = body.label("tailByte");

            // Up to 15 bytes remain. As in LiteralSearchKernel, a range of at least eight bytes
            // searches a word at the position when more than eight remain, then the word ending at
            // the range end; its lowest set bit is the first match.
            body.append(ifThenJump(end.subtract(start).lessThan(constantInt(Long.BYTES)), tailByte));
            body.append(IfStatement.builder()
                    .condition(end.subtract(position).greaterThan(constantInt(Long.BYTES)))
                    .then(CodeBlock.block(
                            difference.set(readLong(bytes, position).bitwiseXor(constantLong(broadcast))),
                            matches.set(zeroByteMask(difference, constantLong(LOW_BITS))),
                            IfStatement.builder()
                                    .condition(matches.notEqual(constantLong(0)))
                                    .then(position.add(firstByte(matches)).ret())
                                    .build()))
                    .build());
            body.append(IfStatement.builder()
                    .condition(position.greaterThanOrEqual(end))
                    .then(constantInt(-1).ret())
                    .build());
            body.append(position.set(end.subtract(constantInt(Long.BYTES))));
            body.append(difference.set(readLong(bytes, position).bitwiseXor(constantLong(broadcast))));
            body.append(matches.set(zeroByteMask(difference, constantLong(LOW_BITS))));
            body.append(IfStatement.builder()
                    .condition(matches.notEqual(constantLong(0)))
                    .then(position.add(firstByte(matches)).ret())
                    .build());
            body.append(constantInt(-1).ret());

            body.mark(tailByte);
            body.append(IfStatement.builder()
                    .condition(position.greaterThanOrEqual(end))
                    .then(constantInt(-1).ret())
                    .build());
            body.append(IfStatement.builder()
                    .condition(bytes.getElement(position).cast(int.class).equal(constantInt(target)))
                    .then(position.ret())
                    .build());
            body.append(position.set(position.add(constantInt(1))));
            body.jump(tailByte);
        }

        /// A copy of `LiteralSearchKernel.verifyContainsCandidates`: possible candidates
        /// selected by the first-and-last-byte masks, verified in order, with the same KMP handoff
        /// rule. Verification begins at `verifyStart`, where the word scan found the first
        /// candidate, but the words and the KMP handoff count from `start`, because the bytes
        /// skipped count as covered. The word loop reads LOW_BITS and the literal's broadcasts as the
        /// scan does.
        private void emitVerifyCandidates(CodeBlock.Builder body, Parameter bytes, Parameter start, Parameter verifyStart, Parameter end, byte[] literal, int[] prefixShifts)
        {
            int length = literal.length;
            int backOffset = length - 1;
            Variable position = body.declare("position", verifyStart);
            Variable wordEnd = body.declare("wordEnd", start.add(end.subtract(start).subtract(constantInt(backOffset))
                    .divide(constantInt(Long.BYTES))
                    .multiply(constantInt(Long.BYTES))));
            Variable lowBits = body.declare("lowBits", getStatic(lowBitsField()));
            BytecodeExpression front = broadcastOperand(body, "front", literal[0]);
            BytecodeExpression back = broadcastOperand(body, "back", literal[backOffset]);
            Variable comparisonEnd = body.declare("comparisonEnd", start.subtract(constantInt(CANDIDATE_COMPARISON_BUDGET)));
            Variable candidates = body.declare(long.class, "candidates");
            Variable frontDifference = body.declare(long.class, "frontDifference");
            Variable backDifference = body.declare(long.class, "backDifference");
            Variable candidate = body.declare(int.class, "candidate");
            Variable matchedLength = body.declare(int.class, "matchedLength");
            CodeLabel word = body.label("word");
            CodeLabel nextCandidate = body.label("nextCandidate");
            CodeLabel nextWord = body.label("nextWord");
            CodeLabel tail = body.label("tail");
            CodeLabel tailCandidate = body.label("tailCandidate");
            CodeLabel nextTailCandidate = body.label("nextTailCandidate");

            body.mark(word);
            body.append(ifThenJump(position.greaterThanOrEqual(wordEnd), tail));
            body.append(frontDifference.set(readLong(bytes, position).bitwiseXor(front)));
            body.append(backDifference.set(readLong(bytes, position.add(constantInt(backOffset))).bitwiseXor(back)));
            body.append(candidates.set(bothZeroByteMask(frontDifference, backDifference, lowBits)));
            body.mark(nextCandidate);
            body.append(ifThenJump(candidates.equal(constantLong(0)), nextWord));
            body.append(candidate.set(position.add(firstByte(candidates))));
            emitVerifyCandidate(body, bytes, end, candidate, matchedLength, comparisonEnd, literal, prefixShifts);
            body.append(candidates.set(candidates.bitwiseAnd(candidates.subtract(constantLong(1)))));
            body.jump(nextCandidate);
            body.mark(nextWord);
            body.append(position.set(position.add(constantInt(Long.BYTES))));
            body.jump(word);

            body.mark(tail);
            Variable candidateEnd = body.declare("candidateEnd", end.subtract(constantInt(backOffset)));
            body.mark(tailCandidate);
            body.append(IfStatement.builder()
                    .condition(position.greaterThanOrEqual(candidateEnd))
                    .then(constantInt(-1).ret())
                    .build());
            body.append(ifThenJump(bytes.getElement(position).cast(int.class).notEqual(constantInt(literal[0])), nextTailCandidate));
            body.append(ifThenJump(bytes.getElement(position.add(constantInt(backOffset))).cast(int.class).notEqual(constantInt(literal[backOffset])), nextTailCandidate));
            body.append(candidate.set(position));
            emitVerifyCandidate(body, bytes, end, candidate, matchedLength, comparisonEnd, literal, prefixShifts);
            body.mark(nextTailCandidate);
            body.append(position.set(position.add(constantInt(1))));
            body.jump(tailCandidate);
        }

        /// A copy of `LiteralSearchKernel.skipToContainsCandidate`, the word scan of a
        /// search: skips to the first word, or tail position, holding a possible candidate, and
        /// returns `verifyCandidates` from there. The scan makes no call until it finds a
        /// possible candidate and has no inner loop, so C2 keeps it innermost and unrolls it. After
        /// at least one word it finishes with one word ending at the last candidate; a search of
        /// fewer than eight candidates checks them one at a time. It reads LOW_BITS from
        /// [#lowBitsField], and the literal's broadcasts as [#broadcastOperand] provides them.
        private void emitSkipToCandidate(CodeBlock.Builder body, Parameter bytes, Parameter start, Parameter end, byte[] literal, MethodDefinition verifyCandidates)
        {
            int backOffset = literal.length - 1;
            Variable position = body.declare("position", start);
            Variable wordEnd = body.declare("wordEnd", start.add(end.subtract(start).subtract(constantInt(backOffset))
                    .divide(constantInt(Long.BYTES))
                    .multiply(constantInt(Long.BYTES))));
            Variable lowBits = body.declare("lowBits", getStatic(lowBitsField()));
            BytecodeExpression front = broadcastOperand(body, "front", literal[0]);
            BytecodeExpression back = broadcastOperand(body, "back", literal[backOffset]);
            Variable frontDifference = body.declare(long.class, "frontDifference");
            Variable backDifference = body.declare(long.class, "backDifference");
            CodeLabel word = body.label("word");
            CodeLabel tail = body.label("tail");
            CodeLabel tailCandidate = body.label("tailCandidate");
            CodeLabel nextTailCandidate = body.label("nextTailCandidate");

            body.mark(word);
            body.append(ifThenJump(position.greaterThanOrEqual(wordEnd), tail));
            body.append(frontDifference.set(readLong(bytes, position).bitwiseXor(front)));
            body.append(backDifference.set(readLong(bytes, position.add(constantInt(backOffset))).bitwiseXor(back)));
            body.append(IfStatement.builder()
                    .condition(bothZeroByteMask(frontDifference, backDifference, lowBits).notEqual(constantLong(0)))
                    .then(invokeStatic(verifyCandidates, bytes, start, position, end).ret())
                    .build());
            body.append(position.set(position.add(constantInt(Long.BYTES))));
            body.jump(word);

            body.mark(tail);
            Variable candidateEnd = body.declare("candidateEnd", end.subtract(constantInt(backOffset)));
            // As in LiteralSearchKernel, after at least one word, search the word ending at the last
            // candidate; it starts at or after the search start, flags no candidate it shares with
            // scanned words, and verification rejects a false one among its new candidates.
            body.append(ifThenJump(position.lessThanOrEqual(start), tailCandidate));
            body.append(IfStatement.builder()
                    .condition(position.greaterThanOrEqual(candidateEnd))
                    .then(constantInt(-1).ret())
                    .build());
            body.append(position.set(candidateEnd.subtract(constantInt(Long.BYTES))));
            body.append(frontDifference.set(readLong(bytes, position).bitwiseXor(front)));
            body.append(backDifference.set(readLong(bytes, position.add(constantInt(backOffset))).bitwiseXor(back)));
            body.append(IfStatement.builder()
                    .condition(bothZeroByteMask(frontDifference, backDifference, lowBits).notEqual(constantLong(0)))
                    .then(invokeStatic(verifyCandidates, bytes, start, position, end).ret())
                    .build());
            body.append(constantInt(-1).ret());

            body.mark(tailCandidate);
            body.append(IfStatement.builder()
                    .condition(position.greaterThanOrEqual(candidateEnd))
                    .then(constantInt(-1).ret())
                    .build());
            body.append(ifThenJump(bytes.getElement(position).cast(int.class).notEqual(constantInt(literal[0])), nextTailCandidate));
            body.append(ifThenJump(bytes.getElement(position.add(constantInt(backOffset))).cast(int.class).notEqual(constantInt(literal[backOffset])), nextTailCandidate));
            body.append(invokeStatic(verifyCandidates, bytes, start, position, end).ret());
            body.mark(nextTailCandidate);
            body.append(position.set(position.add(constantInt(1))));
            body.jump(tailCandidate);
        }

        /// Returns the static field holding LOW_BITS, declaring it on first use. On aarch64 C2
        /// cannot encode -LOW_BITS as an immediate, and rebuilt the constant with four instructions
        /// every word; read from the field, it stays in a register.
        private FieldDefinition lowBitsField()
        {
            return constantField("lowBits", LOW_BITS);
        }

        /// Returns `value` in every byte, for a first-and-last-byte search to compare words
        /// with. On aarch64 the search reads it once from a static field into a local named
        /// `name`, as it reads LOW_BITS. Elsewhere it is a constant. "Generated Trino LIKE
        /// Kernels" in REGULATOR_DECISIONS.md explains the trade-off on each architecture.
        private BytecodeExpression broadcastOperand(CodeBlock.Builder body, String name, byte value)
        {
            if (!aarch64) {
                return constantLong(broadcast(value));
            }
            return body.declare(name, getStatic(broadcastField(value)));
        }

        /// Returns the static field holding `value` in every byte, declaring it on first use.
        private FieldDefinition broadcastField(byte value)
        {
            return constantField("broadcast" + HexFormat.of().toHexDigits(value), broadcast(value));
        }

        /// Returns the static field named `name`, declaring it on first use. The field is not
        /// final, so C2 reads it rather than folding it; the class initializer sets it.
        private FieldDefinition constantField(String name, long value)
        {
            ConstantField constant = constantFields.computeIfAbsent(name, _ -> new ConstantField(
                    definition.field(name, long.class)
                            .access(PRIVATE, STATIC)
                            .build(),
                    value));
            return constant.field();
        }

        /// Defines the method that verifies the candidates of a search, numbered as its search,
        /// which takes the backing array, the start of the search, the position to verify from,
        /// and the end of the search.
        private MethodDefinition defineVerifyCandidates(int index, byte[] literal, int[] prefixShifts)
        {
            Parameter bytes = arg("bytes", byte[].class);
            Parameter start = arg("start", int.class);
            Parameter verifyStart = arg("verifyStart", int.class);
            Parameter end = arg("end", int.class);
            MethodDefinition method = definition.method("verifyCandidates" + index, int.class, bytes, start, verifyStart, end)
                    .access(PRIVATE, STATIC);
            emitVerifyCandidates(method.body(), bytes, start, verifyStart, end, literal, prefixShifts);
            return method;
        }

        /// Returns `candidate` when the whole literal occurs there. Otherwise adds the matched
        /// bytes and the mismatch to `comparisonEnd` and, once that passes the candidate,
        /// returns the KMP search from the next position.
        private void emitVerifyCandidate(
                CodeBlock.Builder body,
                Parameter bytes,
                Parameter end,
                Variable candidate,
                Variable matchedLength,
                Variable comparisonEnd,
                byte[] literal,
                int[] prefixShifts)
        {
            int length = literal.length;
            if (length <= INLINE_LITERAL_BYTES) {
                CodeLabel compared = body.label(nextLabel("compared"));
                for (int index = 0; index < length; index++) {
                    body.append(matchedLength.set(constantInt(index)));
                    body.append(ifThenJump(
                            bytes.getElement(candidate.add(constantInt(index))).cast(int.class).notEqual(constantInt(literal[index])),
                            compared));
                }
                body.append(matchedLength.set(constantInt(length)));
                body.mark(compared);
            }
            else {
                body.append(matchedLength.set(invokeStatic(
                        TrinoLikeKernelSupport.class,
                        "matchingPrefixLength",
                        int.class,
                        bytes,
                        candidate,
                        boundConstant(literal, byte[].class))));
            }
            body.append(IfStatement.builder()
                    .condition(matchedLength.equal(constantInt(length)))
                    .then(candidate.ret())
                    .build());
            body.append(comparisonEnd.set(comparisonEnd.add(matchedLength).add(constantInt(1))));
            body.append(IfStatement.builder()
                    .condition(comparisonEnd.greaterThan(candidate))
                    .then(invokeStatic(
                            TrinoLikeKernelSupport.class,
                            "findKmp",
                            int.class,
                            bytes,
                            candidate.add(constantInt(1)),
                            end,
                            boundConstant(literal, byte[].class),
                            boundConstant(prefixShifts, int[].class)).ret())
                    .build());
        }

        private String nextLabel(String name)
        {
            return name + labels++;
        }

        private record ConstantField(FieldDefinition field, long value) {}
    }

    /// Returns true when `literal` does not occur at `position`, which leaves room for
    /// it, with the comparisons of `LiteralMatchKernel.matchesShortLiteralAt` for a short literal.
    private static BytecodeExpression literalDiffers(BytecodeExpression bytes, Variable position, byte[] literal)
    {
        int length = literal.length;
        if (length > INLINE_LITERAL_BYTES) {
            return invokeStatic(
                    Arrays.class,
                    "equals",
                    boolean.class,
                    bytes,
                    position,
                    position.add(constantInt(length)),
                    boundConstant(literal, byte[].class),
                    constantInt(0),
                    constantInt(length))
                    .not();
        }
        int width = LiteralMatchKernel.shortLiteralWidth(length);
        int lastOffset = length - width;
        if (width == 1) {
            return bytes.getElement(position).cast(int.class).notEqual(constantInt(literal[0]));
        }
        String read = switch (width) {
            case 2 -> "readShort";
            case 4 -> "readInt";
            case 8 -> "readLong";
            default -> throw new IllegalStateException("unexpected literal width: " + width);
        };
        boolean wide = width == Long.BYTES;
        Class<?> type = wide ? long.class : int.class;
        BytecodeExpression first = wide ? constantLong(readLong(literal, 0)) : constantInt(readInt(literal, 0, width));
        BytecodeExpression zero = wide ? constantLong(0) : constantInt(0);
        BytecodeExpression firstRead = invokeStatic(TrinoLikeKernelSupport.class, read, type, bytes, position);
        if (lastOffset == 0) {
            return firstRead.notEqual(first);
        }
        BytecodeExpression last = wide ? constantLong(readLong(literal, lastOffset)) : constantInt(readInt(literal, lastOffset, width));
        BytecodeExpression lastRead = invokeStatic(TrinoLikeKernelSupport.class, read, type, bytes, position.add(constantInt(lastOffset)));
        return firstRead.bitwiseXor(first).bitwiseOr(lastRead.bitwiseXor(last)).notEqual(zero);
    }

    private static int readInt(byte[] literal, int offset, int width)
    {
        return width == Short.BYTES ? TrinoLikeKernelSupport.readShort(literal, offset) : TrinoLikeKernelSupport.readInt(literal, offset);
    }

    private static long readLong(byte[] literal, int offset)
    {
        return TrinoLikeKernelSupport.readLong(literal, offset);
    }

    /// Steps `position` over one character of the width `LiteralGapMatcher` reads with
    /// `Utf8.characterWidth`, stepping an ASCII byte inline rather than by that call.
    private static IfStatement stepCharacter(BytecodeExpression bytes, Variable position, BytecodeExpression end)
    {
        return IfStatement.builder()
                .condition(bytes.getElement(position).cast(int.class).greaterThanOrEqual(constantInt(0)))
                .then(position.set(position.add(constantInt(1))))
                .otherwise(position.set(position.add(invokeStatic(TrinoLikeKernelSupport.class, "characterWidth", int.class, bytes, position, end))))
                .build();
    }

    private static BytecodeExpression readLong(BytecodeExpression bytes, BytecodeExpression position)
    {
        return invokeStatic(TrinoLikeKernelSupport.class, "readLong", long.class, bytes, position);
    }

    private static long broadcast(byte value)
    {
        return (value & 0xFFL) * LOW_BITS;
    }

    /// The high bit of each zero byte of `value`, as `LiteralSearchKernel.zeroByteMask`
    /// computes it, including the bits it sets above the lowest zero byte.
    ///
    /// Emitted as `(value - LOW_BITS) & ~(value | ~HIGH_BITS)`, which has the same bits. The
    /// scans XOR a constant into `value`, and C2 folds `~(input ^ constant)` into a
    /// second XOR, which costs an extra instruction per word and loses the and-not; this form
    /// keeps it. `lowBits` holds LOW_BITS: the word loop's local read from the field, or the
    /// constant in the finish, which runs once per search.
    private static BytecodeExpression zeroByteMask(Variable value, BytecodeExpression lowBits)
    {
        return value.subtract(lowBits)
                .bitwiseAnd(value.bitwiseOr(constantLong(~HIGH_BITS)).bitwiseXor(constantLong(-1)));
    }

    /// `zeroByteMask(first, lowBits) & zeroByteMask(second, lowBits)`, the bytes that are zero in
    /// both, including the bits each sets above its lowest zero byte, in one expression with a
    /// single and-not, for the same reason as [#zeroByteMask]. `lowBits` holds LOW_BITS.
    private static BytecodeExpression bothZeroByteMask(Variable first, Variable second, Variable lowBits)
    {
        return first.subtract(lowBits)
                .bitwiseAnd(second.subtract(lowBits))
                .bitwiseAnd(first.bitwiseOr(second).bitwiseXor(constantLong(-1)))
                .bitwiseAnd(constantLong(HIGH_BITS));
    }

    /// The byte index of the lowest set bit of a little-endian mask.
    private static BytecodeExpression firstByte(Variable mask)
    {
        return invokeStatic(Long.class, "numberOfTrailingZeros", int.class, mask).shiftRightUnsigned(constantInt(3));
    }

    private static IfStatement ifReturnFalse(BytecodeExpression condition)
    {
        return IfStatement.builder()
                .condition(condition)
                .then(constantFalse().ret())
                .build();
    }

    private static IfStatement ifThenJump(BytecodeExpression condition, CodeLabel target)
    {
        return IfStatement.builder()
                .condition(condition)
                .then(CodeBlock.blockBuilder().jump(target).build())
                .build();
    }
}
