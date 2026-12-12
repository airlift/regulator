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
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

/// The language-independent part of a filtered pattern collection: the prefilter tree over its
/// patterns, the atoms, the atom search, and the loops that verify the candidates the prefilter
/// accepts. A public collection such as [FilteredRe2] parses and compiles each pattern in its own
/// language, builds its [Prefilter], and holds one of these, which verifies candidates through
/// the collection's [Verifier] and canonicalizes text with its [AtomCanonicalization].
///
/// The atom search is a FIND [Re2Set] with each atom, quoted, as the member whose ID is the atom's
/// index. When the set with its many-match DFA exceeds its budget, the collection keeps its program
/// alone, within the same budget, and searches it with the NFA, which finds the same atoms more
/// slowly. When even the program exceeds the budget or the compiler's instruction limit, the
/// collection builds without an atom search, and only the methods taking found atom IDs match.
final class FilteredPatterns<P>
{
    /// How a collection verifies its candidate patterns and sizes them. A collection of compiled
    /// patterns uses [#compiledPatternVerifier(Function)]; one whose patterns are not
    /// [CompiledPattern]s, such as [TrinoRegexp]s, which hold their engine rather than extend it,
    /// supplies its own.
    interface Verifier<P>
    {
        /// Returns whether `pattern` matches anywhere in `text`.
        boolean find(P pattern, Slice text);

        /// Returns the first match of `pattern` in `text`, or `null` when it does not match, which
        /// is exactly when [#find] returns false.
        MatchResult findResult(P pattern, Slice text);

        /// Returns whether [#findResult] of `pattern` can skip the DFA and extract captures with
        /// OnePass or BitState from the text start, so that a text it does not match can cost it
        /// more than [#find], which the DFA usually answers.
        boolean findResultSkipsDfa(P pattern);

        /// Returns the retained size of `pattern`, including its byte distribution.
        long retainedSizeInBytes(P pattern);

        /// Returns the byte distribution `pattern` was compiled with, which other patterns may
        /// share.
        ByteFrequencies byteFrequencies(P pattern);
    }

    /// Creates a public collection's match from a pattern ID and the match that pattern finds.
    @FunctionalInterface
    interface PatternMatchFactory<M>
    {
        M create(int patternId, MatchResult result);
    }

    // No atom search budget compiles the atoms.
    private static final long ATOM_SEARCH_FITS_NO_BUDGET = -1;
    private static final int[] EMPTY_INT_ARRAY = new int[0];
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(FilteredPatterns.class);

    // The public collection's name, for exception messages.
    private final String collectionName;
    private final Verifier<P> verifier;
    private final int minimumAtomLength;
    private final List<P> patterns;
    private final PrefilterTree prefilterTree;
    private final List<Slice> atoms;
    private final AtomCanonicalization canonicalization;
    private final long atomSearchMaxMemory;
    // A FIND set whose member ID is each atom's index in atoms, searched with the NFA alone when
    // the set with its many-match DFA exceeds atomSearchMaxMemory but its program does not, or null
    // when there are no atoms or the program exceeds atomSearchMaxMemory or the compiler's
    // instruction limit. Null with atoms means the methods that search the atoms themselves cannot
    // run.
    private final Re2Set atomSearch;
    // The lower bound on the budget the atom search with its many-match DFA needs, as the set
    // reported it for its missing DFA or the failed set build proved it for a rejected program;
    // ATOM_SEARCH_FITS_NO_BUDGET when its program exceeds the compiler's instruction limit, which
    // no budget lifts; or 0 when no bound is known or the DFA was built. Only the number is kept:
    // the failed build's exception can hold compiler state.
    private final long atomSearchRequiredMaxMemory;
    // The hash of the minimum atom length, the atom search budget, and the patterns, which decide
    // equality, computed when the collection compiles.
    private final int hash;

    private FilteredPatterns(
            String collectionName,
            Verifier<P> verifier,
            int minimumAtomLength,
            List<P> patterns,
            PrefilterTree prefilterTree,
            List<Slice> atoms,
            AtomCanonicalization canonicalization,
            long atomSearchMaxMemory,
            Re2Set atomSearch,
            long atomSearchRequiredMaxMemory)
    {
        this.collectionName = requireNonNull(collectionName, "collectionName is null");
        this.verifier = requireNonNull(verifier, "verifier is null");
        this.minimumAtomLength = minimumAtomLength;
        this.patterns = List.copyOf(patterns);
        this.prefilterTree = requireNonNull(prefilterTree, "prefilterTree is null");
        this.atoms = atoms.stream()
                .map(Slice::copy)
                .toList();
        this.canonicalization = requireNonNull(canonicalization, "canonicalization is null");
        this.atomSearchMaxMemory = atomSearchMaxMemory;
        this.atomSearch = atomSearch;
        this.atomSearchRequiredMaxMemory = atomSearchRequiredMaxMemory;
        this.hash = 31 * (31 * minimumAtomLength + Long.hashCode(atomSearchMaxMemory)) + this.patterns.hashCode();
    }

    /// Returns the verifier of a collection of compiled patterns, which reads each pattern's byte
    /// distribution with `byteFrequencies`.
    static <P extends CompiledPattern> Verifier<P> compiledPatternVerifier(Function<P, ByteFrequencies> byteFrequencies)
    {
        requireNonNull(byteFrequencies, "byteFrequencies is null");
        return new Verifier<>()
        {
            @Override
            public boolean find(P pattern, Slice text)
            {
                return pattern.find(text);
            }

            @Override
            public MatchResult findResult(P pattern, Slice text)
            {
                return pattern.findResult(text);
            }

            @Override
            public boolean findResultSkipsDfa(P pattern)
            {
                return pattern.capturingGroupCount() > 0 && pattern.hasAnchoredSubmatchRoute();
            }

            @Override
            public long retainedSizeInBytes(P pattern)
            {
                return pattern.retainedSizeInBytes();
            }

            @Override
            public ByteFrequencies byteFrequencies(P pattern)
            {
                return byteFrequencies.apply(pattern);
            }
        };
    }

    int patternCount()
    {
        return patterns.size();
    }

    P pattern(int patternId)
    {
        return patterns.get(patternId);
    }

    /// Returns copies of the distinct canonical atoms.
    List<Slice> atoms()
    {
        return atoms.stream()
                .map(Slice::copy)
                .toList();
    }

    /// Returns an estimate of the heap bytes this core retains now, plus the native memory of its
    /// live DFA pointer tables: each pattern's size, with a byte distribution several patterns
    /// share counted once, the prefilter tree, the atoms, and the atom search's
    /// [Re2Set#retainedSizeInBytes()].
    long retainedSizeInBytes()
    {
        long size = INSTANCE_SIZE + RetainedSizeSupport.unmodifiableListSize(patterns) + prefilterTree.estimatedRetainedSize() +
                (atomSearch == null ? 0 : atomSearch.retainedSizeInBytes());
        // Each pattern counts its custom byte distribution, which patterns added with the same
        // one share, so a shared distribution is counted once.
        Set<ByteFrequencies> countedFrequencies = null;
        for (P pattern : patterns) {
            size += verifier.retainedSizeInBytes(pattern);
            ByteFrequencies frequencies = verifier.byteFrequencies(pattern);
            long frequenciesSize = frequencies.estimatedRetainedSize();
            if (frequenciesSize != 0) {
                if (countedFrequencies == null) {
                    countedFrequencies = Collections.newSetFromMap(new IdentityHashMap<>());
                }
                if (!countedFrequencies.add(frequencies)) {
                    size -= frequenciesSize;
                }
            }
        }
        // The atoms are a list from Stream.toList, which holds an array of exactly their count.
        if (!atoms.isEmpty()) {
            size += RetainedSizeSupport.instanceSize(atoms.getClass()) + SizeOf.sizeOfObjectArray(atoms.size());
        }
        for (Slice atom : atoms) {
            size += atom.getRetainedSize();
        }
        return size;
    }

    /// Returns the lower bound on the budget a rebuilt collection needs for its atom search's
    /// many-match DFA, or empty when the DFA was built, there are no atoms, or no figure is known.
    OptionalLong atomSearchRequiredMaxMemoryBytes()
    {
        return atomSearchRequiredMaxMemory > 0 ? OptionalLong.of(atomSearchRequiredMaxMemory) : OptionalLong.empty();
    }

    /// Returns a canonical copy of `text` suitable for literal searches using [#atoms()].
    Slice canonicalizeText(Slice text)
    {
        return canonicalization.canonicalizeText(text);
    }

    /// Returns ascending pattern IDs that may match based only on the supplied atom IDs. IDs that
    /// name no atom are ignored, and a repeated ID counts once.
    int[] potentialPatternIds(int[] matchedAtomIds)
    {
        requireNonNull(matchedAtomIds, "matchedAtomIds is null");
        return prefilterTree.regexpMatches(matchedAtomIds);
    }

    /// Returns ascending IDs of every pattern that matches after atom prefiltering.
    int[] matchingPatternIds(Slice text, int[] matchedAtomIds)
    {
        requireNonNull(text, "text is null");
        int[] potentialPatternIds = potentialPatternIds(matchedAtomIds);
        int matchingPatternCount = 0;
        for (int patternId : potentialPatternIds) {
            if (verifier.find(patterns.get(patternId), text)) {
                potentialPatternIds[matchingPatternCount] = patternId;
                matchingPatternCount++;
            }
        }
        return matchingPatternCount == potentialPatternIds.length ? potentialPatternIds : Arrays.copyOf(potentialPatternIds, matchingPatternCount);
    }

    /// Returns the first pattern in ID order that matches after atom prefiltering, or -1.
    int firstMatchingPatternId(Slice text, int[] matchedAtomIds)
    {
        requireNonNull(text, "text is null");
        for (int patternId : potentialPatternIds(matchedAtomIds)) {
            if (verifier.find(patterns.get(patternId), text)) {
                return patternId;
            }
        }
        return -1;
    }

    /// Returns ascending IDs of every pattern that matches `text`, searching the atoms itself.
    int[] matchingPatternIds(Slice text)
    {
        return matchingPatternIds(text, matchedAtomIds(text));
    }

    /// Returns the first pattern in ID order that matches `text`, with its match, as `factory`
    /// creates it, or `null` when no pattern matches, searching the atoms itself. Each candidate
    /// runs [Verifier#findResult]. A candidate whose capture search can skip the DFA, as
    /// [Verifier#findResultSkipsDfa] reports, runs [Verifier#find] first: a miss rules the
    /// candidate out, and a match runs the capture search.
    <M> M firstMatchResult(Slice text, PatternMatchFactory<M> factory)
    {
        for (int patternId : potentialPatternIds(matchedAtomIds(text))) {
            P pattern = patterns.get(patternId);
            if (verifier.findResultSkipsDfa(pattern) && !verifier.find(pattern, text)) {
                continue;
            }
            MatchResult result = verifier.findResult(pattern, text);
            if (result != null) {
                return factory.create(patternId, result);
            }
        }
        return null;
    }

    // The IDs of the atoms found in the canonical copy of text, in no particular order; the
    // prefilter tree marks each atom's entries and needs no order.
    private int[] matchedAtomIds(Slice text)
    {
        requireNonNull(text, "text is null");
        // Checked first: a collection without its atom search must not report that no atom matched.
        if (atomSearch == null && !atoms.isEmpty()) {
            if (atomSearchRequiredMaxMemory == ATOM_SEARCH_FITS_NO_BUDGET) {
                throw new IllegalStateException("%s atom search over the collection's %s atoms exceeds the compiler's instruction limit, so no atomSearchMaxMemory compiles it; only the methods taking found atom IDs work".formatted(collectionName, atoms.size()));
            }
            String required = atomSearchRequiredMaxMemory > 0 ? " and needs at least %s bytes".formatted(atomSearchRequiredMaxMemory) : "";
            throw new IllegalStateException("%s atom search over the collection's %s atoms exceeds atomSearchMaxMemory (%s bytes)%s; rebuild the collection with a larger %s.Builder.setAtomSearchMaxMemory".formatted(collectionName, atoms.size(), atomSearchMaxMemory, required, collectionName));
        }
        if (atomSearch == null) {
            return EMPTY_INT_ARRAY;
        }
        return atomSearch.matchingPatternIds(canonicalizeText(text));
    }

    // The atom search, or null when there are no atoms or its program exceeds its budget or the
    // compiler's instruction limit.
    Re2Set atomSearchForDiagnostics()
    {
        return atomSearch;
    }

    /// Returns whether `other` holds the same minimum atom length and atom search budget, and
    /// patterns equal in ID order. The public collection checks its own type.
    @Override
    public boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FilteredPatterns<?> that)) {
            return false;
        }
        return hash == that.hash &&
                minimumAtomLength == that.minimumAtomLength &&
                atomSearchMaxMemory == that.atomSearchMaxMemory &&
                patterns.equals(that.patterns);
    }

    @Override
    public int hashCode()
    {
        return hash;
    }

    /// The single-use builder of a core. The public collection's builder validates, parses, and
    /// compiles each pattern, then adds it here with its prefilter.
    static final class Builder<P>
    {
        private final String collectionName;
        private final Verifier<P> verifier;
        private final int minimumAtomLength;
        private final List<P> patterns = new ArrayList<>();
        private final PrefilterTree.Builder prefilterTreeBuilder;
        private long atomSearchMaxMemory = Re2.Options.DEFAULT_MAX_MEMORY;
        private boolean built;

        Builder(String collectionName, Verifier<P> verifier, int minimumAtomLength)
        {
            this.collectionName = requireNonNull(collectionName, "collectionName is null");
            this.verifier = requireNonNull(verifier, "verifier is null");
            if (minimumAtomLength < 0) {
                throw new IllegalArgumentException("minimumAtomLength is negative: " + minimumAtomLength);
            }
            this.minimumAtomLength = minimumAtomLength;
            prefilterTreeBuilder = new PrefilterTree.Builder(minimumAtomLength);
        }

        /// Adds a compiled pattern with its prefilter, null when the pattern is too large to
        /// filter, returning its stable pattern ID. A null prefilter, like one that places no
        /// constraint, leaves the pattern a candidate for every text.
        int add(P pattern, Prefilter prefilter)
        {
            requireNotBuilt();
            requireNonNull(pattern, "pattern is null");
            int patternId = patterns.size();
            patterns.add(pattern);
            prefilterTreeBuilder.add(prefilter);
            return patternId;
        }

        int size()
        {
            requireNotBuilt();
            return patterns.size();
        }

        void setAtomSearchMaxMemory(long bytes)
        {
            requireNotBuilt();
            if (bytes <= 0) {
                throw new IllegalArgumentException("atomSearchMaxMemory must be greater than zero: " + bytes);
            }
            atomSearchMaxMemory = bytes;
        }

        /// Compiles an immutable core, with the atom search over its atoms, and invalidates this
        /// builder. Every added prefilter must have built its atoms with `canonicalization`, which
        /// the core applies to the searched text.
        FilteredPatterns<P> build(AtomCanonicalization canonicalization)
        {
            requireNotBuilt();
            built = true;
            PrefilterTree prefilterTree = prefilterTreeBuilder.build();
            List<Slice> atoms = prefilterTreeBuilder.atoms();
            for (Slice atom : atoms) {
                canonicalization.checkAtom(atom);
            }
            // A set whose program fits its budget and whose DFA does not is searched with the NFA,
            // which needs no DFA beside the program, and reports the budget its DFA needs.
            Re2Set atomSearch = null;
            long atomSearchRequiredMaxMemory = 0;
            try {
                atomSearch = buildAtomSearch(atoms, canonicalization);
                if (atomSearch != null) {
                    atomSearchRequiredMaxMemory = atomSearch.dfaRequiredMaxMemory();
                }
            }
            catch (RegexpCompileMemoryLimitException e) {
                // The program does not fit the budget or the compiler's instruction limit. The
                // methods taking found atom IDs need no atom search, so the collection builds
                // without it. Any other compile failure of quoted atoms is a bug, and propagates.
                atomSearchRequiredMaxMemory = e.fitsNoBudget() ? ATOM_SEARCH_FITS_NO_BUDGET : e.requiredMaxMemoryBytes().orElse(0);
            }
            return new FilteredPatterns<>(collectionName, verifier, minimumAtomLength, patterns, prefilterTree, atoms, canonicalization, atomSearchMaxMemory, atomSearch, atomSearchRequiredMaxMemory);
        }

        // A FIND set with each atom, quoted, as the member whose ID is the atom's index, searched
        // with the NFA alone when its many-match DFA does not fit, or null when there are no
        // atoms. The atoms are canonical bytes matched literally, as
        // AtomCanonicalization.atomSearchOptions describes.
        private Re2Set buildAtomSearch(List<Slice> atoms, AtomCanonicalization canonicalization)
        {
            if (atoms.isEmpty()) {
                return null;
            }
            Re2Set.Builder builder = Re2Set.builder(canonicalization.atomSearchOptions().setMaxMemory(atomSearchMaxMemory), Re2Set.MatchMode.FIND);
            for (Slice atom : atoms) {
                builder.add(Re2.quote(atom));
            }
            return builder.buildFallingBackToNfa();
        }

        /// Throws when this builder has already built a collection.
        void requireNotBuilt()
        {
            if (built) {
                throw new IllegalStateException(collectionName + " builder has already built a collection");
            }
        }
    }
}
