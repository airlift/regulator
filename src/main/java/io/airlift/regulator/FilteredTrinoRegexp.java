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

import java.util.List;
import java.util.OptionalLong;

import static java.util.Objects.requireNonNull;

/// An immutable collection of Trino-language patterns with a literal-atom prefilter, the
/// [TrinoRegexp] counterpart of [FilteredRe2].
///
/// [#matchingPatternIds(Slice)] and [#firstMatchResult(Slice)] search the input for the atoms
/// themselves, with an atom search the collection builds. Alternatively, a caller searches the
/// canonicalized input returned by [#canonicalizeText(Slice)] for the byte strings in [#atoms()],
/// then supplies the IDs of the atoms found in the input. Either way, the prefilter rejects
/// impossible patterns before each remaining candidate is verified by its own pattern. Atoms and
/// text are canonicalized with Trino's full case folding, which folds `ß` to `ss`, as a
/// case-insensitive Trino pattern does when `(?i)strasse` matches `straße`, so a pattern that
/// matches the text is always a candidate. When the atom search with its many-match DFA exceeds
/// the budget set by [Builder#setAtomSearchMaxMemory(long)], the collection keeps its program
/// alone, within the same budget, and searches it with the NFA, which finds the same atoms more
/// slowly. When even the program exceeds the budget or the compiler's instruction limit, the
/// collection builds without an atom search, and only the methods taking found atom IDs match.
public final class FilteredTrinoRegexp
{
    /// A pattern ID and the match that pattern finds.
    public record PatternMatch(int patternId, MatchResult result)
    {
        public PatternMatch
        {
            requireNonNull(result, "result is null");
        }
    }

    private static final int DEFAULT_MINIMUM_ATOM_LENGTH = 3;
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(FilteredTrinoRegexp.class);
    private static final AtomCanonicalization CANONICALIZATION = AtomCanonicalization.TRINO_FULL_UTF8;
    // A TrinoRegexp holds its engine rather than extending it, so candidates are verified with the
    // Trino operations: contains, and the first find of a matcher retaining every group.
    private static final FilteredPatterns.Verifier<TrinoRegexp> VERIFIER = new FilteredPatterns.Verifier<>()
    {
        @Override
        public boolean find(TrinoRegexp pattern, Slice text)
        {
            return pattern.contains(text);
        }

        @Override
        public MatchResult findResult(TrinoRegexp pattern, Slice text)
        {
            TrinoRegexpMatcher matcher = pattern.matcher(text);
            if (!matcher.find()) {
                return null;
            }
            int[] groups = new int[2 * (matcher.groupCount() + 1)];
            for (int group = 0; group <= matcher.groupCount(); group++) {
                groups[2 * group] = matcher.start(group);
                groups[2 * group + 1] = matcher.end(group);
            }
            return new MatchResult(text, groups, pattern.namedCapturingGroups());
        }

        // A matcher retaining groups beyond group zero runs its engine's find, which takes the
        // anchored submatch route where the engine has it. The group check comes first because a
        // literal-alternation or literal-set pattern, which has no groups, has no engine.
        @Override
        public boolean findResultSkipsDfa(TrinoRegexp pattern)
        {
            return pattern.capturingGroupCount() > 0 && pattern.re2().hasAnchoredSubmatchRoute();
        }

        @Override
        public long retainedSizeInBytes(TrinoRegexp pattern)
        {
            return pattern.retainedSizeInBytes();
        }

        @Override
        public ByteFrequencies byteFrequencies(TrinoRegexp pattern)
        {
            return pattern.byteFrequencies();
        }
    };

    private final FilteredPatterns<TrinoRegexp> core;

    private FilteredTrinoRegexp(FilteredPatterns<TrinoRegexp> core)
    {
        this.core = requireNonNull(core, "core is null");
    }

    /// Creates a single-use builder with the default three-byte minimum atom length.
    public static Builder builder()
    {
        return builder(DEFAULT_MINIMUM_ATOM_LENGTH);
    }

    /// Creates a single-use builder with the supplied non-negative minimum atom length.
    public static Builder builder(int minimumAtomLength)
    {
        return new Builder(minimumAtomLength);
    }

    /// Returns the number of compiled patterns.
    public int patternCount()
    {
        return core.patternCount();
    }

    /// Returns the compiled pattern with the supplied pattern ID.
    public TrinoRegexp pattern(int patternId)
    {
        return core.pattern(patternId);
    }

    /// Returns copies of the distinct canonical atoms that a caller supplying found atom IDs must
    /// search for. The atoms are matched literally against [#canonicalizeText(Slice)].
    public List<Slice> atoms()
    {
        return core.atoms();
    }

    /// Returns an estimate of the heap bytes this collection retains now, plus the native memory of
    /// its live DFA pointer tables: each pattern's [TrinoRegexp#retainedSizeInBytes()], with a byte
    /// distribution several patterns share counted once, the prefilter tree, the atoms, and the
    /// atom search's [Re2Set#retainedSizeInBytes()]. Each pattern keeps its own memory budget, which
    /// [TrinoRegexp#maxMemoryBytes()] returns, and the atom search keeps the budget
    /// [Builder#setAtomSearchMaxMemory(long)] sets. Rarely, when concurrent growth or resets
    /// replace a DFA's tables throughout a read, the read reports that DFA's whole state budget in
    /// place of what its cache holds: a conservative over-report, not a leak.
    public long retainedSizeInBytes()
    {
        return INSTANCE_SIZE + core.retainedSizeInBytes();
    }

    /// Returns a lower bound on the budget a rebuilt collection needs for its atom search's
    /// many-match DFA, exact when the atom search's program fit and only the DFA did not, for a
    /// collection whose atom search did not fit [Builder#setAtomSearchMaxMemory(long)] with its
    /// DFA. Such a collection searches the atoms with the NFA alone, or, when even the program did
    /// not fit, has no atom search; in that case the figure counts the program alone, as
    /// [RegexpCompileMemoryLimitException#requiredMaxMemoryBytes()] describes. It is empty when the
    /// atom search was built with its DFA, when there are no atoms, and when no figure is known, as
    /// for an atom search past the compiler's instruction limit, which no budget lifts.
    public OptionalLong atomSearchRequiredMaxMemoryBytes()
    {
        return core.atomSearchRequiredMaxMemoryBytes();
    }

    /// Returns a canonical copy of `text` suitable for literal searches using [#atoms()].
    ///
    /// Each valid UTF-8 code point is replaced with its full case fold under Unicode 18.0.0
    /// CaseFolding.txt statuses C and F, the folding of Trino patterns, so `ß` becomes `ss` and
    /// the copy can be up to three times as long as `text`. Invalid UTF-8 bytes are preserved.
    /// Every operation that searches the atoms makes this copy, so its length must fit in one Java
    /// array.
    public Slice canonicalizeText(Slice text)
    {
        return core.canonicalizeText(text);
    }

    /// Returns ascending pattern IDs that may match based only on the supplied atom IDs. IDs that
    /// name no atom in [#atoms()] are ignored, and a repeated ID counts once.
    public int[] potentialPatternIds(int[] matchedAtomIds)
    {
        return core.potentialPatternIds(matchedAtomIds);
    }

    /// Returns ascending IDs of every pattern that matches after atom prefiltering.
    public int[] matchingPatternIds(Slice text, int[] matchedAtomIds)
    {
        return core.matchingPatternIds(text, matchedAtomIds);
    }

    /// Returns the first pattern in ID order that matches after atom prefiltering, or -1.
    public int firstMatchingPatternId(Slice text, int[] matchedAtomIds)
    {
        return core.firstMatchingPatternId(text, matchedAtomIds);
    }

    /// Returns ascending IDs of every pattern that matches `text`, searching the atoms itself.
    ///
    /// The atom search reads a [canonical copy][#canonicalizeText(Slice)] of `text`, and the
    /// candidates the prefilter accepts are verified against `text` itself, as
    /// [#matchingPatternIds(Slice,int\[\])] verifies them.
    ///
    /// @throws IllegalStateException if even the atom search's program exceeded its budget or the
    ///         compiler's instruction limit, so the collection has none
    public int[] matchingPatternIds(Slice text)
    {
        return core.matchingPatternIds(text);
    }

    /// Returns the first pattern in ID order that matches `text`, with its match, or `null` when no
    /// pattern matches, searching the atoms itself.
    ///
    /// The atom search reads a [canonical copy][#canonicalizeText(Slice)] of `text`, and the
    /// candidates the prefilter accepts are searched in `text` itself with a
    /// [TrinoRegexp#matcher(Slice)], and the first match, with every capturing group, is
    /// returned. For a candidate with capturing groups that qualifies for an anchored capture
    /// search, this first runs [TrinoRegexp#contains(Slice)]. A miss rules the candidate out; a
    /// match runs a second search for the captures, which can skip the DFA when the text fits
    /// OnePass or BitState.
    ///
    /// @throws IllegalStateException if even the atom search's program exceeded its budget or the
    ///         compiler's instruction limit, so the collection has none
    public PatternMatch firstMatchResult(Slice text)
    {
        return core.firstMatchResult(text, PatternMatch::new);
    }

    // The atom search, or null when there are no atoms or its program exceeds its budget or the
    // compiler's instruction limit.
    Re2Set atomSearchForDiagnostics()
    {
        return core.atomSearchForDiagnostics();
    }

    /// Returns whether `other` is a collection built with the same minimum atom length and atom
    /// search budget from equal patterns, added in the same order. Patterns compare as
    /// [TrinoRegexp#equals(Object)] does, so each pattern's options take part, and the atoms follow
    /// from these inputs. The atom search budget takes part as an [Re2Set]'s budget does.
    @Override
    public boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        return other instanceof FilteredTrinoRegexp that && core.equals(that.core);
    }

    @Override
    public int hashCode()
    {
        return core.hashCode();
    }

    public static final class Builder
    {
        private final FilteredPatterns.Builder<TrinoRegexp> core;

        private Builder(int minimumAtomLength)
        {
            core = new FilteredPatterns.Builder<>("FilteredTrinoRegexp", VERIFIER, minimumAtomLength);
        }

        /// Compiles and adds a copied pattern, returning its stable pattern ID. If validation or
        /// compilation fails, the builder remains unchanged.
        public int add(Slice pattern, TrinoRegexp.Options options)
        {
            core.requireNotBuilt();
            requireNonNull(pattern, "pattern is null");
            requireNonNull(options, "options is null");

            Slice patternCopy = pattern.copy();
            ParseResult parsed = TrinoRegexpParser.parse(patternCopy, TrinoRegexp.PARSE_FLAGS);
            TrinoRegexp compiledPattern = TrinoRegexp.compileParsed(patternCopy, parsed, options);
            Prefilter prefilter = Prefilter.fromParsed(parsed, Compiler.Dialect.TRINO, CANONICALIZATION, options.maxMemory());
            return core.add(compiledPattern, prefilter);
        }

        /// Returns the number of patterns added so far.
        public int size()
        {
            return core.size();
        }

        /// Sets the positive compilation and DFA-cache memory budget, in bytes, of the atom search
        /// that [FilteredTrinoRegexp#matchingPatternIds(Slice)] and
        /// [FilteredTrinoRegexp#firstMatchResult(Slice)] run. The default is
        /// [Re2.Options#DEFAULT_MAX_MEMORY], a pattern's default budget. When the atom search with
        /// its many-match DFA exceeds this budget, the collection drops the DFA and keeps the atom
        /// search's program alone, within the same budget, searched with the NFA: it finds the same
        /// atoms, more slowly. When even the program exceeds this budget or the compiler's
        /// instruction limit, the collection builds without an atom search, and the methods taking
        /// found atom IDs still work, but [FilteredTrinoRegexp#matchingPatternIds(Slice)] and
        /// [FilteredTrinoRegexp#firstMatchResult(Slice)] throw [IllegalStateException], naming the
        /// budget needed, when one is known. Whether the collection fell back to the NFA or has no
        /// atom search, [FilteredTrinoRegexp#atomSearchRequiredMaxMemoryBytes()] reports a lower
        /// bound on the budget a rebuild needs for the atom search's DFA, when one is known.
        public Builder setAtomSearchMaxMemory(long bytes)
        {
            core.setAtomSearchMaxMemory(bytes);
            return this;
        }

        /// Compiles an immutable collection, with the atom search over its atoms, and invalidates
        /// this builder. When the atom search with its many-match DFA exceeds the budget set by
        /// [#setAtomSearchMaxMemory(long)], the collection keeps the atom search's program alone,
        /// searched with the NFA, if it fits that budget and the compiler's instruction limit, and
        /// otherwise builds without an atom search: the methods taking found atom IDs still work,
        /// and the methods that search the atoms themselves throw [IllegalStateException].
        /// [#setAtomSearchMaxMemory(long)] describes both outcomes.
        public FilteredTrinoRegexp build()
        {
            return new FilteredTrinoRegexp(core.build(CANONICALIZATION));
        }
    }
}
