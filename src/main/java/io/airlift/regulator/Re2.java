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
import io.airlift.slice.DynamicSliceOutput;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;

import java.util.Arrays;

import static java.util.Objects.requireNonNull;

/// A compiled RE2 pattern.
///
/// Instances are immutable and thread-safe. Matching operates directly on [Slice] byte ranges;
/// offsets are byte offsets relative to the logical Slice, not its backing array.
@SuppressWarnings("CharUsedInArithmeticContext")
public sealed class Re2
        extends CompiledPattern
        permits Re2.ByteTableRe2,
                Re2.ClassRunRe2,
                Re2.EmptyMatchFilterRe2,
                Re2.ExactLiteralRe2,
                Re2.FixedWidthRe2,
                Re2.LiteralAlternationRe2,
                Re2.LiteralKernelRe2,
                Re2.LiteralSetRe2,
                Re2.ScanPlanRe2
{
    /// The result of replacing every non-overlapping match.
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification = "Slice values are deliberate zero-copy results")
    public record ReplaceAllResult(int replacementCount, Slice result) {}

    /// Mutable compilation options. Compilation snapshots every option, so later changes do not
    /// affect an existing [Re2]. Options instances are not thread-safe.
    public static final class Options
    {
        public static final int DEFAULT_MAX_MEMORY = 24 << 20;

        public enum Encoding
        {
            UTF8,
            LATIN1,
        }

        private long maxMemory = DEFAULT_MAX_MEMORY;
        private ByteFrequencies byteFrequencies = ByteFrequencies.uniform();
        private boolean generateBytecode;
        private Encoding encoding = Encoding.UTF8;
        private boolean posixSyntax;
        private boolean longestMatch;
        private boolean literal;
        private boolean neverNewline;
        private boolean dotMatchesNewline;
        private boolean neverCapture;
        private boolean caseSensitive = true;
        private boolean perlClasses;
        private boolean wordBoundary;
        private boolean oneLine;
        private boolean extendedUnicodeProperties;
        private boolean anyByteEscape = true;
        private boolean utf8EmptyMatchBoundaries;
        private boolean emptyMatchAfterMatch = true;

        private Options() {}

        /// Creates options for RE2's Perl-like UTF-8 syntax and leftmost-first matching.
        public static Options defaults()
        {
            return new Options();
        }

        /// Creates UTF-8 POSIX options with leftmost-longest matching.
        public static Options posix()
        {
            Options options = new Options();
            options.posixSyntax = true;
            options.longestMatch = true;
            return options;
        }

        /// Creates Perl-like options that interpret patterns and inputs as Latin-1 bytes.
        public static Options latin1()
        {
            Options options = new Options();
            options.encoding = Encoding.LATIN1;
            return options;
        }

        Options copy()
        {
            Options copy = new Options();
            copy.maxMemory = maxMemory;
            copy.byteFrequencies = byteFrequencies;
            copy.generateBytecode = generateBytecode;
            copy.encoding = encoding;
            copy.posixSyntax = posixSyntax;
            copy.longestMatch = longestMatch;
            copy.literal = literal;
            copy.neverNewline = neverNewline;
            copy.dotMatchesNewline = dotMatchesNewline;
            copy.neverCapture = neverCapture;
            copy.caseSensitive = caseSensitive;
            copy.perlClasses = perlClasses;
            copy.wordBoundary = wordBoundary;
            copy.oneLine = oneLine;
            copy.extendedUnicodeProperties = extendedUnicodeProperties;
            copy.anyByteEscape = anyByteEscape;
            copy.utf8EmptyMatchBoundaries = utf8EmptyMatchBoundaries;
            copy.emptyMatchAfterMatch = emptyMatchAfterMatch;
            return copy;
        }

        long maxMemory()
        {
            return maxMemory;
        }

        /// Sets the positive compilation, DFA-cache and capture-search memory budget in bytes.
        public Options setMaxMemory(long maxMemory)
        {
            if (maxMemory <= 0) {
                throw new IllegalArgumentException("maxMemory must be greater than zero: " + maxMemory);
            }
            this.maxMemory = maxMemory;
            return this;
        }

        ByteFrequencies byteFrequencies()
        {
            return byteFrequencies;
        }

        /// Sets the byte-frequency distribution that chooses which byte of a literal a candidate
        /// scan probes. Matching reads only the chosen offsets; the compiled pattern keeps the
        /// distribution only to compare it with other compiles. The default,
        /// [ByteFrequencies#uniform()], keeps first-byte scanning. The distribution also ranks the
        /// folded byte pairs and folded runs that case-insensitive prefix scans probe, decides
        /// whether a find scans for a folded run behind a leading assertion's literal in place of
        /// that literal, and decides which three-byte runs are rare enough to scan, with
        /// [ByteFrequencies#englishText()] in place of the default.
        public Options setByteFrequencies(ByteFrequencies byteFrequencies)
        {
            this.byteFrequencies = requireNonNull(byteFrequencies, "byteFrequencies is null");
            return this;
        }

        boolean generateBytecode()
        {
            return generateBytecode;
        }

        /// When enabled, compilation generates a hidden class for an eligible pattern, so each
        /// operation that would run its specialized scan runs dedicated bytecode instead.
        /// Operations that take another route keep it. Patterns that are not eligible, or whose
        /// class cannot be generated, compile as they do without this option. Latin-1 and
        /// longest-match patterns have no specialized scan, so they are never eligible. Disabled by
        /// default.
        ///
        /// @see Re2#usesGeneratedBytecode()
        public Options setGenerateBytecode(boolean generateBytecode)
        {
            this.generateBytecode = generateBytecode;
            return this;
        }

        Encoding encoding()
        {
            return encoding;
        }

        public Options setEncoding(Encoding encoding)
        {
            this.encoding = requireNonNull(encoding, "encoding is null");
            return this;
        }

        public Options setPosixSyntax(boolean posixSyntax)
        {
            this.posixSyntax = posixSyntax;
            return this;
        }

        boolean longestMatch()
        {
            return longestMatch;
        }

        public Options setLongestMatch(boolean longestMatch)
        {
            this.longestMatch = longestMatch;
            return this;
        }

        public Options setLiteral(boolean literal)
        {
            this.literal = literal;
            return this;
        }

        public Options setNeverNewline(boolean neverNewline)
        {
            this.neverNewline = neverNewline;
            return this;
        }

        public Options setDotMatchesNewline(boolean dotMatchesNewline)
        {
            this.dotMatchesNewline = dotMatchesNewline;
            return this;
        }

        public Options setNeverCapture(boolean neverCapture)
        {
            this.neverCapture = neverCapture;
            return this;
        }

        public Options setCaseSensitive(boolean caseSensitive)
        {
            this.caseSensitive = caseSensitive;
            return this;
        }

        public Options setPerlClasses(boolean perlClasses)
        {
            this.perlClasses = perlClasses;
            return this;
        }

        public Options setWordBoundary(boolean wordBoundary)
        {
            this.wordBoundary = wordBoundary;
            return this;
        }

        public Options setOneLine(boolean oneLine)
        {
            this.oneLine = oneLine;
            return this;
        }

        /// Enables extended Unicode property classes in `\p` and `\P` expressions using
        /// Regulator's pinned Unicode 18.0 database. When enabled, property lookup supports
        /// `General_Category` (including `Cn`, `Assigned`, `ASCII`, `Any`, `LC`, and `Cs`),
        /// `Script`, `Script_Extensions`, `Age`, `Grapheme_Cluster_Break`, `Word_Break`,
        /// `Sentence_Break`, binary properties such as `White_Space` and `Emoji`, loose alias
        /// matching, and `name=value`, `name:value`, and `name!=value` forms in addition to
        /// RE2's `\p{^...}` negation. Every name RE2 accepts by default keeps its group except
        /// `C`, which gains the unassigned code points (`Cn`): `^\pC$` matches U+0378 only with
        /// this option. Has no effect when POSIX syntax disables Unicode groups.
        /// Disabled by default for upstream RE2 compatibility.
        public Options setExtendedUnicodeProperties(boolean extendedUnicodeProperties)
        {
            this.extendedUnicodeProperties = extendedUnicodeProperties;
            return this;
        }

        /// Controls whether RE2's `\C` any-byte escape is accepted. Disabling this rejects `\C`
        /// as an invalid escape in both UTF-8 and Latin-1 modes; in UTF-8 mode, that keeps
        /// non-empty matches from consuming raw bytes inside multi-byte UTF-8 characters. Pair with
        /// [#setUtf8EmptyMatchBoundaries(boolean)] to also keep zero-width matches such as `\B` on
        /// UTF-8 character boundaries. Has no effect when POSIX syntax already rejects `\C`.
        /// Enabled by default for upstream RE2 compatibility.
        public Options setAnyByteEscape(boolean anyByteEscape)
        {
            this.anyByteEscape = anyByteEscape;
            return this;
        }

        /// Whether [#setUtf8EmptyMatchBoundaries(boolean)] applies: it is enabled, and the
        /// encoding is UTF-8, since it has no effect in Latin-1.
        boolean appliesUtf8EmptyMatchBoundaries()
        {
            return utf8EmptyMatchBoundaries && encoding == Encoding.UTF8;
        }

        /// Controls whether empty matches in UTF-8 mode must fall on character boundaries. When
        /// enabled, a search skips an empty match, such as `\B`, that splits a valid multi-byte
        /// UTF-8 character, or fails it when the search is anchored. The characters are those of
        /// the whole Slice for a one-shot search and of the region for a [RegexpMatcher]. The
        /// search filters the match it selected, so a skipped empty alternative can shadow a `\C`
        /// alternative at the same offset; pair this with [#setAnyByteEscape(boolean)] disabled
        /// so no match on valid UTF-8 input can split a character of the search context. A
        /// matcher's region edges count as boundaries, so a caller who needs whole-Slice
        /// boundaries must not start or end a region inside a character. Has no effect in Latin-1
        /// mode.
        ///
        /// The option also keeps `\B` on character boundaries: `\B` holds before a continuation
        /// byte only at an edge of the search context, the whole Slice for a one-shot search and
        /// the region for a [RegexpMatcher]. So a search selects an empty `\B` that splits a
        /// character only at a region edge inside one, never at a [RegexpMatcher#find(int)]
        /// start. On malformed UTF-8 the same holds before a continuation byte that continues no
        /// character: `\B` on the lone byte `0x80` matches at both of its edges, but on `a`
        /// followed by two such bytes only at the end, and `é\B` does not match `é` followed by
        /// one. A pattern whose compiled program contains `\C` leaves `\B` as upstream defines
        /// it, and relies on the filter alone.
        ///
        /// An unanchored search that finds an empty match splitting a character searches again
        /// one byte later. With `\B` on character boundaries, the search stays linear. For a
        /// pattern whose compiled program contains `\C`, those retries can make a single one-shot
        /// search or [RegexpMatcher#find()] call take time quadratic in its input.
        ///
        /// A one-shot search of a pattern that can match empty that is given no capture array,
        /// such as `find(Slice)`, allocates a two-element span array unless it is anchored at a
        /// character boundary.
        ///
        /// A UTF-8 [Re2Set] with this enabled keeps `\B` on character boundaries too, unless the
        /// set's compiled program contains `\C`, which leaves `\B` as upstream defines it for
        /// every pattern in the set. In [Re2Set.MatchMode#FIND] mode a set cannot filter its
        /// matches, so it rejects a pattern whose structure allows an empty match. Disabled by
        /// default for upstream RE2 compatibility.
        public Options setUtf8EmptyMatchBoundaries(boolean utf8EmptyMatchBoundaries)
        {
            this.utf8EmptyMatchBoundaries = utf8EmptyMatchBoundaries;
            return this;
        }

        /// Controls whether repeated searches via [RegexpMatcher#find()], [#count(Slice)], and
        /// [#forEachMatch(Slice,MatchSpanConsumer)] return an empty match at the end offset of
        /// the previous match (such as the trailing empty match of `a*` on `"a"`). Disabling this
        /// skips such empty matches in both UTF-8 and Latin-1 modes, as [#replaceAll] does and as
        /// the upstream C++ library's only all-match loop, `GlobalReplace`, does. On malformed
        /// UTF-8, each API still steps past an empty match as it does with this enabled. Enabled
        /// by default, which keeps the matcher's JDK rule of permitting one empty match where the
        /// previous match ended.
        public Options setEmptyMatchAfterMatch(boolean emptyMatchAfterMatch)
        {
            this.emptyMatchAfterMatch = emptyMatchAfterMatch;
            return this;
        }

        int parseFlags()
        {
            int flags = Regexp.CLASS_NEWLINE;
            if (encoding == Encoding.LATIN1) {
                flags |= Regexp.LATIN1;
            }
            if (!posixSyntax) {
                flags |= Regexp.LIKE_PERL;
            }
            if (literal) {
                flags |= Regexp.LITERAL;
            }
            if (neverNewline) {
                flags |= Regexp.NEVER_NEWLINE;
            }
            if (dotMatchesNewline) {
                flags |= Regexp.DOT_MATCHES_NEWLINE;
            }
            if (neverCapture) {
                flags |= Regexp.NEVER_CAPTURE;
            }
            if (!caseSensitive) {
                flags |= Regexp.FOLD_CASE;
            }
            if (perlClasses) {
                flags |= Regexp.PERL_CLASSES;
            }
            if (wordBoundary) {
                flags |= Regexp.PERL_WORD_BOUNDARY;
            }
            if (oneLine) {
                flags |= Regexp.ONE_LINE;
            }
            return flags;
        }

        /// The syntax options the parser reads beside the parse flags; see [RegexpParser].
        byte syntaxOptions()
        {
            byte syntaxOptions = 0;
            if (extendedUnicodeProperties) {
                syntaxOptions |= RegexpParser.EXTENDED_UNICODE_PROPERTIES;
            }
            if (!anyByteEscape) {
                syntaxOptions |= RegexpParser.NO_ANY_BYTE_ESCAPE;
            }
            return syntaxOptions;
        }

        /// The empty-match filters these options ask for, as [RegexpMatcher] bits, including the
        /// UTF-8 boundary bit that a Latin-1 pattern drops; see [EmptyMatchFilterRe2].
        byte emptyMatchOptions()
        {
            byte filter = 0;
            if (!emptyMatchAfterMatch) {
                filter |= RegexpMatcher.SKIP_EMPTY_MATCH_AFTER_MATCH;
            }
            if (utf8EmptyMatchBoundaries) {
                filter |= RegexpMatcher.UTF8_EMPTY_MATCH_BOUNDARIES;
            }
            return filter;
        }
    }

    /// The inputs of a compile, which decide equality: the pattern bytes and every option that
    /// can change what the compile builds, including those that change only performance, such as
    /// the memory budget, so that a cache keyed on patterns never returns one compiled differently.
    /// Each shape class and generated class keeps the inputs of the compile that built it, which
    /// adds this object of about 40 bytes to what a pattern retains, and for equality also keeps
    /// alive a custom [ByteFrequencies] distribution, a table of 256 doubles of about 2 KB. The
    /// syntax and empty-match options are each held in a byte, which fits in the object's padding
    /// with compressed references.
    private record CompileInputs(Slice pattern, int parseFlags, byte syntaxOptions, byte emptyMatchOptions, boolean longestMatch, long maxMemory, ByteFrequencies byteFrequencies, boolean generateBytecode, ScanPlanMode scanPlanMode) {}

    private final CompileInputs compileInputs;
    // The hash of compileInputs, computed when the pattern compiles.
    private final int hash;

    private Re2(Analysis analysis, CompileInputs compileInputs)
    {
        super(analysis);
        this.compileInputs = compileInputs;
        this.hash = compileInputs.hashCode();
    }

    private Re2(Re2 pattern)
    {
        super(pattern);
        this.compileInputs = pattern.compileInputs;
        this.hash = pattern.hash;
    }

    /// Constructs an instance of the analyzed pattern's shape class.
    private static Re2 create(Analysis analysis, CompileInputs compileInputs)
    {
        return switch (analysis.shape()) {
            case ENGINE -> {
                byte emptyMatchFilter = emptyMatchFilter(analysis, compileInputs);
                yield emptyMatchFilter == 0 ? new Re2(analysis, compileInputs) : new EmptyMatchFilterRe2(analysis, compileInputs, emptyMatchFilter);
            }
            case EXACT_LITERAL -> new ExactLiteralRe2(analysis, compileInputs);
            case LITERAL_KERNEL -> new LiteralKernelRe2(analysis, compileInputs);
            case LITERAL_ALTERNATION -> analysis.literalSetExtendingLiterals() == null ? new LiteralAlternationRe2(analysis, compileInputs) : new LiteralSetRe2(analysis, compileInputs);
            case FIXED_WIDTH -> new FixedWidthRe2(analysis, compileInputs);
            case CLASS_RUN -> new ClassRunRe2(analysis, compileInputs);
            case BYTE_TABLE -> new ByteTableRe2(analysis, compileInputs);
            case SCAN_PLAN -> new ScanPlanRe2(analysis, compileInputs);
        };
    }

    /// The empty-match filter bits an engine pattern applies: those its options ask for in its
    /// encoding when it can match empty, or none. Its test of whether the pattern can match empty
    /// repeats [CompiledPattern#canMatchEmpty()], which needs a constructed pattern; keep the two
    /// in step. It names no [EmptyMatchFilterRe2] member, so that a compile without the options
    /// never links that class, and the JIT still sees one implementation of each method it
    /// overrides.
    private static byte emptyMatchFilter(Analysis analysis, CompileInputs compileInputs)
    {
        byte emptyMatchFilter = compileInputs.emptyMatchOptions();
        if ((analysis.flags() & Regexp.LATIN1) != 0) {
            emptyMatchFilter &= ~RegexpMatcher.UTF8_EMPTY_MATCH_BOUNDARIES;
        }
        if (emptyMatchFilter == 0 || analysis.requiredPrefix() != null || !analysis.partialProg().canMatchEmpty()) {
            return 0;
        }
        return emptyMatchFilter;
    }

    /// Validates a pattern and returns its capture metadata without constructing a matching
    /// engine. Parse errors and capture numbering are the same as for [#compile(Slice)];
    /// compilation memory limits are not checked.
    public static PatternInfo parse(Slice pattern)
    {
        return parse(pattern, Options.defaults());
    }

    /// Parses as [#parse(Slice)] does, using the syntax settings in `options` at the time of the
    /// call. Settings that apply only to compilation or matching, such as the memory budget, have
    /// no effect. Neither the pattern nor `options` is retained.
    public static PatternInfo parse(Slice pattern, Options options)
    {
        requireNonNull(pattern, "pattern is null");
        requireNonNull(options, "options is null");
        return RegexpParser.parse(pattern, options.parseFlags(), options.syntaxOptions()).patternInfo();
    }

    /// Compiles a copied snapshot of `pattern` with [Options#defaults()].
    public static Re2 compile(Slice pattern)
    {
        return compile(pattern, Options.defaults());
    }

    static Re2 compile(Slice pattern, int flags)
    {
        requireNonNull(pattern, "pattern is null");
        return compile(pattern.copy(), flags, Options.DEFAULT_MAX_MEMORY, ByteFrequencies.uniform(), false, ScanPlanMode.DEFAULT);
    }

    /// Compiles a copied snapshot of `pattern` and the current option values.
    public static Re2 compile(Slice pattern, Options options)
    {
        requireNonNull(pattern, "pattern is null");
        requireNonNull(options, "options is null");
        return compile(pattern.copy(), options, ScanPlanMode.DEFAULT);
    }

    /// Compiles `pattern` as [#compile(Slice,Options)] does, but without a scan plan,
    /// so tests and benchmarks can compare a plan with the ordinary engine.
    static Re2 compileWithoutScanPlanForTesting(Slice pattern, Options options)
    {
        requireNonNull(pattern, "pattern is null");
        requireNonNull(options, "options is null");
        return compile(pattern.copy(), options, ScanPlanMode.DISABLED);
    }

    /// Compiles `pattern` as [#compile(Slice,Options)] does, but a scan plan
    /// continues every unanchored search on the ordinary engine before its first attempt.
    static Re2 compileForcingScanPlanHandoffForTesting(Slice pattern, Options options)
    {
        requireNonNull(pattern, "pattern is null");
        requireNonNull(options, "options is null");
        return compile(pattern.copy(), options, ScanPlanMode.FORCE_HANDOFF);
    }

    private static Re2 compile(Slice pattern, Options options, ScanPlanMode scanPlanMode)
    {
        int parseFlags = options.parseFlags();
        return compileParsed(pattern, RegexpParser.parse(pattern, parseFlags, options.syntaxOptions()), parseFlags, options, scanPlanMode);
    }

    /// Compiles `parsed`, the parse of `pattern` under `parseFlags` and the syntax options of
    /// `options`, as [#compile(Slice,Options)] compiles `pattern`. A compiled pattern does not
    /// keep its parse tree, so FilteredRe2 parses the pattern itself and builds its prefilter
    /// from the tree. The caller passes a private snapshot that it never mutates.
    static Re2 compileParsed(Slice pattern, ParseResult parsed, int parseFlags, Options options)
    {
        return compileParsed(pattern, parsed, parseFlags, options, ScanPlanMode.DEFAULT);
    }

    private static Re2 compileParsed(Slice pattern, ParseResult parsed, int parseFlags, Options options, ScanPlanMode scanPlanMode)
    {
        CompileInputs inputs = new CompileInputs(pattern, parseFlags, options.syntaxOptions(), options.emptyMatchOptions(), options.longestMatch(), options.maxMemory(), options.byteFrequencies(), options.generateBytecode(), scanPlanMode);
        // A UTF-8 search with setUtf8EmptyMatchBoundaries skips an empty match that splits a
        // character, so the assertions that could select one stay on character boundaries.
        boolean emptyAssertionsStayOnCharacterBoundaries = options.appliesUtf8EmptyMatchBoundaries();
        Re2 compiled = create(build(pattern, parsed, parseFlags, inputs.maxMemory(), inputs.byteFrequencies(), inputs.longestMatch(), Compiler.Dialect.RE2, scanPlanMode, emptyAssertionsStayOnCharacterBoundaries), inputs);
        if (inputs.generateBytecode()) {
            Re2 generated = CompiledScanRe2.create(compiled);
            if (generated != null) {
                return generated;
            }
        }
        return compiled;
    }

    /// Returns whether this compiled pattern has a class generated for it, which only
    /// [Options#setGenerateBytecode(boolean)] enables. Each operation of such a pattern that
    /// would run its specialized scan runs the generated class.
    @Override
    public boolean usesGeneratedBytecode()
    {
        return false;
    }

    /// Returns whether `other` is an RE2 pattern compiled from equal pattern bytes with equal
    /// effective option values, including those that change only performance, such as the memory
    /// budget. Two such compiles are equal whichever class each compile built, generated or not.
    @Override
    public final boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Re2 that)) {
            return false;
        }
        return hash == that.hash && compileInputs.equals(that.compileInputs);
    }

    @Override
    public final int hashCode()
    {
        return hash;
    }

    /// The byte distribution this pattern was compiled with, which other patterns may share.
    ByteFrequencies byteFrequencies()
    {
        return compileInputs.byteFrequencies();
    }

    @Override
    final long compileInputsRetainedSize(Slice compiledPattern)
    {
        return RetainedSizes.COMPILE_INPUTS_INSTANCE_SIZE +
                (compileInputs.pattern() == compiledPattern ? 0 : compileInputs.pattern().getRetainedSize()) +
                compileInputs.byteFrequencies().estimatedRetainedSize();
    }

    /// Replaces the first match using RE2 rewrite syntax (`\0` through `\9`).
    /// Returns `text` unchanged when there is no match.
    ///
    /// @throws RegexpRewriteException if the rewrite is invalid for this pattern
    public Slice replaceFirst(Slice text, Slice rewrite)
    {
        requireNonNull(text, "text is null");
        int captureSlotCount = validateRewrite(rewrite);

        int[] groupOffsets = new int[2 * captureSlotCount];
        if (!matchInto(text, Anchor.UNANCHORED, groupOffsets)) {
            return text;
        }

        int matchStart = groupOffsets[0];
        int matchEnd = groupOffsets[1];
        if (matchStart < 0 || matchEnd < matchStart) {
            throw new IllegalStateException("match engine returned invalid group zero boundaries");
        }

        DynamicSliceOutput out = new DynamicSliceOutput(text.length() + rewrite.length());
        appendBytes(out, text, 0, matchStart);
        rewrite(out, rewrite, text, groupOffsets, captureSlotCount);
        appendBytes(out, text, matchEnd, text.length() - matchEnd);
        return out.slice();
    }

    /// Replaces every non-overlapping match using RE2 rewrite syntax.
    ///
    /// @throws RegexpRewriteException if the rewrite is invalid for this pattern
    public ReplaceAllResult replaceAll(Slice text, Slice rewrite)
    {
        return replaceAll(text, rewrite, null);
    }

    /// Runs [#replaceAll] and returns the loop's count, when it ended, of scans in a row that
    /// found the long-window literal or one-of bytes near their start, or -1 where a scan found
    /// none; see `CompiledPattern.nearRequiredLiteralScansInLoop`. On text where every scan finds
    /// them near its start, that count is every scan the call made, which the loop's back-off
    /// stops at `RegexpMatcher.NEAR_REQUIRED_LITERAL_SCAN_LIMIT`. Only tests call it.
    int replaceAllNearLiteralScansForDiagnostics(Slice text, Slice rewrite)
    {
        int[] nearScans = new int[1];
        replaceAll(text, rewrite, nearScans);
        return nearScans[0];
    }

    // A null `nearScansResult`, as every production call passes, records nothing.
    private ReplaceAllResult replaceAll(Slice text, Slice rewrite, int[] nearScansResult)
    {
        requireNonNull(text, "text is null");
        int captureSlotCount = validateRewrite(rewrite);

        int[] groupOffsets = new int[2 * captureSlotCount];
        byte[] bytes = text.byteArray();
        int base = text.byteArrayOffset();
        int end = base + text.length();
        int position = base;
        int lastEnd = -1;
        int count = 0;
        // How many scans in a row found the long-window literal or one-of bytes near their start;
        // see nearRequiredLiteralScansInLoop.
        int nearScans = 0;
        DynamicSliceOutput out = new DynamicSliceOutput(text.length() + rewrite.length());
        int searchEnd = text.length();

        while (position <= end) {
            int start = position - base;
            nearScans = nearRequiredLiteralScansInLoop(text, start, searchEnd, nearScans);
            if (nearScans < 0 || !matchIntoAfterLoopCheck(text, start, searchEnd, groupOffsets)) {
                break;
            }

            int matchStart = base + groupOffsets[0];
            int matchEnd = base + groupOffsets[1];
            if (position < matchStart) {
                appendBytes(out, bytes, position, matchStart - position);
            }

            if (matchStart == lastEnd && matchStart == matchEnd) {
                // Disallow empty match at end of last match: skip ahead by one rune/byte.
                int advance = advanceByRuneIfPossible(bytes, position, end, (flags() & Regexp.LATIN1) == 0, out);
                if (advance == 0) {
                    break;
                }
                position += advance;
                continue;
            }

            rewrite(out, rewrite, text, groupOffsets, captureSlotCount);
            position = matchEnd;
            lastEnd = position;
            count++;
        }

        if (nearScansResult != null) {
            nearScansResult[0] = nearScans;
        }
        if (count == 0) {
            return new ReplaceAllResult(0, text);
        }
        if (position < end) {
            appendBytes(out, bytes, position, end - position);
        }
        return new ReplaceAllResult(count, out.slice());
    }

    /// Expands an RE2 rewrite against the first match, or returns `null` when no match exists.
    ///
    /// @throws RegexpRewriteException if the rewrite is invalid for this pattern
    public Slice extract(Slice text, Slice rewrite)
    {
        requireNonNull(text, "text is null");
        int captureSlotCount = validateRewrite(rewrite);
        int[] groupOffsets = new int[2 * captureSlotCount];
        if (!matchInto(text, Anchor.UNANCHORED, groupOffsets)) {
            return null;
        }

        DynamicSliceOutput out = new DynamicSliceOutput(rewrite.length());
        rewrite(out, rewrite, text, groupOffsets, captureSlotCount);
        return out.slice();
    }

    private int validateRewrite(Slice rewrite)
    {
        requireNonNull(rewrite, "rewrite is null");
        int maximumCaptureReference = 0;
        byte[] bytes = rewrite.byteArray();
        int start = rewrite.byteArrayOffset();
        int end = start + rewrite.length();
        for (int i = start; i < end; i++) {
            int current = bytes[i] & 0xFF;
            if (current != '\\') {
                continue;
            }
            if (++i >= end) {
                throw new RegexpRewriteException("rewrite cannot end with '\\\\'");
            }
            current = bytes[i] & 0xFF;
            if (current == '\\') {
                continue;
            }
            if (current < '0' || current > '9') {
                throw new RegexpRewriteException("'\\\\' in a rewrite must be followed by a digit or '\\\\'");
            }
            int captureReference = current - '0';
            if (maximumCaptureReference < captureReference) {
                maximumCaptureReference = captureReference;
            }
        }

        if (maximumCaptureReference > capturingGroupCount()) {
            throw new RegexpRewriteException("rewrite references capturing group " + maximumCaptureReference +
                    ", but the pattern has only " + capturingGroupCount() + " capturing groups");
        }
        return maximumCaptureReference + 1;
    }

    /// Returns a pattern that matches the supplied bytes literally.
    public static Slice quote(Slice unquoted)
    {
        requireNonNull(unquoted, "unquoted is null");
        byte[] bytes = unquoted.byteArray();
        int start = unquoted.byteArrayOffset();
        int end = start + unquoted.length();

        DynamicSliceOutput out = new DynamicSliceOutput(unquoted.length() * 2);
        for (int i = start; i < end; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) {
                out.writeByte('\\');
                out.writeByte('x');
                out.writeByte('0');
                out.writeByte('0');
                continue;
            }
            if ((b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || b == '_' || (b & 0x80) != 0) {
                out.writeByte(b);
                continue;
            }
            out.writeByte('\\');
            out.writeByte(b);
        }
        return out.slice();
    }

    private static Re2 compile(Slice pattern, int flags, long maxMemory, ByteFrequencies byteFrequencies, boolean longestMatch, ScanPlanMode scanPlanMode)
    {
        requireNonNull(pattern, "pattern is null");
        ParseResult parsed = RegexpParser.parse(pattern, flags);
        return create(build(pattern, parsed, flags, maxMemory, byteFrequencies, longestMatch, Compiler.Dialect.RE2, scanPlanMode, false), new CompileInputs(pattern, flags, (byte) 0, (byte) 0, longestMatch, maxMemory, byteFrequencies, false, scanPlanMode));
    }

    /// The caller passes a private snapshot that it never mutates.
    static Re2 compileParsed(Slice pattern, ParseResult parsed, int flags)
    {
        return compileParsed(pattern, parsed, flags, Options.DEFAULT_MAX_MEMORY);
    }

    /// The caller passes a private snapshot that it never mutates.
    static Re2 compileParsed(Slice pattern, ParseResult parsed, int flags, long maxMemory)
    {
        return compileParsed(pattern, parsed, flags, maxMemory, ByteFrequencies.uniform());
    }

    /// The caller passes a private snapshot that it never mutates.
    static Re2 compileParsed(Slice pattern, ParseResult parsed, int flags, long maxMemory, ByteFrequencies byteFrequencies)
    {
        return create(analyzeParsed(pattern, parsed, flags, maxMemory, byteFrequencies, Compiler.Dialect.RE2, ScanPlanMode.DISABLED, false), new CompileInputs(pattern, flags, (byte) 0, (byte) 0, false, maxMemory, byteFrequencies, false, ScanPlanMode.DISABLED));
    }

    private static boolean rewrite(DynamicSliceOutput out, Slice rewrite, Slice text, int[] groupOffsets, int captureSlotCount)
    {
        byte[] bytes = rewrite.byteArray();
        int start = rewrite.byteArrayOffset();
        int end = start + rewrite.length();
        for (int i = start; i < end; i++) {
            int c = bytes[i] & 0xFF;
            if (c != '\\') {
                out.writeByte(c);
                continue;
            }
            if (++i >= end) {
                return false;
            }
            c = bytes[i] & 0xFF;
            if (c == '\\') {
                out.writeByte('\\');
                continue;
            }
            if (c < '0' || c > '9') {
                return false;
            }
            int n = c - '0';
            if (n >= captureSlotCount) {
                return false;
            }
            int groupStart = groupOffsets[2 * n];
            int groupEnd = groupOffsets[2 * n + 1];
            if (groupStart >= 0 && groupEnd >= groupStart) {
                appendBytes(out, text, groupStart, groupEnd - groupStart);
            }
        }
        return true;
    }

    private static int advanceByRuneIfPossible(byte[] bytes, int position, int end, boolean utf8, DynamicSliceOutput out)
    {
        if (position >= end) {
            return 0;
        }
        int width = utf8 ? globalReplaceRuneWidth(bytes, position, end) : 1;
        appendBytes(out, bytes, position, width);
        return width;
    }

    /// Returns the width of the rune at `position`, which must be before `end`, as upstream
    /// `RE2::GlobalReplace` reads it to step past an empty match at the previous match end. It
    /// steps 1 byte where `fullrune` or `chartorune` from `util/rune.cc` reports a decoding error,
    /// or where its own check finds a value above U+10FFFF. That rejects what [Utf8#decode]
    /// rejects, except that an encoded surrogate is read as one rune.
    private static int globalReplaceRuneWidth(byte[] bytes, int position, int end)
    {
        if (Utf8.isEncodedSurrogate(bytes, position, end)) {
            return 3;
        }
        return Utf8.decodedWidth(Utf8.decode(bytes, position, end));
    }

    private static void appendBytes(DynamicSliceOutput out, Slice slice, int offset, int length)
    {
        if (length <= 0) {
            return;
        }
        out.writeBytes(slice.byteArray(), slice.byteArrayOffset() + offset, length);
    }

    private static void appendBytes(DynamicSliceOutput out, byte[] bytes, int offset, int length)
    {
        if (length <= 0) {
            return;
        }
        out.writeBytes(bytes, offset, length);
    }

    /// A pattern of the [engine shape][Shape#ENGINE] that can match empty, whose options ask
    /// for an empty-match filter: [Options#setUtf8EmptyMatchBoundaries(boolean)] in UTF-8 mode,
    /// or [Options#setEmptyMatchAfterMatch(boolean)] disabled. Every other shape, scan plan, and
    /// generated class refuses a pattern that can match empty, so this class alone carries the
    /// filters, and a pattern that cannot match empty compiles to the class it has without these
    /// options. When UTF-8 boundary filtering is enabled, its one-shot searches and RE2's
    /// replaceAll skip an empty match that splits a character of the whole Slice, or fail it
    /// when anchored. Its matchers filter their finds.
    static final class EmptyMatchFilterRe2
            extends Re2
    {
        // The RegexpMatcher empty-match filter bits that apply in this pattern's encoding.
        private final byte emptyMatchFilter;

        private EmptyMatchFilterRe2(Analysis analysis, CompileInputs compileInputs, byte emptyMatchFilter)
        {
            super(analysis, compileInputs);
            this.emptyMatchFilter = emptyMatchFilter;
        }

        private boolean filtersUtf8Boundaries()
        {
            return (emptyMatchFilter & RegexpMatcher.UTF8_EMPTY_MATCH_BOUNDARIES) != 0;
        }

        @Override
        public boolean find(Slice input)
        {
            if (!filtersUtf8Boundaries()) {
                return super.find(input);
            }
            requireNonNull(input, "input is null");
            return matchInto(input, 0, input.length(), Anchor.UNANCHORED, null);
        }

        @Override
        boolean matchInto(Slice text, int start, int end, Anchor anchor, int[] groups, OnePass.Workspace onePassWorkspace, BitState.Workspace bitStateWorkspace, Nfa.Workspace nfaWorkspace)
        {
            // An anchored search that starts on a character boundary has no empty match to filter.
            if (!filtersUtf8Boundaries() || (anchor != Anchor.UNANCHORED && Utf8.isCharacterBoundary(text, 0, text.length(), start))) {
                return super.matchInto(text, start, end, anchor, groups, onePassWorkspace, bitStateWorkspace, nfaWorkspace);
            }
            int[] span = groups == null ? new int[2] : groups;
            int searchStart = start;
            while (super.matchInto(text, searchStart, end, anchor, span, onePassWorkspace, bitStateWorkspace, nfaWorkspace)) {
                if (span[0] != span[1] || Utf8.isCharacterBoundary(text, 0, text.length(), span[0])) {
                    return true;
                }
                if (anchor != Anchor.UNANCHORED || span[0] == end) {
                    if (groups != null) {
                        Arrays.fill(groups, -1);
                    }
                    return false;
                }
                searchStart = span[0] + 1;
            }
            return false;
        }

        @Override
        boolean matchIntoAfterLoopCheck(Slice text, int start, int end, int[] groups)
        {
            if (!filtersUtf8Boundaries()) {
                return super.matchIntoAfterLoopCheck(text, start, end, groups);
            }
            int searchStart = start;
            while (super.matchIntoAfterLoopCheck(text, searchStart, end, groups)) {
                if (groups[0] != groups[1] || Utf8.isCharacterBoundary(text, 0, text.length(), groups[0])) {
                    return true;
                }
                if (groups[0] == end) {
                    Arrays.fill(groups, -1);
                    return false;
                }
                searchStart = groups[0] + 1;
            }
            return false;
        }

        // Every pattern of this class can match empty, so its count and forEachMatch iterate a
        // matcher from these factories.
        @Override
        public RegexpMatcher matcher(Slice input)
        {
            return super.matcher(input).filterEmptyMatches(emptyMatchFilter);
        }

        @Override
        public RegexpMatcher matcher(Slice input, int retainedCapturingGroupCount)
        {
            return super.matcher(input, retainedCapturingGroupCount).filterEmptyMatches(emptyMatchFilter);
        }

        @Override
        RegexpMatcher matcher(Slice input, SingleByteMatcher singleByteMatcher)
        {
            return super.matcher(input, singleByteMatcher).filterEmptyMatches(emptyMatchFilter);
        }

        @Override
        RegexpMatcher groupZeroMatcher(Slice input, SingleByteMatcher singleByteMatcher)
        {
            return super.groupZeroMatcher(input, singleByteMatcher).filterEmptyMatches(emptyMatchFilter);
        }

        @Override
        RegexpMatcher genericGroupZeroMatcherForDiagnostics(Slice input)
        {
            return super.genericGroupZeroMatcherForDiagnostics(input).filterEmptyMatches(emptyMatchFilter);
        }
    }

    /// A pattern of the [exact-literal shape][Shape#EXACT_LITERAL].
    static final class ExactLiteralRe2
            extends Re2
    {
        private ExactLiteralRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnExactLiteral(input);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnExactLiteral(text);
        }

        @Override
        public boolean matches(Slice input)
        {
            return matchesOnExactLiteral(input);
        }

        @Override
        public boolean lookingAt(Slice input)
        {
            return lookingAtOnExactLiteral(input);
        }

        @Override
        boolean matchInto(Slice text, int start, int end, Anchor anchor, int[] groups)
        {
            // The span search runs here, not in a shared helper; see oneShotExactLiteral.
            if (!oneShotExactLiteral(text, start, end, anchor, groups)) {
                return super.matchInto(text, start, end, anchor, groups);
            }
            return setOneShotSpanGroups(findExactLiteralSpan(text, start, end), groups);
        }
    }

    /// A pattern of the [literal-kernel shape][Shape#LITERAL_KERNEL].
    static final class LiteralKernelRe2
            extends Re2
    {
        private LiteralKernelRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnLiteralKernel(input);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnLiteralKernel(text);
        }

        @Override
        public boolean matches(Slice input)
        {
            return matchesOnLiteralKernel(input);
        }

        @Override
        public boolean lookingAt(Slice input)
        {
            return lookingAtOnLiteralKernel(input);
        }

        @Override
        boolean matchInternal(Prog prog, Slice text, int contextStart, int contextEnd, int start, int end, Anchor anchor, int[] groupOffsets, MatchWorkspaces workspaces)
        {
            return matchInternalOnLiteralKernel(prog, text, contextStart, contextEnd, start, end, anchor, groupOffsets, workspaces);
        }

        @Override
        boolean matchInto(Slice text, int start, int end, Anchor anchor, int[] groups, OnePass.Workspace onePassWorkspace, BitState.Workspace bitStateWorkspace, Nfa.Workspace nfaWorkspace)
        {
            // The span search runs here, not in a shared helper; see oneShotDotStarLiteral.
            DotStarLiteralSpanMatcher dotStarLiteral = oneShotDotStarLiteral(text, start, end, anchor, groups);
            if (dotStarLiteral == null) {
                return super.matchInto(text, start, end, anchor, groups, onePassWorkspace, bitStateWorkspace, nfaWorkspace);
            }
            return setOneShotSpanGroups(dotStarLiteral.findSpan(text, start, end, null), groups);
        }
    }

    /// A pattern of the [literal-alternation shape][Shape#LITERAL_ALTERNATION].
    static final class LiteralAlternationRe2
            extends Re2
    {
        private final boolean literalSetFind;
        private final boolean literalSetCount;

        private LiteralAlternationRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
            this.literalSetFind = analysis.literalSetFind();
            this.literalSetCount = analysis.literalSetCount();
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnLiteralAlternation(input, literalSetFind);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnLiteralAlternation(text, literalSetCount);
        }

        @Override
        boolean countsOnLiteralSetForDiagnostics()
        {
            return literalSetCount;
        }
    }

    /// A pattern of the [literal-alternation shape][Shape#LITERAL_ALTERNATION] whose program did
    /// not fit the budget, so it compiled none: every operation runs the literal set.
    static final class LiteralSetRe2
            extends Re2
    {
        // The literals that a full match reads beside the literal set.
        private final LiteralSetSpanMatcher.ExtendingLiterals extendingLiterals;

        private LiteralSetRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
            this.extendingLiterals = requireNonNull(analysis.literalSetExtendingLiterals(), "literalSetExtendingLiterals is null");
        }

        @Override
        long shapeRetainedSize()
        {
            return extendingLiterals.estimatedRetainedSize();
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnLiteralAlternation(input, true);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnLiteralAlternation(text, true);
        }

        @Override
        boolean countsOnLiteralSetForDiagnostics()
        {
            return true;
        }

        @Override
        boolean matchInternal(Prog prog, Slice text, int contextStart, int contextEnd, int start, int end, Anchor anchor, int[] groupOffsets, MatchWorkspaces workspaces)
        {
            return matchInternalOnLiteralSet(prog, text, contextStart, contextEnd, start, end, anchor, groupOffsets, workspaces, extendingLiterals);
        }
    }

    /// A pattern of the [fixed-width shape][Shape#FIXED_WIDTH].
    static final class FixedWidthRe2
            extends Re2
    {
        private FixedWidthRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnFixedWidth(input);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnFixedWidth(text);
        }

        @Override
        boolean matchInto(Slice text, int start, int end, Anchor anchor, int[] groups)
        {
            // The span search runs here, not in a shared helper; see oneShotFixedWidth.
            FixedWidthByteSpanMatcher fixedWidth = oneShotFixedWidth(text, start, end, anchor, groups);
            if (fixedWidth == null) {
                return super.matchInto(text, start, end, anchor, groups);
            }
            long span = fixedWidth.findSpanOrBail(text, start, end);
            if (span == FixedWidthByteSpanMatcher.BAILED) {
                return super.matchInto(text, start, end, anchor, groups);
            }
            return setOneShotSpanGroups(span, groups);
        }
    }

    /// A pattern of the [class-run shape][Shape#CLASS_RUN].
    static final class ClassRunRe2
            extends Re2
    {
        private ClassRunRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnClassRun(input);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnClassRun(text);
        }

        @Override
        boolean matchInternal(Prog prog, Slice text, int contextStart, int contextEnd, int start, int end, Anchor anchor, int[] groupOffsets, MatchWorkspaces workspaces)
        {
            return matchInternalOnClassRun(prog, text, contextStart, contextEnd, start, end, anchor, groupOffsets, workspaces);
        }

        @Override
        boolean usesCompactBoundedCharacterClassForDiagnostics()
        {
            return true;
        }
    }

    /// A pattern of the [byte-table shape][Shape#BYTE_TABLE].
    static final class ByteTableRe2
            extends Re2
    {
        private ByteTableRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnByteTable(input);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnByteTable(text);
        }
    }

    /// A pattern of the [scan-plan shape][Shape#SCAN_PLAN]. A generated class extends this
    /// through [CompiledScanRe2].
    static sealed class ScanPlanRe2
            extends Re2
            permits CompiledScanRe2
    {
        private final boolean ordinaryShortBooleanMatch;
        private final boolean singleAttemptCount;
        private final boolean literalKernelFind;

        private ScanPlanRe2(Analysis analysis, CompileInputs compileInputs)
        {
            super(analysis, compileInputs);
            this.ordinaryShortBooleanMatch = analysis.ordinaryShortBooleanMatch();
            this.singleAttemptCount = analysis.singleAttemptCount();
            this.literalKernelFind = analysis.literalKernelFind();
        }

        /// Copies `pattern`, which the caller then discards.
        private ScanPlanRe2(ScanPlanRe2 pattern)
        {
            super(pattern);
            this.ordinaryShortBooleanMatch = pattern.ordinaryShortBooleanMatch;
            this.singleAttemptCount = pattern.singleAttemptCount;
            this.literalKernelFind = pattern.literalKernelFind;
        }

        @Override
        public boolean find(Slice input)
        {
            return findOnScanPlan(input, ordinaryShortBooleanMatch, literalKernelFind);
        }

        @Override
        long countMatches(Slice text)
        {
            return countOnScanPlan(text, ordinaryShortBooleanMatch, singleAttemptCount);
        }

        @Override
        public boolean matches(Slice input)
        {
            return matchesOnScanPlan(input);
        }

        @Override
        public boolean lookingAt(Slice input)
        {
            return lookingAtOnScanPlan(input);
        }

        @Override
        boolean matchInternal(Prog prog, Slice text, int contextStart, int contextEnd, int start, int end, Anchor anchor, int[] groupOffsets, MatchWorkspaces workspaces)
        {
            return matchInternalOnScanPlan(prog, text, contextStart, contextEnd, start, end, anchor, groupOffsets, workspaces, ordinaryShortBooleanMatch);
        }

        @Override
        ScanPlanCount scanPlanCount()
        {
            return countRouteOnScanPlan(singleAttemptCount);
        }

        @Override
        boolean usesOrdinaryShortBooleanMatchForDiagnostics()
        {
            return ordinaryShortBooleanMatch;
        }

        @Override
        boolean usesScanPlanForFindForDiagnostics()
        {
            return !literalKernelFind;
        }
    }

    /// An RE2 pattern whose scan plan was compiled to its own hidden class, which extends this
    /// class, so the pattern a caller holds is an instance of that class. The generated class
    /// declares each full-Slice `find`, `count`, `matches`, and `lookingAt` that reaches the plan,
    /// and the engine hooks used by other calls that reach the plan, each with its route fixed when
    /// the pattern compiles; any other call runs the inherited route. Short boolean calls that the
    /// interpreter hands to the ordinary engine to avoid its operation dispatch stay on the
    /// generated class. For boolean calls of an unanchored plan with capture saves or a
    /// start-anchored plan with a fork, the generated class runs the full plan rather than the
    /// save-free boolean plan, since it guards each save with one branch on whether the caller
    /// asked for that group. The generated class adds no state. Callers that never request
    /// generated bytecode never load this class.
    abstract static non-sealed class CompiledScanRe2
            extends ScanPlanRe2
    {
        /// Copies `pattern`, which the caller then discards. Only the generated subclass calls
        /// this.
        CompiledScanRe2(ScanPlanRe2 pattern)
        {
            super(pattern);
        }

        /// Returns a copy of `pattern` with a generated class, or `null` when the
        /// pattern is not eligible or the class cannot be generated. The declared type keeps
        /// verification of the base class from loading this class.
        static Re2 create(Re2 pattern)
        {
            if (!(pattern instanceof ScanPlanRe2 scanPlanPattern)) {
                return null;
            }
            return scanPlanPattern.generateScanPattern(CompiledScanRe2.class);
        }

        @Override
        public boolean usesGeneratedBytecode()
        {
            return true;
        }

        // Short boolean calls run the generated class rather than the ordinary engine.
        @Override
        boolean usesOrdinaryShortBooleanMatchForDiagnostics()
        {
            return false;
        }
    }

    // Loaded only when a size is estimated: parsing loads this class and never sizes objects, and
    // TeaVM cannot.
    private static final class RetainedSizes
    {
        private static final int COMPILE_INPUTS_INSTANCE_SIZE = SizeOf.instanceSize(CompileInputs.class);

        private RetainedSizes() {}
    }
}
