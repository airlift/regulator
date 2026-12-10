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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.function.Predicate;

import static io.airlift.regulator.Prefilter.PrefilterOp.ALL;
import static io.airlift.regulator.Prefilter.PrefilterOp.AND;
import static io.airlift.regulator.Prefilter.PrefilterOp.ATOM;
import static io.airlift.regulator.Prefilter.PrefilterOp.NONE;
import static io.airlift.regulator.Prefilter.PrefilterOp.OR;

/// Extracts byte-string guards from a regular expression.
final class Prefilter
{
    // Upstream's visit limit for building a regexp's guard information.
    private static final int MAX_VISITS = 100_000;

    enum PrefilterOp
    {
        ALL(0),
        NONE(1),
        ATOM(2),
        AND(3),
        OR(4);

        private final int canonicalOrder;

        PrefilterOp(int canonicalOrder)
        {
            this.canonicalOrder = canonicalOrder;
        }

        int canonicalOrder()
        {
            return canonicalOrder;
        }
    }

    private PrefilterOp op;
    private final Slice atom;
    private final Deque<Prefilter> children;

    private Prefilter(PrefilterOp op)
    {
        this(op, null);
    }

    private Prefilter(PrefilterOp op, Slice atom)
    {
        this.op = op;
        this.atom = atom;
        this.children = new ArrayDeque<>(2);
    }

    PrefilterOp op()
    {
        return op;
    }

    Slice atom()
    {
        return atom;
    }

    List<Prefilter> children()
    {
        return List.copyOf(children);
    }

    boolean retainChildren(Predicate<Prefilter> keepChild)
    {
        children.removeIf(child -> !keepChild.test(child));
        return !children.isEmpty();
    }

    /// Returns the prefilter of a pattern from `parsed`, the parse it was compiled from, or null
    /// when the pattern is too large to filter. Upstream's FromRE2 reads the parse tree from the
    /// compiled pattern, which here does not keep it. The tree is simplified with the parse's case
    /// folding in `dialect`, as the compiler simplifies it, and each literal rune becomes atom
    /// bytes under `canonicalization`, the rule the collection applies to the searched text. A
    /// rune that is no character of the text gives no atom ([#givesNoAtom]). Simplification
    /// expands counted repetition into copies, so it is bounded by `maxMemory`, the pattern's
    /// compile budget: the compiler can hold a huge count of a class compactly, but its expansion
    /// need not fit, and such a pattern stays unfiltered, as does one whose walk takes too many
    /// visits.
    static Prefilter fromParsed(ParseResult parsed, Compiler.Dialect dialect, AtomCanonicalization canonicalization, long maxMemory)
    {
        Regexp regexp;
        try {
            regexp = Simplifier.simplify(parsed.regexp(), parsed.caseFolding(), dialect, maxMemory);
        }
        catch (RegexpCompileMemoryLimitException _) {
            return null;
        }
        Info info = buildInfo(regexp, canonicalization);
        if (info == null) {
            return null;
        }
        return info.takeMatch();
    }

    private Prefilter simplify()
    {
        if (op != AND && op != OR) {
            return this;
        }
        if (children.isEmpty()) {
            op = (op == AND) ? ALL : NONE;
            return this;
        }
        if (children.size() == 1) {
            return children.getFirst().simplify();
        }
        return this;
    }

    private static Prefilter and(Prefilter left, Prefilter right)
    {
        return andOr(AND, left, right);
    }

    private static Prefilter or(Prefilter left, Prefilter right)
    {
        return andOr(OR, left, right);
    }

    private static Prefilter andOr(PrefilterOp operation, Prefilter left, Prefilter right)
    {
        left = left.simplify();
        right = right.simplify();

        if (left.op.canonicalOrder() > right.op.canonicalOrder()) {
            Prefilter swap = left;
            left = right;
            right = swap;
        }

        if (left.op == ALL || left.op == NONE) {
            if ((left.op == ALL && operation == AND) || (left.op == NONE && operation == OR)) {
                return right;
            }
            return left;
        }

        if (left.op == operation && right.op == operation) {
            // The left's children come first, as upstream. Upstream appends the right's to the
            // left's, which copies the whole growing side at each level when nested guards grow
            // on the right, so here the smaller list moves into the larger.
            if (left.children.size() >= right.children.size()) {
                left.children.addAll(right.children);
                return left;
            }
            for (Prefilter child : left.children.reversed()) {
                right.children.addFirst(child);
            }
            return right;
        }
        if (right.op == operation) {
            Prefilter swap = left;
            left = right;
            right = swap;
        }
        if (left.op == operation) {
            left.children.add(right);
            return left;
        }

        Prefilter result = new Prefilter(operation);
        result.children.add(left);
        result.children.add(right);
        return result;
    }

    private static Prefilter fromString(Slice atom)
    {
        return new Prefilter(ATOM, atom);
    }

    private static Prefilter orStrings(NavigableSet<Slice> strings)
    {
        simplifyStringSet(strings);
        Prefilter result = new Prefilter(NONE);
        for (Slice string : strings) {
            result = or(result, fromString(string));
        }
        return result;
    }

    // Removes every string that contains a shorter one. The set orders strings by length, so only
    // the strings past the current one's length can contain it, and a set of many strings of one
    // length, such as a large alternation of short literals, needs no pairwise checks.
    private static void simplifyStringSet(NavigableSet<Slice> strings)
    {
        List<Slice> ordered = new ArrayList<>(strings);
        int longerIndex = 0;
        for (int currentIndex = 0; currentIndex < ordered.size(); currentIndex++) {
            Slice current = ordered.get(currentIndex);
            if (current.length() == 0) {
                continue;
            }
            while (longerIndex < ordered.size() && ordered.get(longerIndex).length() <= current.length()) {
                longerIndex++;
            }
            for (int candidateIndex = longerIndex; candidateIndex < ordered.size(); candidateIndex++) {
                Slice candidate = ordered.get(candidateIndex);
                if (candidate.indexOf(current) >= 0) {
                    strings.remove(candidate);
                }
            }
        }
    }

    /// Returns the guard information for a simplified regexp, or null when the walk takes more
    /// than [#MAX_VISITS] visits, which leaves the regexp unfiltered as in upstream. A shared
    /// node counts once per reference to it. The walk keeps its nesting on the heap, because
    /// deep group nesting and expanded repetition chains leave simplified regexps thousands of
    /// levels deep.
    private static Info buildInfo(Regexp regexp, AtomCanonicalization canonicalization)
    {
        InfoWalker walker = new InfoWalker(canonicalization);
        Info info = walker.walkExponential(regexp, null, MAX_VISITS);
        if (walker.stoppedEarly) {
            return null;
        }
        return info;
    }

    private static final class InfoWalker
            extends RegexpWalker<Info>
    {
        private static final PreVisitResult<Info> CONTINUE = new PreVisitResult<>(null, false);

        private final AtomCanonicalization canonicalization;
        private boolean stoppedEarly;

        private InfoWalker(AtomCanonicalization canonicalization)
        {
            this.canonicalization = canonicalization;
        }

        @Override
        protected PreVisitResult<Info> preVisit(Regexp regexp, Info parentValue)
        {
            return CONTINUE;
        }

        @Override
        protected Info postVisit(Regexp regexp, Info parentValue, Info preValue, List<Info> childInfos)
        {
            return switch (regexp.op()) {
                case NO_MATCH -> Info.noMatch();
                case EMPTY_MATCH, BEGIN_LINE, END_LINE, BEGIN_TEXT, END_TEXT, WORD_BOUNDARY, NO_WORD_BOUNDARY -> Info.emptyString();
                case LITERAL -> literalRuns(new int[] {regexp.rune()}, runesAreRawBytes(regexp), canonicalization);
                case LITERAL_STRING -> literalRuns(regexp.runes(), runesAreRawBytes(regexp), canonicalization);
                case CONCAT -> concat(childInfos);
                case ALTERNATE -> alternate(childInfos);
                case STAR -> Info.star(childInfos.getFirst());
                case QUEST -> Info.quest(childInfos.getFirst());
                case PLUS -> Info.plus(childInfos.getFirst());
                case ANY_CHAR, ANY_BYTE -> Info.anyMatch();
                case CHAR_CLASS -> Info.characterClass(regexp.charClass(), runesAreRawBytes(regexp), canonicalization);
                case CAPTURE -> childInfos.getFirst();
                case REPEAT, HAVE_MATCH -> Info.anyMatch();
            };
        }

        @Override
        protected Info shortVisit(Regexp regexp, Info parentValue)
        {
            stoppedEarly = true;
            return Info.anyMatch();
        }

        // Whether `regexp` is a node whose runes are raw bytes, such as a Rust byte-mode byte
        // literal, read by a UTF-8 rule. Under a Latin-1 rule every rune is a byte already.
        private boolean runesAreRawBytes(Regexp regexp)
        {
            return canonicalization.readsUtf8() && (regexp.parseFlags() & Regexp.LATIN1) != 0;
        }
    }

    /// Returns the guard information of a literal string, whose runes are raw bytes when
    /// `rawBytes` is set. A rune that gives no atom ([#givesNoAtom(int,boolean)]) places no
    /// constraint on the prefilter, and the string requires each run of the other runes, as the
    /// AND of their atoms.
    private static Info literalRuns(int[] runes, boolean rawBytes, AtomCanonicalization canonicalization)
    {
        List<Info> pieces = new ArrayList<>();
        int runStart = 0;
        for (int index = 0; index < runes.length; index++) {
            if (givesNoAtom(runes[index], rawBytes)) {
                if (index > runStart) {
                    pieces.add(literalString(Arrays.copyOfRange(runes, runStart, index), canonicalization));
                }
                pieces.add(Info.anyMatch());
                runStart = index + 1;
            }
        }
        if (pieces.isEmpty()) {
            return literalString(runes, canonicalization);
        }
        if (runStart < runes.length) {
            pieces.add(literalString(Arrays.copyOfRange(runes, runStart, runes.length), canonicalization));
        }
        return concat(pieces);
    }

    // Whether a rune of a literal or class gives no atom. A surrogate code point, which an RE2
    // pattern can name, is no Unicode scalar value, so it has no canonical fold. A raw byte above
    // 0x7F, read by a UTF-8 rule, is no character of its own: `\xC3\x89` is the bytes of `É`,
    // which the rule canonicalizes to `é`, and it preserves a lone `\x89`.
    private static boolean givesNoAtom(int rune, boolean rawBytes)
    {
        if (rawBytes) {
            return rune > 0x7F;
        }
        return rune >= Character.MIN_SURROGATE && rune <= Character.MAX_SURROGATE;
    }

    private static Info literalString(int[] runes, AtomCanonicalization canonicalization)
    {
        if (runes.length == 0) {
            return Info.noMatch();
        }

        // Each rune yields one canonical string, so upstream's rune-by-rune concatenation yields
        // one string. It is built at once rather than by repeated concatenation, which copies the
        // whole string at each rune.
        return Info.exactString(canonicalization.atom(runes));
    }

    private static Info concat(List<Info> childInfos)
    {
        Info result = null;
        Info exact = null;
        // A child with one string appends the same suffix to every string of the exact run, which
        // leaves the run's size, and so the size check, unchanged. Such suffixes are joined when the
        // run's strings are next needed, rather than copying every string once per child.
        List<Slice> pendingSuffixes = new ArrayList<>();
        for (Info childInfo : childInfos) {
            if (!childInfo.isExact || (exact != null && !exactCrossProductFits(childInfo.exact.size(), exact.exact.size()))) {
                result = Info.and(result, Info.appendSuffixes(exact, pendingSuffixes));
                exact = null;
                result = Info.and(result, childInfo);
            }
            else if (exact != null && childInfo.exact.size() == 1) {
                pendingSuffixes.add(childInfo.exact.getFirst());
            }
            else {
                exact = Info.concat(Info.appendSuffixes(exact, pendingSuffixes), childInfo);
            }
        }
        return Info.and(result, Info.appendSuffixes(exact, pendingSuffixes));
    }

    // Whether two exact sets may form a cross product; long because huge sets would overflow int.
    static boolean exactCrossProductFits(int leftSize, int rightSize)
    {
        return (long) leftSize * rightSize <= 16;
    }

    private static Info alternate(List<Info> childInfos)
    {
        Info result = childInfos.getFirst();
        for (int childIndex = 1; childIndex < childInfos.size(); childIndex++) {
            result = Info.alternate(result, childInfos.get(childIndex));
        }
        return result;
    }

    private static Slice concatSlices(Slice left, Slice right)
    {
        Slice result = Slices.allocate(left.length() + right.length());
        result.setBytes(0, left);
        result.setBytes(left.length(), right);
        return result;
    }

    private static NavigableSet<Slice> newStringSet()
    {
        return new TreeSet<>(Comparator.comparingInt(Slice::length).thenComparing(Slice::compareTo));
    }

    private static final class Info
    {
        private final NavigableSet<Slice> exact = newStringSet();
        private boolean isExact;
        private Prefilter match;

        private Prefilter takeMatch()
        {
            if (isExact) {
                match = orStrings(exact);
                isExact = false;
            }
            return match;
        }

        private static Info concat(Info left, Info right)
        {
            if (left == null) {
                return right;
            }

            Info result = new Info();
            for (Slice leftString : left.exact) {
                for (Slice rightString : right.exact) {
                    result.exact.add(concatSlices(leftString, rightString));
                }
            }
            result.isExact = true;
            return result;
        }

        // Appends the joined suffixes to every string of an exact run, consuming them.
        private static Info appendSuffixes(Info exact, List<Slice> suffixes)
        {
            if (suffixes.isEmpty()) {
                return exact;
            }

            int suffixLength = 0;
            for (Slice suffix : suffixes) {
                suffixLength += suffix.length();
            }
            Slice joinedSuffix = Slices.allocate(suffixLength);
            int offset = 0;
            for (Slice suffix : suffixes) {
                joinedSuffix.setBytes(offset, suffix);
                offset += suffix.length();
            }
            suffixes.clear();

            Info result = new Info();
            for (Slice string : exact.exact) {
                result.exact.add(concatSlices(string, joinedSuffix));
            }
            result.isExact = true;
            return result;
        }

        private static Info and(Info left, Info right)
        {
            if (left == null) {
                return right;
            }
            if (right == null) {
                return left;
            }

            Info result = new Info();
            result.match = Prefilter.and(left.takeMatch(), right.takeMatch());
            return result;
        }

        private static Info alternate(Info left, Info right)
        {
            if (left.isExact && right.isExact) {
                // As upstream, the larger set takes in the smaller, so a wide alternation does not
                // copy its whole set at each alternative. Each Info has one owner, which passes it
                // here and does not use it again, so the larger can be reused.
                Info larger = left.exact.size() >= right.exact.size() ? left : right;
                Info smaller = larger == left ? right : left;
                larger.exact.addAll(smaller.exact);
                return larger;
            }

            Info result = new Info();
            result.match = Prefilter.or(left.takeMatch(), right.takeMatch());
            return result;
        }

        private static Info quest(Info ignored)
        {
            return anyMatch();
        }

        private static Info star(Info info)
        {
            return quest(info);
        }

        private static Info plus(Info info)
        {
            Info result = new Info();
            result.match = info.takeMatch();
            return result;
        }

        private static Info exactString(Slice string)
        {
            Info result = new Info();
            result.exact.add(string);
            result.isExact = true;
            return result;
        }

        // A class of more than 10 runes, or one holding a rune that gives no atom, places no
        // constraint on the prefilter.
        private static Info characterClass(CharClass characterClass, boolean rawBytes, AtomCanonicalization canonicalization)
        {
            if (characterClass.runeCount() > 10) {
                return anyMatch();
            }

            Info result = new Info();
            for (RuneRange range : characterClass.ranges()) {
                for (int rune = range.low(); rune <= range.high(); rune++) {
                    if (givesNoAtom(rune, rawBytes)) {
                        return anyMatch();
                    }
                    result.exact.add(canonicalization.atom(new int[] {rune}));
                }
            }
            result.isExact = true;
            return result;
        }

        private static Info noMatch()
        {
            Info result = new Info();
            result.match = new Prefilter(NONE);
            return result;
        }

        private static Info anyMatch()
        {
            Info result = new Info();
            result.match = new Prefilter(ALL);
            return result;
        }

        private static Info emptyString()
        {
            return exactString(Slices.EMPTY_SLICE);
        }
    }
}
