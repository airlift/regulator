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

import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;

import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;

/// An immutable compiled set of patterns searched with a single many-match DFA traversal.
/// Pattern IDs are assigned by [Builder#add(Slice)] and remain stable after compilation.
///
/// A set that builds never fails a search for memory. [Builder#build()] refuses a set whose
/// many-match DFA, after its initial tables, has no room for three of the largest states it can
/// reach, counting every match ID, plus the state hash table a reset keeps. That is everything a
/// full cache's reset must restore, so a search always goes on through resets.
public final class Re2Set
{
    public enum MatchMode
    {
        /// Find a match anywhere in the input.
        FIND,
        /// Match only at the beginning of the input.
        LOOKING_AT,
        /// Match the complete input.
        FULL,
    }

    /// The inputs of a set's compile, which decide equality: the patterns in ID order and every
    /// option the set compiles with. A set ignores `setEmptyMatchAfterMatch`, so it takes no part;
    /// `setUtf8EmptyMatchBoundaries` takes part in a UTF-8 set, whose assertions it keeps on
    /// character boundaries.
    private record CompileInputs(List<Slice> patterns, int parseFlags, byte syntaxOptions, long maxMemory, MatchMode matchMode, boolean utf8EmptyMatchBoundaries) {}

    private static final int INSTANCE_SIZE = SizeOf.instanceSize(Re2Set.class);
    private static final int COMPILE_INPUTS_INSTANCE_SIZE = SizeOf.instanceSize(CompileInputs.class);
    private static final int[] EMPTY_INT_ARRAY = new int[0];

    private final int size;
    private final Prog program;
    // Whether the set searches its program with the NFA because its many-match DFA did not fit
    // its budget; see Builder.buildFallingBackToNfa.
    private final boolean nfaOnly;
    private final CompileInputs compileInputs;
    // The hash of compileInputs, computed when the set compiles.
    private final int hash;

    private Re2Set(int size, Prog program, boolean nfaOnly, CompileInputs compileInputs)
    {
        this.size = size;
        this.program = program;
        this.nfaOnly = nfaOnly;
        this.compileInputs = compileInputs;
        this.hash = compileInputs.hashCode();
    }

    /// Creates a single-use builder. The supplied options are copied immediately. A set has no
    /// literal prefix scan, scan plan, or match iteration, so it ignores the options' byte
    /// frequencies, bytecode generation, and `setEmptyMatchAfterMatch`. In UTF-8,
    /// `setUtf8EmptyMatchBoundaries` keeps `\B` on character boundaries as it does for [Re2], so
    /// on malformed input too a set matches a pattern where [Re2] with the same options does,
    /// except that a set whose compiled program contains `\C` leaves `\B` as upstream defines
    /// it for every pattern in the set.
    /// A UTF-8 [MatchMode#FIND] set cannot skip an empty match, so with that option its
    /// [Builder#add(Slice)] rejects a pattern whose structure allows an empty match, even one such
    /// as `\b\B|a` whose assertions never hold together.
    public static Builder builder(Re2.Options options, MatchMode matchMode)
    {
        return new Builder(options, matchMode);
    }

    /// Returns the number of compiled patterns.
    public int size()
    {
        return size;
    }

    Dfa.DfaInstance dfaForDiagnostics()
    {
        return program == null ? null : program.cachedDfaIfPresent(Dfa.DfaInstance.Kind.MANY_MATCH);
    }

    /// Returns the budget the set with its many-match DFA needs, exactly as [Builder#build()]
    /// would have reported it, for a set [Builder#buildFallingBackToNfa()] built to search with
    /// the NFA, or 0 for a set with its DFA.
    long dfaRequiredMaxMemory()
    {
        return nfaOnly ? dfaRequiredMaxMemory(program) : 0;
    }

    // The least budget that builds a set over `program`, a compiled set program marked to reserve
    // what a cache reset restores, with its many-match DFA.
    private static long dfaRequiredMaxMemory(Prog program)
    {
        return Compiler.estimatedProgramMemory(program) + Dfa.DfaInstance.initializationMemory(program, Dfa.DfaInstance.Kind.MANY_MATCH);
    }

    /// Returns whether at least one pattern matches without allocating result storage.
    public boolean matchesAny(Slice text)
    {
        requireNonNull(text, "text is null");
        if (program == null) {
            return false;
        }
        if (nfaOnly) {
            return Nfa.searchMany(program, text);
        }

        Dfa.ManyMatchResult result = Dfa.searchMany(program, text);
        // The many-match DFA initializes only with room for what a reset restores (resetReserve in
        // its initialization), so a set that built never exhausts it; reaching this means an
        // internal invariant failed.
        if (result == Dfa.ManyMatchResult.RESOURCE_EXHAUSTED) {
            throw new RegexpMatchMemoryLimitException(compileInputs.maxMemory());
        }
        return result == Dfa.ManyMatchResult.MATCH;
    }

    /// Returns the IDs of every matching pattern. The order is unspecified.
    public int[] matchingPatternIds(Slice text)
    {
        requireNonNull(text, "text is null");
        if (program == null) {
            return EMPTY_INT_ARRAY;
        }

        int[] matches;
        if (nfaOnly) {
            matches = Nfa.searchManyIds(program, text, size);
        }
        else {
            matches = Dfa.searchManyIds(program, text, size);
            // Unreachable in a set that built, as in matchesAny; no partial result is returned.
            if (matches == Dfa.MANY_MATCH_RESOURCE_EXHAUSTED) {
                throw new RegexpMatchMemoryLimitException(compileInputs.maxMemory());
            }
        }
        if (matches == null) {
            return EMPTY_INT_ARRAY;
        }

        // The bitset of matched IDs, read in ascending order.
        int idCount = 0;
        for (int wordIndex = Dfa.MANY_MATCH_IDS_OFFSET; wordIndex < matches.length; wordIndex++) {
            idCount += Integer.bitCount(matches[wordIndex]);
        }
        if (idCount == 0) {
            return EMPTY_INT_ARRAY;
        }
        int[] patternIds = new int[idCount];
        int resultIndex = 0;
        for (int wordIndex = Dfa.MANY_MATCH_IDS_OFFSET; wordIndex < matches.length; wordIndex++) {
            int base = (wordIndex - Dfa.MANY_MATCH_IDS_OFFSET) * Integer.SIZE;
            for (int word = matches[wordIndex]; word != 0; word &= word - 1) {
                patternIds[resultIndex++] = base + Integer.numberOfTrailingZeros(word);
            }
        }
        return patternIds;
    }

    /// Returns an estimate of the heap bytes this set retains now, plus the native memory of its
    /// live DFA pointer tables: its copies of the pattern bytes, the inputs of its compile, its
    /// program, and the many-match DFA cache its searches have built so far. It reads the DFA
    /// without locking, while other threads search, and leaves out what [Re2#retainedSizeInBytes()]
    /// leaves out. Rarely, when concurrent growth or resets replace a DFA's tables throughout a
    /// read, the read reports that DFA's whole state budget in place of what its cache holds: a
    /// conservative over-report, not a leak.
    public long retainedSizeInBytes()
    {
        long size = INSTANCE_SIZE +
                COMPILE_INPUTS_INSTANCE_SIZE +
                RetainedSizeSupport.unmodifiableListSize(compileInputs.patterns()) +
                (program == null ? 0 : program.estimatedRetainedSize());
        for (Slice pattern : compileInputs.patterns()) {
            size += pattern.getRetainedSize();
        }
        return size;
    }

    /// Returns the memory budget this set was compiled with, in bytes: the value of the options'
    /// `setMaxMemory`, and the budget a [RegexpMatchMemoryLimitException] of this set reports as its
    /// [RegexpMatchMemoryLimitException#maxMemoryBytes()].
    public long maxMemoryBytes()
    {
        return compileInputs.maxMemory();
    }

    /// Returns whether `other` is a set compiled from equal patterns, added in the same order,
    /// with the same match mode and equal option values the set compiles with.
    @Override
    public boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Re2Set that)) {
            return false;
        }
        return hash == that.hash && compileInputs.equals(that.compileInputs);
    }

    @Override
    public int hashCode()
    {
        return hash;
    }

    public static final class Builder
    {
        private final Re2.Options options;
        private final MatchMode matchMode;
        // Whether the options apply setUtf8EmptyMatchBoundaries, which keeps the set's assertions
        // on character boundaries as it does for a UTF-8 Re2; see builder.
        private final boolean utf8EmptyMatchBoundaries;
        // Whether add rejects a pattern that can match empty; see builder.
        private final boolean rejectsEmptyMatches;
        private final List<Regexp> patterns = new ArrayList<>();
        private final List<Slice> sources = new ArrayList<>();
        private boolean built;

        private Builder(Re2.Options options, MatchMode matchMode)
        {
            this.options = requireNonNull(options, "options is null")
                    .copy()
                    .setNeverCapture(true);
            this.matchMode = requireNonNull(matchMode, "matchMode is null");
            this.utf8EmptyMatchBoundaries = this.options.appliesUtf8EmptyMatchBoundaries();
            this.rejectsEmptyMatches = matchMode == MatchMode.FIND && utf8EmptyMatchBoundaries;
        }

        /// Adds a copied pattern and returns its stable pattern ID. If validation or parsing fails,
        /// the builder remains unchanged.
        ///
        /// @throws IllegalArgumentException if this is a UTF-8 [MatchMode#FIND] set whose options
        ///         enable `setUtf8EmptyMatchBoundaries` and the structure of `pattern` allows an
        ///         empty match. The set reports which patterns match, not where, so it cannot skip
        ///         an empty match that splits a character, as [Re2#find(Slice)] of the pattern
        ///         would.
        public int add(Slice pattern)
        {
            requireNotBuilt();
            requireNonNull(pattern, "pattern is null");

            int parseFlags = options.parseFlags();
            Slice patternCopy = pattern.copy();
            ParseResult result = RegexpParser.parse(patternCopy, parseFlags, options.syntaxOptions());
            // The set compiles no program of the pattern alone, so its parse tree decides, by
            // structure: assertions that never hold together still count as matching empty.
            if (rejectsEmptyMatches && MatchLength.analyze(result.regexp(), CaseFolding.RE2).minimum() == 0) {
                throw new IllegalArgumentException("a UTF-8 FIND set with setUtf8EmptyMatchBoundaries cannot hold a pattern whose structure allows an empty match: " +
                        patternCopy.toStringUtf8());
            }
            int patternId = patterns.size();
            Regexp matchMarker = Regexp.haveMatch(parseFlags, patternId);
            Regexp regexp = result.regexp();

            if (regexp.op() == RegexpOp.CONCAT) {
                List<Regexp> subexpressions = new ArrayList<>(regexp.childCount() + 1);
                for (int i = 0; i < regexp.childCount(); i++) {
                    subexpressions.add(regexp.child(i));
                }
                subexpressions.add(matchMarker);
                patterns.add(Regexp.concat(parseFlags, subexpressions));
            }
            else {
                patterns.add(Regexp.concat(parseFlags, List.of(regexp, matchMarker)));
            }
            sources.add(patternCopy);
            return patternId;
        }

        /// Returns the number of patterns added so far.
        public int size()
        {
            requireNotBuilt();
            return patterns.size();
        }

        /// Compiles an immutable set and invalidates this builder.
        ///
        /// @throws RegexpCompileMemoryLimitException if the set does not fit the options' budget.
        ///         When the program fits and the DFA does not, it reports the least budget that
        ///         builds the set. When the program itself is rejected, the required budget it
        ///         reports counts the program alone, without the start-up reserve of the
        ///         many-match DFA: room for twenty states as its initialization gate sizes them,
        ///         without match IDs, and separately for what a cache reset restores. A retry with
        ///         that budget can need two or more times as much, at any set size.
        public Re2Set build()
        {
            return build(false);
        }

        /// Compiles an immutable set as [#build()] does and invalidates this builder, except that
        /// when the program fits the options' budget and the many-match DFA does not, it returns a
        /// set that searches the program with the NFA instead of throwing. That set keeps the
        /// compiled program, with the NFA tables, which are built now rather than by the first
        /// search, and its searches find the same IDs, more slowly. The budget's rest, which the
        /// DFA would get, goes unused. The set reports, as [Re2Set#dfaRequiredMaxMemory()], the
        /// budget [#build()] would have reported.
        ///
        /// @throws RegexpCompileMemoryLimitException if the program does not fit the options'
        ///         budget, reporting what [#build()] reports
        Re2Set buildFallingBackToNfa()
        {
            return build(true);
        }

        private Re2Set build(boolean fallBackToNfa)
        {
            requireNotBuilt();
            built = true;

            int parseFlags = options.parseFlags();
            CompileInputs compileInputs = new CompileInputs(List.copyOf(sources), parseFlags, options.syntaxOptions(), options.maxMemory(), matchMode, utf8EmptyMatchBoundaries);
            sources.clear();
            int patternCount = patterns.size();
            if (patternCount == 0) {
                return new Re2Set(0, null, false, compileInputs);
            }

            Regexp regexp = patternCount == 1
                    ? patterns.getFirst()
                    : Regexp.alternate(parseFlags, patterns);
            patterns.clear();

            // The program compiles with the whole budget. A rejection reports a lower bound on
            // what the program needs, without the many-match DFA beside it, which only a compiled
            // program can measure.
            Prog program;
            try {
                program = Compiler.compileSet(regexp, matchMode == MatchMode.FIND, matchMode == MatchMode.FULL, options.maxMemory(), utf8EmptyMatchBoundaries);
            }
            catch (RegexpCompileMemoryLimitException e) {
                throw Compiler.withRequiredBudget(e, options.maxMemory(), Compiler.requiredSetBudget(e, options.maxMemory(), regexp, matchMode == MatchMode.FIND));
            }
            // The many-match DFA gets what the program leaves, and needs room to initialize and to
            // restore what a cache reset drops, so no search fails for memory. The completed
            // program tells exactly how much.
            program.markManyMatchResetReserveRequired();
            if (program.getCachedDfa(Dfa.DfaInstance.Kind.MANY_MATCH) == null) {
                if (!fallBackToNfa) {
                    throw new RegexpCompileMemoryLimitException(options.maxMemory(), dfaRequiredMaxMemory(program));
                }
                // The program's charge covers the NFA tables, which are built now rather than by
                // the first search.
                program.getOrCreateNoSubmatchTables();
                return new Re2Set(patternCount, program, true, compileInputs);
            }
            return new Re2Set(patternCount, program, false, compileInputs);
        }

        private void requireNotBuilt()
        {
            if (built) {
                throw new IllegalStateException("Re2Set builder has already built a set");
            }
        }
    }
}
