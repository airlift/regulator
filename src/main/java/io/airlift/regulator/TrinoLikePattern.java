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

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.airlift.regulator.TrinoLikeParser.Any;
import io.airlift.regulator.TrinoLikeParser.Element;
import io.airlift.regulator.TrinoLikeParser.Literal;
import io.airlift.regulator.TrinoLikeParser.ZeroOrMore;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

import static io.airlift.regulator.TrinoBatchSupport.batchRowCount;
import static io.airlift.regulator.TrinoBatchSupport.checkBatchPositions;
import static io.airlift.regulator.TrinoBatchSupport.checkBatchRange;
import static io.airlift.regulator.TrinoBatchSupport.checkFilterOutput;
import static io.airlift.regulator.TrinoBatchSupport.checkMatchesOutput;
import static java.util.Objects.requireNonNull;

/// A compiled Trino SQL LIKE pattern over UTF-8 bytes.
///
/// The pattern syntax and matching on valid UTF-8 follow Trino's SQL execution path, with one
/// exception: a supplementary literal always matches itself, so `%😀_%` matches
/// `😀x` here but not in Trino's SQL path. A pattern that is not valid UTF-8 throws
/// [TrinoLikePatternSyntaxException], while Trino accepts it. Malformed input matches as if
/// each maximal invalid subpart had been replaced by U+FFFD, so it is one character that only
/// `_` or `%` consumes. This is intentionally a separate frontend from [Re2];
/// LIKE is not treated as a regex dialect.
public sealed class TrinoLikePattern
        permits TrinoLikePattern.CompiledTrinoLikePattern
{
    private static final byte EMPTY = 0;
    private static final byte EQUALS = 1;
    private static final byte STARTS_WITH = 2;
    private static final byte ENDS_WITH = 3;
    private static final byte CONTAINS = 4;
    private static final byte ORDERED_LITERALS = 5;
    private static final byte TRINO_WILDCARD = 6;
    private static final byte LITERAL_GAPS = 7;
    private static final byte SHORT_EQUALS = 8;
    private static final byte SHORT_STARTS_WITH = 9;
    private static final byte SHORT_ENDS_WITH = 10;
    private static final Slice PERCENT = Slices.utf8Slice("%");
    // Whether this JVM runs on aarch64. Generated LIKE picks how its literal searches hold their
    // constants by architecture. See "Generated Trino LIKE Kernels" in REGULATOR_DECISIONS.md.
    static final boolean AARCH64 = "aarch64".equals(System.getProperty("os.arch"));

    enum Plan
    {
        EMPTY,
        EQUALS,
        STARTS_WITH,
        ENDS_WITH,
        CONTAINS,
        ORDERED_LITERALS,
        TRINO_WILDCARD,
        LITERAL_GAPS,
    }

    /// Mutable compilation options. Compilation snapshots every option, so later changes do not
    /// affect an existing [TrinoLikePattern]. Options instances are not thread-safe.
    public static final class Options
    {
        private OptionalInt escape = OptionalInt.empty();
        private boolean generateBytecode;
        private boolean aarch64 = AARCH64;

        private Options() {}

        public static Options defaults()
        {
            return new Options();
        }

        OptionalInt escape()
        {
            return escape;
        }

        /// Sets the escape character, which makes the `%`, `_`, or escape character after it
        /// literal. The escape must be a Unicode scalar value, a code point other than a
        /// surrogate, because no valid UTF-8 pattern can contain a surrogate. Only `%`, `_`, or
        /// the escape itself may follow the escape in a pattern; otherwise compile throws a
        /// [TrinoLikePatternSyntaxException]. A pattern has no escape character by default.
        public Options setEscape(int escapeCodePoint)
        {
            if (!Character.isValidCodePoint(escapeCodePoint) || (escapeCodePoint >= Character.MIN_SURROGATE && escapeCodePoint <= Character.MAX_SURROGATE)) {
                throw new IllegalArgumentException("escapeCodePoint must be a Unicode scalar value: " + escapeCodePoint);
            }
            escape = OptionalInt.of(escapeCodePoint);
            return this;
        }

        /// Removes the escape character, so `%` and `_` are always wildcards.
        public Options clearEscape()
        {
            escape = OptionalInt.empty();
            return this;
        }

        boolean generateBytecode()
        {
            return generateBytecode;
        }

        /// When enabled, compilation generates a hidden class for the pattern, so
        /// [TrinoLikePattern#matches(Slice)] and the batch loops of `filterBatch` and
        /// `matchesBatch` run dedicated bytecode instead of the interpreted plan. A pattern whose
        /// class cannot be generated compiles as it does without this option. Disabled by default.
        ///
        /// @see TrinoLikePattern#usesGeneratedBytecode()
        public Options setGenerateBytecode(boolean generateBytecode)
        {
            this.generateBytecode = generateBytecode;
            return this;
        }

        boolean aarch64()
        {
            return aarch64;
        }

        /// Generates bytecode as on aarch64 when `aarch64` is true and as on every other
        /// architecture when it is false, whatever this JVM runs on; it takes effect only with
        /// [#setGenerateBytecode(boolean)], and only tests call it.
        Options setAarch64ForTesting(boolean aarch64)
        {
            this.aarch64 = aarch64;
            return this;
        }
    }

    // The private copy of the source, or null for a simple ASCII pattern, whose source
    // pattern() rebuilds from its literal and strategy.
    private final Slice pattern;
    private final int minimumSize;
    private final int maximumSize;
    private final Slice prefix;
    private final Slice suffix;
    private final Matcher matcher;
    private final byte strategy;
    // For a literal strategy's literal of at most 16 bytes, shortLiteralWidth is its word width,
    // and 0 otherwise, shortLiteralLastOffset is where its last word starts, and shortLiteralFirst
    // and shortLiteralLast are its first and last words; see LiteralMatchKernel.matchesShortLiteralAt.
    private final int shortLiteralWidth;
    private final int shortLiteralLastOffset;
    private final long shortLiteralFirst;
    private final long shortLiteralLast;
    // The option values of the compile, which with the source decide equality, including those
    // that change only the generated class, so that a cache keyed on patterns never returns one
    // compiled differently. The hash covers the source and these values, and is computed when the
    // pattern compiles, from the source bytes even where the pattern keeps only its literal.
    private final OptionalInt escape;
    private final boolean generateBytecode;
    private final boolean aarch64;
    private final int hash;

    @SuppressFBWarnings(value = "CT_CONSTRUCTOR_THROW", justification = "The sealed hierarchy permits only a nested non-sealed class, which only its generated hidden class extends")
    private TrinoLikePattern(
            Slice pattern,
            int minimumSize,
            int maximumSize,
            Slice prefix,
            Slice suffix,
            Matcher matcher,
            byte strategy,
            int sourceHash,
            OptionalInt escape,
            boolean generateBytecode,
            boolean aarch64)
    {
        this.pattern = pattern;
        this.minimumSize = minimumSize;
        this.maximumSize = maximumSize;
        this.prefix = requireNonNull(prefix, "prefix is null");
        this.suffix = requireNonNull(suffix, "suffix is null");
        this.matcher = matcher;
        Slice literal = strategy == ENDS_WITH ? suffix : prefix;
        if ((strategy == EQUALS || strategy == STARTS_WITH || strategy == ENDS_WITH) && literal.length() > 0 && literal.length() <= 16) {
            int width = LiteralMatchKernel.shortLiteralWidth(literal.length());
            shortLiteralWidth = width;
            shortLiteralLastOffset = literal.length() - width;
            shortLiteralFirst = LiteralMatchKernel.readShortLiteralWord(literal, 0, width);
            shortLiteralLast = LiteralMatchKernel.readShortLiteralWord(literal, shortLiteralLastOffset, width);
            this.strategy = switch (strategy) {
                case EQUALS -> SHORT_EQUALS;
                case STARTS_WITH -> SHORT_STARTS_WITH;
                case ENDS_WITH -> SHORT_ENDS_WITH;
                default -> throw new IllegalArgumentException("not a literal strategy");
            };
        }
        else {
            shortLiteralWidth = 0;
            shortLiteralLastOffset = 0;
            shortLiteralFirst = 0;
            shortLiteralLast = 0;
            this.strategy = strategy;
        }
        this.escape = requireNonNull(escape, "escape is null");
        this.generateBytecode = generateBytecode;
        this.aarch64 = aarch64;
        int hash = sourceHash;
        hash = 31 * hash + escape.hashCode();
        hash = 31 * hash + Boolean.hashCode(generateBytecode);
        this.hash = 31 * hash + Boolean.hashCode(aarch64);
    }

    /// Compiles a copied snapshot of `pattern` with [Options#defaults()].
    public static TrinoLikePattern compile(Slice pattern)
    {
        return compile(pattern, OptionalInt.empty(), false, AARCH64);
    }

    /// Compiles a copied snapshot of `pattern` and the current option values.
    public static TrinoLikePattern compile(Slice pattern, Options options)
    {
        return compileWithOptions(pattern, options);
    }

    private static TrinoLikePattern compile(Slice pattern, OptionalInt escapeCodePoint, boolean generateBytecode, boolean aarch64)
    {
        requireNonNull(pattern, "pattern is null");
        if (escapeCodePoint.isEmpty()) {
            TrinoLikePattern simplePattern = tryCompileSimpleAscii(pattern, generateBytecode, aarch64);
            if (simplePattern != null) {
                return simplePattern;
            }
        }

        Slice patternCopy = pattern.copy();
        List<Element> elements = TrinoLikeParser.parse(patternCopy, escapeCodePoint);
        int minimumSize = 0;
        int maximumSize = 0;
        boolean unbounded = false;
        boolean hasAny = false;
        for (Element element : elements) {
            switch (element) {
                case Literal literal -> {
                    minimumSize += literal.bytes().length();
                    maximumSize += literal.bytes().length();
                }
                case Any any -> {
                    hasAny = true;
                    minimumSize += any.count();
                    maximumSize += any.count() * 4;
                }
                case ZeroOrMore _ -> unbounded = true;
            }
        }

        Slice prefix = Slices.EMPTY_SLICE;
        Slice suffix = Slices.EMPTY_SLICE;
        int patternStart = 0;
        int patternEnd = elements.size() - 1;
        if (!elements.isEmpty() && elements.getFirst() instanceof Literal literal) {
            prefix = literal.bytes();
            patternStart++;
        }
        if (elements.size() > 1 && elements.getLast() instanceof Literal literal) {
            suffix = literal.bytes();
            patternEnd--;
        }

        boolean exact = true;
        if (patternStart <= patternEnd && elements.get(patternEnd) == ZeroOrMore.INSTANCE) {
            exact = false;
            patternEnd--;
        }

        Matcher matcher = null;
        Plan plan = simplePlan(elements, prefix, suffix);
        if (patternStart <= patternEnd) {
            if (hasAny) {
                LiteralGapMatcher literalGapMatcher = LiteralGapMatcher.analyze(elements, patternStart, patternEnd, exact);
                if (literalGapMatcher != null) {
                    matcher = new LiteralGapPlanMatcher(literalGapMatcher);
                    plan = Plan.LITERAL_GAPS;
                }
                else {
                    matcher = new WildcardMatcher(new TrinoLikeWildcardMatcher(elements, patternStart, patternEnd, exact));
                    plan = Plan.TRINO_WILDCARD;
                }
            }
            else {
                List<Slice> literals = new ArrayList<>();
                for (int elementIndex = patternStart; elementIndex <= patternEnd; elementIndex++) {
                    if (elements.get(elementIndex) instanceof Literal literal) {
                        literals.add(literal.bytes());
                    }
                }
                if (!literals.isEmpty()) {
                    Slice[] literalArray = literals.toArray(Slice[]::new);
                    matcher = literals.size() == 1
                            ? new ContainsMatcher(literalArray[0], exact)
                            : new OrderedMatcher(new OrderedLiteralMatcher(literalArray, exact));
                    plan = literals.size() == 1 ? Plan.CONTAINS : Plan.ORDERED_LITERALS;
                }
            }
        }
        return new TrinoLikePattern(
                patternCopy,
                minimumSize,
                unbounded ? -1 : maximumSize,
                prefix,
                suffix,
                matcher,
                encode(plan),
                patternCopy.hashCode(),
                escapeCodePoint,
                generateBytecode,
                aarch64);
    }

    // A compiled result retains a copy of the literal alone, as pattern() rebuilds the rest.
    private static TrinoLikePattern tryCompileSimpleAscii(Slice pattern, boolean generateBytecode, boolean aarch64)
    {
        int patternLength = pattern.length();
        if (patternLength == 0) {
            return null;
        }

        byte[] bytes = pattern.byteArray();
        int offset = pattern.byteArrayOffset();
        boolean leadingWildcard = bytes[offset] == '%';
        boolean trailingWildcard = bytes[offset + patternLength - 1] == '%';
        int literalStart = leadingWildcard ? 1 : 0;
        int literalEnd = trailingWildcard ? patternLength - 1 : patternLength;
        if (literalStart >= literalEnd) {
            return null;
        }

        for (int index = 0; index < patternLength; index++) {
            byte value = bytes[offset + index];
            if (value < 0 || value == '_' || (value == '%' && index != 0 && index != patternLength - 1)) {
                return null;
            }
        }

        Slice literal = pattern.copy(literalStart, literalEnd - literalStart);
        Slice prefix = Slices.EMPTY_SLICE;
        Slice suffix = Slices.EMPTY_SLICE;
        Matcher matcher = null;
        byte strategy;
        if (!leadingWildcard) {
            prefix = literal;
            strategy = trailingWildcard ? STARTS_WITH : EQUALS;
        }
        else if (!trailingWildcard) {
            suffix = literal;
            strategy = ENDS_WITH;
        }
        else {
            matcher = new ContainsMatcher(literal, false);
            strategy = CONTAINS;
        }
        // Hashes the caller's bytes without caching the hash in its slice; the result keeps only
        // the literal.
        int sourceHash = pattern.hashCode(0, patternLength);
        return new TrinoLikePattern(null, literal.length(), strategy == EQUALS ? literal.length() : -1, prefix, suffix, matcher, strategy, sourceHash, OptionalInt.empty(), generateBytecode, aarch64);
    }

    // TrinoLikeKernelGenerator emits a copy of this method, with matchesComplex, as the entry of a
    // generated pattern; keep the copy in step.
    public boolean matches(Slice input)
    {
        requireNonNull(input, "input is null");
        int length = input.length();
        if (length < minimumSize || (maximumSize >= 0 && length > maximumSize)) {
            return false;
        }
        if (shortLiteralWidth != 0) {
            return LiteralMatchKernel.matchesShortLiteralAt(
                    input,
                    strategy == SHORT_ENDS_WITH ? length - suffix.length() : 0,
                    shortLiteralWidth,
                    shortLiteralLastOffset,
                    shortLiteralFirst,
                    shortLiteralLast);
        }
        return switch (strategy) {
            case EMPTY -> true;
            case EQUALS, STARTS_WITH -> LiteralMatchKernel.matchesAt(input, 0, prefix);
            case ENDS_WITH -> LiteralMatchKernel.matchesAt(input, length - suffix.length(), suffix);
            case CONTAINS, ORDERED_LITERALS, TRINO_WILDCARD, LITERAL_GAPS -> matchesComplex(input, 0, length);
            default -> throw new IllegalStateException("unknown Trino LIKE strategy: " + strategy);
        };
    }

    // TrinoLikeKernelGenerator emits a copy of this method in the entry and the matchesRange of a
    // generated pattern; keep the copies in step. matches(Slice) passes offset 0.
    private boolean matchesComplex(Slice input, int offset, int length)
    {
        if (!startsWith(input, offset, prefix) || !startsWith(input, offset + length - suffix.length(), suffix)) {
            return false;
        }
        if (matcher == null) {
            return true;
        }
        return matcher.matches(input, offset + prefix.length(), length - prefix.length() - suffix.length());
    }

    // The match of one row of a batch loop, the steps of matches(Slice) over the `length` bytes of
    // `input` from `offset`, which the loop has checked. TrinoLikeKernelGenerator emits a copy of
    // this method as the matchesRange that the batch loops of a generated pattern call; keep the
    // copy in step.
    private boolean matchesRange(Slice input, int offset, int length)
    {
        if (length < minimumSize || (maximumSize >= 0 && length > maximumSize)) {
            return false;
        }
        if (shortLiteralWidth != 0) {
            return LiteralMatchKernel.matchesShortLiteralAt(
                    input,
                    strategy == SHORT_ENDS_WITH ? offset + length - suffix.length() : offset,
                    shortLiteralWidth,
                    shortLiteralLastOffset,
                    shortLiteralFirst,
                    shortLiteralLast);
        }
        return switch (strategy) {
            case EMPTY -> true;
            case EQUALS, STARTS_WITH -> LiteralMatchKernel.matchesAt(input, offset, prefix);
            case ENDS_WITH -> LiteralMatchKernel.matchesAt(input, offset + length - suffix.length(), suffix);
            case CONTAINS, ORDERED_LITERALS, TRINO_WILDCARD, LITERAL_GAPS -> matchesComplex(input, offset, length);
            default -> throw new IllegalStateException("unknown Trino LIKE strategy: " + strategy);
        };
    }

    /// Writes the position of each of the rows `start` through `start + count - 1` of a column that
    /// is selected to the start of `output`, in order, and returns how many it wrote; the entries
    /// of `output` past them keep their values. A row is selected when it is not NULL and matches
    /// the pattern, or with `negated`, when it is not NULL and does not match: a NULL row is never
    /// selected, as a SQL filter on `LIKE` or `NOT LIKE` drops it. Each row matches as
    /// [#matches(Slice)] matches its bytes. A pattern with a generated class matches the whole
    /// batch in that class's own loop.
    ///
    /// Every batch form reads a column laid out as Trino's `VariableWidthBlock` stores one. Row
    /// `p` holds the bytes of `values` from `offsets[base + p]` to `offsets[base + p + 1]`, and is
    /// not NULL when `valid` is `null` or bit `base + p` of `valid` is set: bit `i` is bit
    /// `i % 64` of `valid[i / 64]`. `base` must be an index of `offsets`, and the column holds
    /// `offsets.length - base - 1` rows: a position `p` is a row when `p` is at least 0 and
    /// `base + p + 1`, the index of the row's end offset, is below `offsets.length`. The bytes of a
    /// row that is not NULL must lie within `values`; a NULL row's offsets are not read. `output`
    /// must not be `offsets`, which the loop reads after it writes `output`.
    ///
    /// @param values the bytes of every row; offsets are relative to its start
    /// @param offsets the row offsets into `values`, the first row's start at index `base`
    /// @param valid the validity bits, the first row's at bit `base`, or `null` when no row is
    ///         NULL
    /// @param base the index of the first row in `offsets`, and its bit in `valid`
    /// @param output receives the selected positions, and must have room for `count` of them
    /// @return the number of positions written to the start of `output`
    /// @throws IllegalArgumentException if `output` is `offsets`
    /// @throws IndexOutOfBoundsException if `base` is not an index of `offsets`, `start` or
    ///         `count` is negative, the rows are beyond the column's last row, `valid` is too
    ///         short for them, `output` is shorter than `count`, or a row that is not NULL lies
    ///         outside `values`
    public final int filterBatch(Slice values, int[] offsets, long[] valid, int base, int start, int count, boolean negated, int[] output)
    {
        int rowCount = batchRowCount(values, offsets, base);
        checkBatchRange(valid, base, start, count, rowCount);
        checkFilterOutput(count, output, offsets);
        return filterRows(values, offsets, valid, base, rowCount, null, start, count, negated, output);
    }

    /// Writes the position of each of the rows at `positions[positionsOffset]` through
    /// `positions[positionsOffset + count - 1]` that is selected, as
    /// [#filterBatch(Slice,int\[\],long\[\],int,int,int,boolean,int\[\])] selects the rows of a
    /// range, to the start of `output` in the order of `positions`, and returns how many it wrote.
    /// The positions may be in any order and may repeat. `output` may be `positions` itself,
    /// which narrows the selection in place: the narrowed list starts at `positions[0]`, even when
    /// `positionsOffset` is not 0. `output` must not be `offsets`. Each position, and the validity
    /// word it reads, is checked as the loop reads it, after the positions selected before it are
    /// written.
    ///
    /// @return the number of positions written to the start of `output`
    /// @throws IllegalArgumentException if `output` is `offsets`
    /// @throws IndexOutOfBoundsException if `base` is not an index of `offsets`, the positions
    ///         are beyond the end of `positions`, a position is not a row of the column, `valid`
    ///         is too short for a position, `output` is shorter than `count`, or a row that is not
    ///         NULL lies outside `values`
    public final int filterBatch(Slice values, int[] offsets, long[] valid, int base, int[] positions, int positionsOffset, int count, boolean negated, int[] output)
    {
        int rowCount = batchRowCount(values, offsets, base);
        checkBatchPositions(positions, positionsOffset, count);
        checkFilterOutput(count, output, offsets);
        return filterRows(values, offsets, valid, base, rowCount, positions, positionsOffset, count, negated, output);
    }

    /// Matches each of the rows `start` through `start + count - 1` of a column, laid out as
    /// [#filterBatch(Slice,int\[\],long\[\],int,int,int,boolean,int\[\])] reads one, as the
    /// value of `LIKE`. Result `i`, for the row `start + i`, is what [#matches(Slice)] returns
    /// for the row's bytes, or NULL for a NULL row, as SQL's `LIKE` is NULL on NULL. Bit `i` of
    /// `matches` is set for a result that is true and cleared for one that is false or NULL, and
    /// bit `i` of `outputValid` is set for a result that is not NULL and cleared for a NULL one,
    /// both in the layout of `valid` from bit 0; the call writes every bit of both below `count`
    /// and no other. The results form a column as Trino's `BitArrayBlock` stores one, from
    /// `matches` and `outputValid`. `matches` and `outputValid` must be different arrays, and
    /// neither may be `valid`, which the loop reads after it writes them.
    ///
    /// @return whether any result is NULL
    /// @throws IllegalArgumentException if `matches` is `outputValid`, or either is `valid`
    /// @throws IndexOutOfBoundsException if `base` is not an index of `offsets`, `start` or
    ///         `count` is negative, the rows are beyond the column's last row, `valid` is too
    ///         short for them, `matches` or `outputValid` has fewer than `count` bits, or a row
    ///         that is not NULL lies outside `values`
    public final boolean matchesBatch(Slice values, int[] offsets, long[] valid, int base, int start, int count, long[] matches, long[] outputValid)
    {
        int rowCount = batchRowCount(values, offsets, base);
        checkBatchRange(valid, base, start, count, rowCount);
        checkMatchesOutput(count, matches, outputValid, valid);
        return matchesRows(values, offsets, valid, base, rowCount, null, start, count, matches, outputValid);
    }

    /// Matches each of the rows at `positions[positionsOffset]` through
    /// `positions[positionsOffset + count - 1]`, as
    /// [#matchesBatch(Slice,int\[\],long\[\],int,int,int,long\[\],long\[\])] matches a range
    /// of rows; result `i` is for the row at `positions[positionsOffset + i]`. Each position, and
    /// the validity word it reads, is checked as the loop reads it, after the results before it
    /// are written.
    ///
    /// @return whether any result is NULL
    /// @throws IllegalArgumentException if `matches` is `outputValid`, or either is `valid`
    /// @throws IndexOutOfBoundsException if `base` is not an index of `offsets`, the positions
    ///         are beyond the end of `positions`, a position is not a row of the column, `valid`
    ///         is too short for a position, `matches` or `outputValid` has fewer than `count`
    ///         bits, or a row that is not NULL lies outside `values`
    public final boolean matchesBatch(Slice values, int[] offsets, long[] valid, int base, int[] positions, int positionsOffset, int count, long[] matches, long[] outputValid)
    {
        int rowCount = batchRowCount(values, offsets, base);
        checkBatchPositions(positions, positionsOffset, count);
        checkMatchesOutput(count, matches, outputValid, valid);
        return matchesRows(values, offsets, valid, base, rowCount, positions, positionsOffset, count, matches, outputValid);
    }

    // The loops of the batch forms, each over the rows first through first + count - 1, or with
    // positions, over the positions at those indexes, each checked against rowCount. A generated
    // class overrides each loop with a copy that TrinoLikeKernelGenerator emits and that calls the
    // class's own matchesRange, so a batch makes one virtual call and the per-row call has one
    // target; keep the copies in step.
    int filterRows(Slice values, int[] offsets, long[] valid, int base, int rowCount, int[] positions, int first, int count, boolean negated, int[] output)
    {
        int selected = 0;
        for (int index = 0; index < count; index++) {
            int position = positions == null ? first + index : Objects.checkIndex(positions[first + index], rowCount);
            int row = base + position;
            if (valid == null || (valid[row >>> 6] & (1L << row)) != 0) {
                int rowStart = offsets[row];
                int rowEnd = offsets[row + 1];
                Objects.checkFromToIndex(rowStart, rowEnd, values.length());
                if (matchesRange(values, rowStart, rowEnd - rowStart) != negated) {
                    output[selected] = position;
                    selected++;
                }
            }
        }
        return selected;
    }

    boolean matchesRows(Slice values, int[] offsets, long[] valid, int base, int rowCount, int[] positions, int first, int count, long[] matches, long[] outputValid)
    {
        boolean anyNull = false;
        for (int index = 0; index < count; index++) {
            int position = positions == null ? first + index : Objects.checkIndex(positions[first + index], rowCount);
            int row = base + position;
            if (valid == null || (valid[row >>> 6] & (1L << row)) != 0) {
                int rowStart = offsets[row];
                int rowEnd = offsets[row + 1];
                Objects.checkFromToIndex(rowStart, rowEnd, values.length());
                if (matchesRange(values, rowStart, rowEnd - rowStart)) {
                    matches[index >>> 6] |= 1L << index;
                }
                else {
                    matches[index >>> 6] &= ~(1L << index);
                }
                outputValid[index >>> 6] |= 1L << index;
            }
            else {
                matches[index >>> 6] &= ~(1L << index);
                outputValid[index >>> 6] &= ~(1L << index);
                anyNull = true;
            }
        }
        return anyNull;
    }

    // Declared after matches because javac numbers constants in declaration order: declared
    // before it, this method's constants push a constant of matches out of the one-byte ldc
    // range, which grows matches.
    private static TrinoLikePattern compileWithOptions(Slice pattern, Options options)
    {
        requireNonNull(options, "options is null");
        TrinoLikePattern compiled = compile(pattern, options.escape(), options.generateBytecode(), options.aarch64());
        if (compiled.generateBytecode) {
            TrinoLikePattern generated = CompiledTrinoLikePattern.create(compiled, compiled.aarch64);
            if (generated != null) {
                return generated;
            }
        }
        return compiled;
    }

    // Declared after matches for the same reason.
    private TrinoLikePattern(TrinoLikePattern pattern)
    {
        this.pattern = pattern.pattern;
        this.minimumSize = pattern.minimumSize;
        this.maximumSize = pattern.maximumSize;
        this.prefix = pattern.prefix;
        this.suffix = pattern.suffix;
        this.matcher = pattern.matcher;
        this.strategy = pattern.strategy;
        this.shortLiteralWidth = pattern.shortLiteralWidth;
        this.shortLiteralLastOffset = pattern.shortLiteralLastOffset;
        this.shortLiteralFirst = pattern.shortLiteralFirst;
        this.shortLiteralLast = pattern.shortLiteralLast;
        this.escape = pattern.escape;
        this.generateBytecode = pattern.generateBytecode;
        this.aarch64 = pattern.aarch64;
        this.hash = pattern.hash;
    }

    /// Returns a copy of the compiled pattern bytes.
    public Slice pattern()
    {
        if (pattern != null) {
            return pattern.copy();
        }
        // A simple ASCII pattern is its literal with the wildcards its strategy implies.
        return switch (strategy) {
            case EQUALS, SHORT_EQUALS -> prefix.copy();
            case STARTS_WITH, SHORT_STARTS_WITH -> concat(Slices.EMPTY_SLICE, prefix, PERCENT);
            case ENDS_WITH, SHORT_ENDS_WITH -> concat(PERCENT, suffix, Slices.EMPTY_SLICE);
            case CONTAINS -> concat(PERCENT, ((ContainsMatcher) matcher).literal, PERCENT);
            default -> throw new IllegalStateException("not a simple ASCII strategy: " + strategy);
        };
    }

    private static Slice concat(Slice first, Slice second, Slice third)
    {
        Slice result = Slices.allocate(first.length() + second.length() + third.length());
        result.setBytes(0, first);
        result.setBytes(first.length(), second);
        result.setBytes(first.length() + second.length(), third);
        return result;
    }

    /// Returns whether this compiled pattern has a class generated for it, which only
    /// [Options#setGenerateBytecode(boolean)] enables. Such a pattern is an instance of its
    /// generated class, whose [#matches(Slice)] and batch loops replace the interpreted plan. A
    /// caller that holds the pattern as a constant can bind [#matches(Slice)] to it, as
    /// `docs/reference/REGULATOR_API.md` describes, so that its call site sees one generated
    /// class.
    public boolean usesGeneratedBytecode()
    {
        return false;
    }

    /// Returns whether `other` is a LIKE pattern compiled from equal pattern bytes with equal
    /// option values, including whether to generate bytecode. Two such compiles are equal whether
    /// or not each compile generated a class.
    @Override
    public final boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TrinoLikePattern that)) {
            return false;
        }
        return hash == that.hash &&
                generateBytecode == that.generateBytecode &&
                aarch64 == that.aarch64 &&
                escape.equals(that.escape) &&
                // Compare the retained sources directly; only a simple ASCII pattern rebuilds its own.
                ((pattern != null && that.pattern != null) ? pattern.equals(that.pattern) : pattern().equals(that.pattern()));
    }

    @Override
    public final int hashCode()
    {
        return hash;
    }

    TrinoLikeKernelGenerator.Kernel kernelForDiagnostics()
    {
        return CompiledTrinoLikePattern.kernel(this);
    }

    Plan planForDiagnostics()
    {
        return decode(strategy);
    }

    boolean usesShortLiteralForDiagnostics()
    {
        return shortLiteralWidth != 0;
    }

    boolean usesSharedOrderedLiteralSearchForDiagnostics()
    {
        return matcher instanceof OrderedMatcher orderedMatcher && orderedMatcher.matcher().usesSharedLiteralSearchForDiagnostics();
    }

    boolean usesSharedLiteralGapSearchForDiagnostics()
    {
        return matcher instanceof LiteralGapPlanMatcher;
    }

    boolean usesContainsSearchForDiagnostics()
    {
        return matcher instanceof ContainsMatcher contains && contains.search != null;
    }

    static boolean usesSimpleAsciiConstructionForDiagnostics(Slice pattern)
    {
        requireNonNull(pattern, "pattern is null");
        return tryCompileSimpleAscii(pattern, false, AARCH64) != null;
    }

    private static Plan simplePlan(List<Element> elements, Slice prefix, Slice suffix)
    {
        if (elements.isEmpty()) {
            return Plan.EMPTY;
        }
        if (elements.size() == 1 && elements.getFirst() instanceof Literal) {
            return Plan.EQUALS;
        }
        if (prefix.length() != 0 && suffix.length() == 0) {
            return Plan.STARTS_WITH;
        }
        if (prefix.length() == 0 && suffix.length() != 0) {
            return Plan.ENDS_WITH;
        }
        if (prefix.length() != 0) {
            return Plan.ORDERED_LITERALS;
        }
        return Plan.CONTAINS;
    }

    private static boolean startsWith(Slice input, int offset, Slice literal)
    {
        return literal.length() == 0 || LiteralMatchKernel.matchesAt(input, offset, literal);
    }

    private static byte encode(Plan plan)
    {
        return switch (plan) {
            case EMPTY -> EMPTY;
            case EQUALS -> EQUALS;
            case STARTS_WITH -> STARTS_WITH;
            case ENDS_WITH -> ENDS_WITH;
            case CONTAINS -> CONTAINS;
            case ORDERED_LITERALS -> ORDERED_LITERALS;
            case TRINO_WILDCARD -> TRINO_WILDCARD;
            case LITERAL_GAPS -> LITERAL_GAPS;
        };
    }

    private static Plan decode(byte strategy)
    {
        return switch (strategy) {
            case EMPTY -> Plan.EMPTY;
            case EQUALS, SHORT_EQUALS -> Plan.EQUALS;
            case STARTS_WITH, SHORT_STARTS_WITH -> Plan.STARTS_WITH;
            case ENDS_WITH, SHORT_ENDS_WITH -> Plan.ENDS_WITH;
            case CONTAINS -> Plan.CONTAINS;
            case ORDERED_LITERALS -> Plan.ORDERED_LITERALS;
            case TRINO_WILDCARD -> Plan.TRINO_WILDCARD;
            case LITERAL_GAPS -> Plan.LITERAL_GAPS;
            default -> throw new IllegalArgumentException("unknown Trino LIKE strategy: " + strategy);
        };
    }

    /// Returns an estimate of the heap bytes this pattern retains, as Trino's and Airlift's
    /// `getRetainedSizeInBytes` estimates: its copy of the pattern bytes, its literals, and its
    /// matcher. It never grows, since a LIKE pattern builds nothing as it matches. The state
    /// sets with which some patterns that combine `%` and `_` match belong to the matching
    /// thread rather than to any pattern, so the estimate leaves them out; the API reference
    /// states their bound. The estimate
    /// is of heap memory: the class [Options#setGenerateBytecode(boolean)] generates, off by
    /// default, takes metaspace instead.
    // Declared after matches, as compileWithOptions is, so that its constants do not grow matches.
    public long retainedSizeInBytes()
    {
        long size = RetainedSizes.INSTANCE_SIZE +
                (pattern == null ? 0 : literalRetainedSize(pattern)) +
                literalRetainedSize(prefix) +
                (suffix == prefix ? 0 : literalRetainedSize(suffix)) +
                (matcher == null ? 0 : matcher.estimatedRetainedSize());
        if (escape.isPresent()) {
            size += SizeOf.OPTIONAL_INT_INSTANCE_SIZE;
        }
        return size;
    }

    // Each literal is a copy, apart from the shared empty slice.
    private static long literalRetainedSize(Slice literal)
    {
        return literal == Slices.EMPTY_SLICE ? 0 : literal.getRetainedSize();
    }

    private interface Matcher
    {
        boolean matches(Slice input, int offset, int length);

        long estimatedRetainedSize();
    }

    private record WildcardMatcher(TrinoLikeWildcardMatcher matcher)
            implements Matcher
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(WildcardMatcher.class);

        @Override
        public long estimatedRetainedSize()
        {
            return INSTANCE_SIZE + matcher.estimatedRetainedSize();
        }

        @Override
        public boolean matches(Slice input, int offset, int length)
        {
            return matcher.matches(input, offset, length);
        }
    }

    private record OrderedMatcher(OrderedLiteralMatcher matcher)
            implements Matcher
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(OrderedMatcher.class);

        @Override
        public long estimatedRetainedSize()
        {
            return INSTANCE_SIZE + matcher.estimatedRetainedSize();
        }

        @Override
        public boolean matches(Slice input, int offset, int length)
        {
            return matcher.matches(input, offset, length);
        }
    }

    private record LiteralGapPlanMatcher(LiteralGapMatcher matcher)
            implements Matcher
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(LiteralGapPlanMatcher.class);

        @Override
        public long estimatedRetainedSize()
        {
            return INSTANCE_SIZE + matcher.estimatedRetainedSize();
        }

        @Override
        public boolean matches(Slice input, int offset, int length)
        {
            return matcher.matches(input, offset, length);
        }
    }

    private static final class ContainsMatcher
            implements Matcher
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(ContainsMatcher.class);

        private final Slice literal;
        // Scans a literal of two or more bytes for its first and last bytes together. A one-byte
        // literal has no search; findByte finds firstByte as Slice.indexOf finds a one-byte
        // literal.
        private final LiteralSearchKernel search;
        private final byte firstByte;
        private final boolean exact;

        private ContainsMatcher(Slice literal, boolean exact)
        {
            this.literal = requireNonNull(literal, "literal is null");
            this.search = literal.length() > 1 ? LiteralSearchKernel.sharing(literal) : null;
            this.firstByte = literal.getByte(0);
            this.exact = exact;
        }

        // The search shares the literal's array, which is a whole copy.
        @Override
        public long estimatedRetainedSize()
        {
            return INSTANCE_SIZE + literal.getRetainedSize() + (search == null ? 0 : search.estimatedRetainedSize() - SizeOf.sizeOf(literal.byteArray()));
        }

        @Override
        public boolean matches(Slice input, int offset, int length)
        {
            int end = offset + length;
            if (offset == end) {
                return false;
            }
            int matchOffset = search == null ? findByte(input, offset, end) : search.findContains(input, offset, length);
            if (matchOffset < 0 || matchOffset + literal.length() > end) {
                return false;
            }
            return !exact || matchOffset + literal.length() == end;
        }

        // Returns the offset in `input` of the first firstByte from `offset` up to `end`, or -1.
        // It searches the backing array only up to `end`, where Slice.indexOf would search to the
        // end of the Slice, past the row that a batch loop matches.
        private int findByte(Slice input, int offset, int end)
        {
            int inputOffset = input.byteArrayOffset();
            int index = LiteralMatchKernel.findByte(input.byteArray(), inputOffset + offset, inputOffset + end, firstByte);
            return index < 0 ? -1 : index - inputOffset;
        }
    }

    /// A pattern compiled to its own hidden class, which extends this class, so the pattern a
    /// caller holds is an instance of that class. The generated class declares
    /// [#matches(Slice)] and the batch loops in place of the interpreted plan and adds no instance
    /// fields. Callers that never enable [Options#setGenerateBytecode(boolean)] never load this
    /// class.
    abstract static non-sealed class CompiledTrinoLikePattern
            extends TrinoLikePattern
    {
        /// Copies `pattern`, which the caller then discards. Only the generated subclass calls
        /// this.
        CompiledTrinoLikePattern(TrinoLikePattern pattern)
        {
            super(pattern);
        }

        /// Returns `pattern` with a generated class, generated as on aarch64 when
        /// `aarch64` is true, or `null` when the class cannot be generated or a method
        /// of it would be too large for HotSpot to compile. The declared type keeps verification
        /// of the base class from loading this class.
        static TrinoLikePattern create(TrinoLikePattern pattern, boolean aarch64)
        {
            try {
                return TrinoLikeKernelGenerator.generate(pattern, aarch64);
            }
            catch (RuntimeException | LinkageError ignored) {
                // Linking the generator fails here only if a consumer excluded the classfile
                // library, and defining the class can fail too; either leaves the pattern
                // interpreted.
                return null;
            }
        }

        static TrinoLikeKernelGenerator.Kernel kernel(TrinoLikePattern pattern)
        {
            TrinoLikeKernelGenerator.Region region = switch (pattern.matcher) {
                case null -> null;
                case ContainsMatcher contains -> new TrinoLikeKernelGenerator.OrderedLiterals(
                        List.of(contains.search == null ? new LiteralSearchKernel(contains.literal) : contains.search));
                case OrderedMatcher ordered -> new TrinoLikeKernelGenerator.OrderedLiterals(
                        ordered.matcher().literals());
                case LiteralGapPlanMatcher gaps -> new TrinoLikeKernelGenerator.LiteralGaps(
                        gaps.matcher().literals(),
                        gaps.matcher().codePointGaps());
                case WildcardMatcher wildcard -> new TrinoLikeKernelGenerator.Wildcard(
                        wildcard.matcher().positions(),
                        wildcard.matcher().loopback(),
                        wildcard.matcher().exact());
                default -> throw new IllegalStateException("unknown Trino LIKE matcher: " + pattern.matcher);
            };
            return new TrinoLikeKernelGenerator.Kernel(
                    decode(pattern.strategy),
                    pattern.minimumSize,
                    pattern.maximumSize,
                    pattern.prefix.getBytes(),
                    pattern.suffix.getBytes(),
                    region);
        }

        @Override
        public boolean usesGeneratedBytecode()
        {
            return true;
        }
    }

    // Loaded only when a size is estimated: parsing loads this class and never sizes objects, and
    // TeaVM cannot. A generated class adds no field to this class.
    private static final class RetainedSizes
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(TrinoLikePattern.class);

        private RetainedSizes() {}
    }
}
