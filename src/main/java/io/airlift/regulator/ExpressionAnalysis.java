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

import io.airlift.slice.DynamicSliceOutput;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static io.airlift.regulator.Regexp.FOLD_CASE;
import static io.airlift.regulator.Regexp.LATIN1;
import static io.airlift.regulator.Regexp.NON_GREEDY;
import static java.util.Objects.requireNonNull;

/// Immutable operation-independent facts derived from one normalized expression walk.
/// Direction-specific start-byte candidates remain program metadata because they are derived
/// from compiled instructions rather than expression semantics.
final class ExpressionAnalysis
{
    private static final int MAX_RECURSIVE_DEPTH = 256;
    private static final int UNBOUNDED = -1;
    private static final int IMPOSSIBLE = -2;
    // The end-anchor slack, as Node defines it, of an expression whose end anchoring is not
    // established.
    private static final int NOT_END_ANCHORED = -1;
    // The most bytes of a Java line terminator, which Java's $ and \Z may match before: of the
    // terminators EmptyOp.isJavaLineTerminator accepts, U+2028 and U+2029 take three in UTF-8,
    // and CR LF takes two.
    private static final int JAVA_FINAL_TERMINATOR_BYTES = 3;

    // The most characters a class may leave out and still be a dot that stops at them: Java's
    // default dot leaves out five, a line feed, a carriage return, U+0085, U+2028, and U+2029.
    private static final int MAXIMUM_DOT_STOPS = 8;

    enum Gap
    {
        NONE,
        ONE_BYTE,
        ONE_CODE_POINT,
        ONE_NON_NEWLINE_CODE_POINT,
        /// A character of a class that holds every character but a line feed and other stops,
        /// which the sequence's [LiteralSequence#dotStops] name. A class of exactly `[^\n]` is
        /// ONE_NON_NEWLINE_CODE_POINT instead.
        ONE_NON_STOP_CODE_POINT,
        ZERO_OR_MORE_BYTES,
        ZERO_OR_MORE_CODE_POINTS,
        ZERO_OR_MORE_NON_NEWLINE_CODE_POINTS,
        ZERO_OR_MORE_NON_STOP_CODE_POINTS,
        REQUIRES_GENERAL_ENGINE,
    }

    /// The characters a [Gap#ONE_NON_STOP_CODE_POINT] or [Gap#ZERO_OR_MORE_NON_STOP_CODE_POINTS]
    /// gap does not match, its stops, as ranges in order: a line feed and at least one other
    /// character, at most [#MAXIMUM_DOT_STOPS] in all. Java's default dot stops at a line feed,
    /// a carriage return, U+0085, U+2028, and U+2029, and Rust's CRLF dot at a line feed and a
    /// carriage return. The gap's class holds every other character up to [Regexp#maxRune] of
    /// its flags, which is U+00FF where `latin1` is set.
    record DotStops(List<RuneRange> ranges, boolean latin1)
    {
        DotStops
        {
            ranges = List.copyOf(ranges);
        }
    }

    /// @param encoded the length in the [MatchLength] encoding, from which the minimum and
    ///         the fixed length are derived
    record Length(int maximum, int encoded)
    {
        int minimum()
        {
            return MatchLength.minimum(encoded);
        }

        boolean canMatch()
        {
            return maximum != IMPOSSIBLE;
        }

        boolean isUnbounded()
        {
            return maximum == UNBOUNDED;
        }

        int fixed()
        {
            return MatchLength.fixed(encoded);
        }
    }

    static final class LiteralSequence
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(LiteralSequence.class);
        private static final int DOT_STOPS_INSTANCE_SIZE = SizeOf.instanceSize(DotStops.class);
        private static final int RUNE_RANGE_INSTANCE_SIZE = SizeOf.instanceSize(RuneRange.class);

        private final List<byte[]> literals;
        private final List<Gap> gaps;
        private final DotStops dotStops;
        private final boolean anchoredAtStart;
        private final boolean anchoredAtEnd;
        private final boolean finalLineEnd;

        private LiteralSequence(List<byte[]> literals, List<Gap> gaps, DotStops dotStops, boolean anchoredAtStart, boolean anchoredAtEnd, boolean finalLineEnd)
        {
            List<byte[]> literalCopies = new ArrayList<>(literals.size());
            for (byte[] literal : literals) {
                literalCopies.add(literal.clone());
            }
            this.literals = List.copyOf(literalCopies);
            this.gaps = List.copyOf(gaps);
            this.dotStops = dotStops;
            this.anchoredAtStart = anchoredAtStart;
            this.anchoredAtEnd = anchoredAtEnd;
            this.finalLineEnd = finalLineEnd;
        }

        long estimatedRetainedSize(Prog program)
        {
            long size = INSTANCE_SIZE + RetainedSizeSupport.unmodifiableListSize(literals) + RetainedSizeSupport.unmodifiableListSize(gaps);
            for (byte[] literal : literals) {
                size += program.sharesPrefix(literal) ? 0 : SizeOf.sizeOf(literal);
            }
            if (dotStops != null) {
                List<RuneRange> ranges = dotStops.ranges();
                size += DOT_STOPS_INSTANCE_SIZE + RetainedSizeSupport.unmodifiableListSize(ranges) + (long) ranges.size() * RUNE_RANGE_INSTANCE_SIZE;
            }
            return size;
        }

        boolean holdsLiteral(byte[] bytes)
        {
            for (byte[] literal : literals) {
                if (literal == bytes) {
                    return true;
                }
            }
            return false;
        }

        int literalCount()
        {
            return literals.size();
        }

        Slice literal(int index)
        {
            return Slices.wrappedBuffer(literals.get(index).clone());
        }

        /// Returns the analysis-owned literal for immutable compiled-pattern metadata.
        /// The returned bytes must not be modified.
        Slice retainedLiteral(int index)
        {
            return Slices.wrappedBuffer(literals.get(index));
        }

        Gap leadingGap()
        {
            return gaps.getFirst();
        }

        Gap gapAfter(int literalIndex)
        {
            return gaps.get(literalIndex + 1);
        }

        /// Returns the stops of every [Gap#ONE_NON_STOP_CODE_POINT] and
        /// [Gap#ZERO_OR_MORE_NON_STOP_CODE_POINTS] gap: those of the sequence's first class with
        /// stops, or `null` when it has none. A gap whose class has other stops is
        /// [Gap#REQUIRES_GENERAL_ENGINE], so the gaps share one set.
        DotStops dotStops()
        {
            return dotStops;
        }

        boolean anchoredAtStart()
        {
            return anchoredAtStart;
        }

        boolean anchoredAtEnd()
        {
            return anchoredAtEnd;
        }

        boolean finalLineEnd()
        {
            return finalLineEnd;
        }

        Slice exactLiteral()
        {
            Slice exactLiteral = retainedExactLiteral();
            return exactLiteral == null ? null : exactLiteral.copy();
        }

        Slice retainedExactLiteral()
        {
            for (Gap gap : gaps) {
                if (gap != Gap.NONE) {
                    return null;
                }
            }
            if (literals.isEmpty()) {
                return Slices.EMPTY_SLICE;
            }
            if (literals.size() != 1) {
                return null;
            }
            return retainedLiteral(0);
        }

        Slice requiredPrefix()
        {
            if (literals.isEmpty() || leadingGap() != Gap.NONE) {
                return null;
            }
            return literal(0);
        }

        Slice requiredSuffix()
        {
            if (literals.isEmpty() || gaps.getLast() != Gap.NONE) {
                return null;
            }
            return literal(literals.size() - 1);
        }
    }

    private static final int INSTANCE_SIZE = SizeOf.instanceSize(ExpressionAnalysis.class);
    private static final int LENGTH_INSTANCE_SIZE = SizeOf.instanceSize(Length.class);

    private final CaseFolding caseFolding;
    private final Length length;
    private final int maximumSpanLength;
    private final boolean latin1;
    private final boolean hasCaptures;
    private final boolean hasFoldCaseLiteral;
    private final boolean hasNonGreedyRepetition;
    private final boolean hasUnsupportedPositionAssertions;
    private final boolean canConsumeLineFeed;
    private final LiteralSequence literalSequence;

    private ExpressionAnalysis(Regexp regexp, Node node, CaseFolding caseFolding)
    {
        this.caseFolding = caseFolding;
        this.length = new Length(node.maximumLength, node.encodedLength);
        this.maximumSpanLength = node.anchoredAtStart && node.endAnchorSlack != NOT_END_ANCHORED && node.maximumLength >= 0
                ? saturatedAdd(node.maximumLength, node.endAnchorSlack)
                : Integer.MAX_VALUE;
        this.latin1 = (regexp.parseFlags() & LATIN1) != 0;
        this.hasCaptures = node.hasCaptures;
        this.hasFoldCaseLiteral = node.hasFoldCaseLiteral;
        this.hasNonGreedyRepetition = node.hasNonGreedyRepetition;
        this.hasUnsupportedPositionAssertions = node.hasUnsupportedPositionAssertions;
        this.canConsumeLineFeed = node.canConsumeLineFeed;
        this.literalSequence = node.elements == null
                ? null
                : buildLiteralSequence(node.elements);
    }

    /// The analysis and its literal sequence, without a literal `program` holds as its prefix,
    /// which the program counts.
    long estimatedRetainedSize(Prog program)
    {
        return INSTANCE_SIZE + LENGTH_INSTANCE_SIZE + (literalSequence == null ? 0 : literalSequence.estimatedRetainedSize(program));
    }

    /// Whether `bytes` is one of the literal sequence's arrays, which a required prefix or an exact
    /// literal's slice can share.
    boolean holdsLiteral(byte[] bytes)
    {
        return literalSequence != null && literalSequence.holdsLiteral(bytes);
    }

    static ExpressionAnalysis analyzeNormalized(Regexp normalizedRegexp, CaseFolding caseFolding)
    {
        requireNonNull(normalizedRegexp, "normalizedRegexp is null");
        requireNonNull(caseFolding, "caseFolding is null");
        Node node = analyze(normalizedRegexp, caseFolding, 0);
        return new ExpressionAnalysis(normalizedRegexp, node, caseFolding);
    }

    private static Node analyze(Regexp regexp, CaseFolding caseFolding, int depth)
    {
        if (depth >= MAX_RECURSIVE_DEPTH) {
            return new Analyzer(caseFolding).walk(regexp, null);
        }

        List<Node> children;
        if (regexp.childCount() == 0) {
            children = List.of();
        }
        else if (regexp.childCount() == 1) {
            children = List.of(analyze(regexp.child(0), caseFolding, depth + 1));
        }
        else {
            children = new ArrayList<>(regexp.childCount());
            for (int childIndex = 0; childIndex < regexp.childCount(); childIndex++) {
                children.add(analyze(regexp.child(childIndex), caseFolding, depth + 1));
            }
        }
        return Analyzer.analyzeNode(regexp, children, caseFolding);
    }

    /// Returns the case folding of the pattern language, under which this analysis was derived.
    CaseFolding caseFolding()
    {
        return caseFolding;
    }

    Length length()
    {
        return length;
    }

    boolean canMatchEmpty()
    {
        return length.canMatch() && length.minimum() == 0;
    }

    /// Returns an upper bound on the bytes a searched span can have and still hold a match, or
    /// [Integer#MAX_VALUE] where no maximum is known. Only an expression of bounded length that
    /// every path anchors at both the start and the end of its context has one: every match then
    /// starts at the context start and ends at the context end, or for a `$` or Java `\Z` that
    /// may match before a final line terminator, at most that terminator's bytes before it. A
    /// span lies inside its context, so it is at most that much longer than the match.
    int maximumSpanLength()
    {
        return maximumSpanLength;
    }

    boolean latin1()
    {
        return latin1;
    }

    boolean hasCaptures()
    {
        return hasCaptures;
    }

    boolean hasFoldCaseLiteral()
    {
        return hasFoldCaseLiteral;
    }

    boolean hasNonGreedyRepetition()
    {
        return hasNonGreedyRepetition;
    }

    boolean hasUnsupportedPositionAssertions()
    {
        return hasUnsupportedPositionAssertions;
    }

    /// Whether a match can consume a line feed; false proves that no match holds an LF.
    boolean canConsumeLineFeed()
    {
        return canConsumeLineFeed;
    }

    LiteralSequence literalSequence()
    {
        return literalSequence;
    }

    private static List<Element> elements(Regexp regexp, List<Node> children)
    {
        return switch (regexp.op()) {
            case EMPTY_MATCH -> List.of();
            case BEGIN_TEXT -> List.of(new AssertionElement(Assertion.BEGIN_TEXT));
            case END_TEXT -> {
                if ((regexp.parseFlags() & Regexp.JAVA_FINAL_END) != 0) {
                    yield null;
                }
                yield (regexp.parseFlags() & Regexp.FINAL_LINE_END) == 0
                        ? List.of(new AssertionElement(Assertion.END_TEXT))
                        : List.of(new AssertionElement(Assertion.FINAL_LINE_END));
            }
            case LITERAL -> literalElements(regexp, new int[] {regexp.rune()});
            case LITERAL_STRING -> literalElements(regexp, regexp.runes());
            case CAPTURE -> children.getFirst().elements;
            case CONCAT -> concatenateElements(children);
            case STAR -> repeatedGap(children.getFirst());
            case ANY_BYTE -> List.of(new GapElement(Gap.ONE_BYTE, null));
            case ANY_CHAR -> List.of(new GapElement(Gap.ONE_CODE_POINT, null));
            case CHAR_CLASS -> singleCharacterGap(regexp);
            default -> null;
        };
    }

    private static List<Element> literalElements(Regexp regexp, int[] runes)
    {
        if ((regexp.parseFlags() & FOLD_CASE) != 0) {
            return null;
        }
        boolean latin1 = (regexp.parseFlags() & LATIN1) != 0;
        return List.of(new LiteralElement(Regexp.convertRunesToBytes(latin1, runes)));
    }

    /// Refers to each child's elements instead of copying them, so analysis stays linear in the
    /// expression size; [#flatten] expands them once at the root. A child with a single
    /// element contributes it directly, so [#repeatedGap] still sees a lone gap.
    private static List<Element> concatenateElements(List<Node> children)
    {
        List<Element> result = new ArrayList<>(children.size());
        for (Node child : children) {
            if (child.elements == null) {
                result.add(UnsupportedElement.INSTANCE);
            }
            else if (child.elements.size() == 1) {
                result.add(child.elements.getFirst());
            }
            else if (child.elements.size() > 1) {
                result.add(new ConcatenationElement(child.elements));
            }
        }
        return List.copyOf(result);
    }

    private static List<Element> repeatedGap(Node child)
    {
        if (child.elements == null || child.elements.size() != 1 || !(child.elements.getFirst() instanceof GapElement gapElement)) {
            return null;
        }
        Gap gap = switch (gapElement.gap) {
            case ONE_BYTE -> Gap.ZERO_OR_MORE_BYTES;
            case ONE_CODE_POINT -> Gap.ZERO_OR_MORE_CODE_POINTS;
            case ONE_NON_NEWLINE_CODE_POINT -> Gap.ZERO_OR_MORE_NON_NEWLINE_CODE_POINTS;
            case ONE_NON_STOP_CODE_POINT -> Gap.ZERO_OR_MORE_NON_STOP_CODE_POINTS;
            default -> null;
        };
        return gap == null ? null : List.of(new GapElement(gap, gapElement.stops));
    }

    private static List<Element> singleCharacterGap(Regexp regexp)
    {
        if (isNonNewlineCharacterClass(regexp)) {
            return List.of(new GapElement(Gap.ONE_NON_NEWLINE_CODE_POINT, null));
        }
        DotStops stops = dotStops(regexp);
        return stops == null ? null : List.of(new GapElement(Gap.ONE_NON_STOP_CODE_POINT, stops));
    }

    /// Returns the stops of a class that holds every character up to [Regexp#maxRune] but a line
    /// feed and others, at most [#MAXIMUM_DOT_STOPS] in all, or `null` for any other class. The
    /// caller has checked that the class is not `[^\n]`.
    private static DotStops dotStops(Regexp regexp)
    {
        CharClass characterClass = regexp.charClass();
        int maximumRune = Regexp.maxRune(regexp.parseFlags());
        if (characterClass.rangeCount() > MAXIMUM_DOT_STOPS + 1 || characterClass.contains('\n')) {
            return null;
        }
        List<RuneRange> stops = new ArrayList<>();
        int stopCount = 0;
        int next = 0;
        for (RuneRange range : characterClass.ranges()) {
            if (range.low() > next) {
                stops.add(new RuneRange(next, range.low() - 1));
                stopCount += range.low() - next;
            }
            next = range.high() + 1;
        }
        if (next <= maximumRune) {
            stops.add(new RuneRange(next, maximumRune));
            stopCount += maximumRune - next + 1;
        }
        if (stopCount > MAXIMUM_DOT_STOPS || next > maximumRune + 1) {
            return null;
        }
        return new DotStops(stops, (regexp.parseFlags() & LATIN1) != 0);
    }

    private static boolean isNonNewlineCharacterClass(Regexp regexp)
    {
        CharClass characterClass = regexp.charClass();
        int maximumRune = Regexp.maxRune(regexp.parseFlags());
        return characterClass.rangeCount() == 2 &&
                characterClass.range(0).equals(new RuneRange(0, '\n' - 1)) &&
                characterClass.range(1).equals(new RuneRange('\n' + 1, maximumRune));
    }

    private static List<Element> flatten(List<Element> elements)
    {
        // Nested lists are reachable only through a concatenation element, so a root without one
        // is already flat.
        boolean nested = false;
        for (int elementIndex = 0; elementIndex < elements.size(); elementIndex++) {
            if (elements.get(elementIndex) instanceof ConcatenationElement) {
                nested = true;
                break;
            }
        }
        if (!nested) {
            return elements;
        }

        List<Element> result = new ArrayList<>(elements.size());
        Deque<Element> stack = new ArrayDeque<>();
        pushReversed(stack, elements);
        while (!stack.isEmpty()) {
            Element element = stack.removeLast();
            if (element instanceof ConcatenationElement concatenation) {
                pushReversed(stack, concatenation.elements);
            }
            else {
                result.add(element);
            }
        }
        return result;
    }

    private static void pushReversed(Deque<Element> stack, List<Element> elements)
    {
        for (Element element : elements.reversed()) {
            stack.addLast(element);
        }
    }

    private static LiteralSequence buildLiteralSequence(List<Element> nestedElements)
    {
        List<Element> elements = flatten(nestedElements);
        int start = 0;
        int end = elements.size();
        boolean anchoredAtStart = false;
        boolean anchoredAtEnd = false;
        boolean hasExactEnd = false;
        boolean hasFinalLineEnd = false;
        while (start < end && elements.get(start) instanceof AssertionElement assertion && assertion.assertion == Assertion.BEGIN_TEXT) {
            anchoredAtStart = true;
            start++;
        }
        while (end > start && elements.get(end - 1) instanceof AssertionElement assertion) {
            if (assertion.assertion == Assertion.END_TEXT) {
                anchoredAtEnd = true;
                hasExactEnd = true;
                end--;
                continue;
            }
            if (assertion.assertion == Assertion.FINAL_LINE_END) {
                anchoredAtEnd = true;
                hasFinalLineEnd = true;
                end--;
                continue;
            }
            break;
        }

        List<byte[]> literals = new ArrayList<>();
        List<Gap> gaps = new ArrayList<>();
        // A run's first piece is kept as is; later adjacent pieces accumulate in one buffer, so the
        // growing run is not recopied for every piece.
        DynamicSliceOutput runBuffer = null;
        boolean runBuffered = false;
        Gap pendingGap = Gap.NONE;
        DotStops sequenceStops = null;
        for (int elementIndex = start; elementIndex < end; elementIndex++) {
            Element element = elements.get(elementIndex);
            if (element instanceof AssertionElement) {
                pendingGap = mergeGap(pendingGap, Gap.REQUIRES_GENERAL_ENGINE);
                continue;
            }
            if (element instanceof UnsupportedElement) {
                pendingGap = mergeGap(pendingGap, Gap.REQUIRES_GENERAL_ENGINE);
                continue;
            }
            if (element instanceof GapElement gapElement) {
                // The first gap with stops names the sequence's; a later gap with other stops
                // needs the general engine.
                if (sequenceStops == null) {
                    sequenceStops = gapElement.stops;
                }
                Gap gap = gapElement.stops == null || gapElement.stops.equals(sequenceStops) ? gapElement.gap : Gap.REQUIRES_GENERAL_ENGINE;
                pendingGap = mergeGap(pendingGap, gap);
                continue;
            }

            byte[] bytes = ((LiteralElement) element).bytes;
            if (literals.isEmpty()) {
                gaps.add(pendingGap);
                literals.add(bytes);
            }
            else if (pendingGap == Gap.NONE) {
                if (!runBuffered) {
                    if (runBuffer == null) {
                        runBuffer = new DynamicSliceOutput(literals.getLast().length + bytes.length);
                    }
                    runBuffer.reset();
                    runBuffer.writeBytes(literals.getLast());
                    runBuffered = true;
                }
                runBuffer.writeBytes(bytes);
            }
            else {
                if (runBuffered) {
                    literals.set(literals.size() - 1, runBuffer.slice().getBytes());
                    runBuffered = false;
                }
                gaps.add(pendingGap);
                literals.add(bytes);
            }
            pendingGap = Gap.NONE;
        }

        if (runBuffered) {
            literals.set(literals.size() - 1, runBuffer.slice().getBytes());
        }
        gaps.add(pendingGap);
        return new LiteralSequence(literals, gaps, sequenceStops, anchoredAtStart, anchoredAtEnd, hasFinalLineEnd && !hasExactEnd);
    }

    private static Gap mergeGap(Gap left, Gap right)
    {
        if (left == Gap.NONE) {
            return right;
        }
        if (right == Gap.NONE) {
            return left;
        }
        return Gap.REQUIRES_GENERAL_ENGINE;
    }

    private static boolean isUnsupportedPositionAssertion(Regexp regexp)
    {
        return switch (regexp.op()) {
            case BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY -> true;
            case END_TEXT -> (regexp.parseFlags() & (Regexp.FINAL_LINE_END | Regexp.JAVA_FINAL_END)) != 0;
            default -> false;
        };
    }

    // Whether every path of the expression begins with a start-of-text anchor (\A, or ^ outside
    // multiline mode), which matches only at the context start.
    private static boolean anchoredAtStart(Regexp regexp, List<Node> children)
    {
        return switch (regexp.op()) {
            case BEGIN_TEXT -> true;
            case CAPTURE -> children.getFirst().anchoredAtStart;
            case CONCAT -> !children.isEmpty() && children.getFirst().anchoredAtStart;
            case ALTERNATE -> {
                for (Node child : children) {
                    if (!child.anchoredAtStart) {
                        yield false;
                    }
                }
                yield !children.isEmpty();
            }
            default -> false;
        };
    }

    // The most bytes a match can end before the context end when every path of the expression
    // ends with an end anchor: none for \z, and RE2's and Rust's $; one for an anchor that also
    // matches before a final LF, Trino's $ and Java's $ and \Z under UNIX_LINES; and a Java line
    // terminator's for Java's $ and \Z otherwise, which also match before a final terminator.
    private static int endAnchorSlack(Regexp regexp, List<Node> children)
    {
        return switch (regexp.op()) {
            case END_TEXT -> {
                if ((regexp.parseFlags() & Regexp.JAVA_FINAL_END) != 0) {
                    yield JAVA_FINAL_TERMINATOR_BYTES;
                }
                yield (regexp.parseFlags() & Regexp.FINAL_LINE_END) != 0 ? 1 : 0;
            }
            case CAPTURE -> children.getFirst().endAnchorSlack;
            case CONCAT -> children.isEmpty() ? NOT_END_ANCHORED : children.getLast().endAnchorSlack;
            case ALTERNATE -> {
                int slack = NOT_END_ANCHORED;
                for (Node child : children) {
                    if (child.endAnchorSlack == NOT_END_ANCHORED) {
                        yield NOT_END_ANCHORED;
                    }
                    slack = Math.max(slack, child.endAnchorSlack);
                }
                yield slack;
            }
            default -> NOT_END_ANCHORED;
        };
    }

    private static boolean canConsumeLineFeed(Regexp regexp, boolean childCanConsumeLineFeed)
    {
        return switch (regexp.op()) {
            case LITERAL -> regexp.rune() == '\n';
            case LITERAL_STRING -> containsLineFeed(regexp.runes());
            case CHAR_CLASS -> regexp.charClass().contains('\n');
            case ANY_CHAR, ANY_BYTE -> true;
            case CONCAT, ALTERNATE, STAR, PLUS, QUEST, REPEAT, CAPTURE -> childCanConsumeLineFeed;
            case NO_MATCH, EMPTY_MATCH, BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_TEXT, END_TEXT, HAVE_MATCH -> false;
        };
    }

    private static boolean containsLineFeed(int[] runes)
    {
        for (int rune : runes) {
            if (rune == '\n') {
                return true;
            }
        }
        return false;
    }

    private static int maximumLength(Regexp regexp, List<Node> children, CaseFolding caseFolding)
    {
        return switch (regexp.op()) {
            case NO_MATCH -> IMPOSSIBLE;
            case EMPTY_MATCH, BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_TEXT, END_TEXT, HAVE_MATCH -> 0;
            case LITERAL -> maximumLiteralLength(regexp, new int[] {regexp.rune()}, caseFolding);
            case LITERAL_STRING -> maximumLiteralLength(regexp, regexp.runes(), caseFolding);
            case CONCAT -> addMaximums(children);
            case ALTERNATE -> alternateMaximum(children);
            case STAR -> repeatMaximum(children.getFirst().maximumLength, 0, -1);
            case PLUS -> repeatMaximum(children.getFirst().maximumLength, 1, -1);
            case QUEST -> repeatMaximum(children.getFirst().maximumLength, 0, 1);
            case REPEAT -> repeatMaximum(children.getFirst().maximumLength, regexp.min(), regexp.max());
            case CAPTURE -> children.getFirst().maximumLength;
            case ANY_CHAR -> (regexp.parseFlags() & LATIN1) != 0 ? 1 : 4;
            case ANY_BYTE -> 1;
            case CHAR_CLASS -> maximumCharacterClassLength(regexp);
        };
    }

    private static int maximumLiteralLength(Regexp regexp, int[] runes, CaseFolding caseFolding)
    {
        if ((regexp.parseFlags() & Regexp.FULL_CASE_FOLD) != 0) {
            return caseFolding.byteLength(runes).maximum();
        }

        boolean latin1 = (regexp.parseFlags() & LATIN1) != 0;
        int length = 0;
        for (int rune : runes) {
            int runeLength = latin1 ? 1 : Utf8.encodedLength(rune);
            if ((regexp.parseFlags() & FOLD_CASE) != 0) {
                int foldedRune = caseFolding.cycleFoldRune(rune);
                while (foldedRune != rune) {
                    runeLength = Math.max(runeLength, latin1 ? 1 : Utf8.encodedLength(foldedRune));
                    foldedRune = caseFolding.cycleFoldRune(foldedRune);
                }
            }
            length = saturatedAdd(length, runeLength);
        }
        return length;
    }

    private static int maximumCharacterClassLength(Regexp regexp)
    {
        if ((regexp.parseFlags() & LATIN1) != 0) {
            return 1;
        }
        int maximum = IMPOSSIBLE;
        for (int rangeIndex = 0; rangeIndex < regexp.charClass().rangeCount(); rangeIndex++) {
            RuneRange range = regexp.charClass().range(rangeIndex);
            maximum = Math.max(maximum, Utf8.encodedLength(range.high()));
        }
        return maximum;
    }

    private static int addMaximums(List<Node> children)
    {
        int result = 0;
        for (Node child : children) {
            if (child.maximumLength == IMPOSSIBLE) {
                return IMPOSSIBLE;
            }
            if (child.maximumLength == UNBOUNDED) {
                return UNBOUNDED;
            }
            result = saturatedAdd(result, child.maximumLength);
        }
        return result;
    }

    private static int alternateMaximum(List<Node> children)
    {
        int result = IMPOSSIBLE;
        for (Node child : children) {
            if (child.maximumLength == UNBOUNDED) {
                return UNBOUNDED;
            }
            result = Math.max(result, child.maximumLength);
        }
        return result;
    }

    private static int repeatMaximum(int childMaximum, int minimumCount, int maximumCount)
    {
        if (maximumCount == 0 || childMaximum == 0) {
            return 0;
        }
        if (childMaximum == IMPOSSIBLE) {
            return minimumCount == 0 ? 0 : IMPOSSIBLE;
        }
        if (childMaximum == UNBOUNDED || maximumCount < 0) {
            return UNBOUNDED;
        }
        return saturatedMultiply(childMaximum, maximumCount);
    }

    private static int saturatedAdd(int left, int right)
    {
        if (left > Integer.MAX_VALUE - right) {
            return Integer.MAX_VALUE;
        }
        return left + right;
    }

    private static int saturatedMultiply(int value, int count)
    {
        if (value != 0 && count > Integer.MAX_VALUE / value) {
            return Integer.MAX_VALUE;
        }
        return value * count;
    }

    sealed interface Element
            permits AssertionElement,
                    ConcatenationElement,
                    GapElement,
                    LiteralElement,
                    UnsupportedElement {}

    private record AssertionElement(Assertion assertion)
            implements Element {}

    private record ConcatenationElement(List<Element> elements)
            implements Element {}

    // The stops of a ONE_NON_STOP_CODE_POINT or ZERO_OR_MORE_NON_STOP_CODE_POINTS gap, and null for
    // every other gap.
    private record GapElement(Gap gap, DotStops stops)
            implements Element {}

    private record LiteralElement(byte[] bytes)
            implements Element {}

    private enum UnsupportedElement
            implements Element
    {
        INSTANCE
    }

    private enum Assertion
    {
        BEGIN_TEXT,
        END_TEXT,
        FINAL_LINE_END,
    }

    private static final class Analyzer
            extends RegexpWalker<Node>
    {
        private static final PreVisitResult<Node> CONTINUE = new PreVisitResult<>(null, false);
        private static final int[] NO_CHILD_LENGTHS = {};

        private final CaseFolding caseFolding;

        private Analyzer(CaseFolding caseFolding)
        {
            this.caseFolding = caseFolding;
        }

        @Override
        protected PreVisitResult<Node> preVisit(Regexp regexp, Node parentArgument)
        {
            return CONTINUE;
        }

        @Override
        protected Node postVisit(Regexp regexp, Node parentArgument, Node preArgument, List<Node> children)
        {
            return analyzeNode(regexp, children, caseFolding);
        }

        private static Node analyzeNode(Regexp regexp, List<Node> children, CaseFolding caseFolding)
        {
            int[] childLengths = children.isEmpty() ? NO_CHILD_LENGTHS : new int[children.size()];
            boolean hasCaptures = regexp.op() == RegexpOp.CAPTURE;
            boolean hasFoldCaseLiteral = (regexp.op() == RegexpOp.LITERAL || regexp.op() == RegexpOp.LITERAL_STRING) &&
                    (regexp.parseFlags() & FOLD_CASE) != 0;
            boolean hasNonGreedyRepetition = switch (regexp.op()) {
                case STAR, PLUS, QUEST, REPEAT -> (regexp.parseFlags() & NON_GREEDY) != 0;
                default -> false;
            };
            boolean hasUnsupportedPositionAssertions = isUnsupportedPositionAssertion(regexp);
            boolean childCanConsumeLineFeed = false;
            for (int childIndex = 0; childIndex < children.size(); childIndex++) {
                Node child = children.get(childIndex);
                childLengths[childIndex] = child.encodedLength;
                hasCaptures |= child.hasCaptures;
                hasFoldCaseLiteral |= child.hasFoldCaseLiteral;
                hasNonGreedyRepetition |= child.hasNonGreedyRepetition;
                hasUnsupportedPositionAssertions |= child.hasUnsupportedPositionAssertions;
                childCanConsumeLineFeed |= child.canConsumeLineFeed;
            }

            int encodedLength = MatchLength.combine(regexp, childLengths, caseFolding);
            int maximumLength = maximumLength(regexp, children, caseFolding);

            return new Node(
                    encodedLength,
                    maximumLength,
                    anchoredAtStart(regexp, children),
                    endAnchorSlack(regexp, children),
                    hasCaptures,
                    hasFoldCaseLiteral,
                    hasNonGreedyRepetition,
                    hasUnsupportedPositionAssertions,
                    canConsumeLineFeed(regexp, childCanConsumeLineFeed),
                    elements(regexp, children));
        }

        @Override
        protected Node shortVisit(Regexp regexp, Node parentArgument)
        {
            throw new AssertionError("short visit is not used");
        }
    }

    /// @param anchoredAtStart whether every match starts at the context start
    /// @param endAnchorSlack the most bytes a match can end before the context end, or
    ///         [#NOT_END_ANCHORED]
    record Node(
            int encodedLength,
            int maximumLength,
            boolean anchoredAtStart,
            int endAnchorSlack,
            boolean hasCaptures,
            boolean hasFoldCaseLiteral,
            boolean hasNonGreedyRepetition,
            boolean hasUnsupportedPositionAssertions,
            boolean canConsumeLineFeed,
            List<Element> elements) {}
}
