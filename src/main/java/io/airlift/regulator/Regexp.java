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

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;

import static java.util.Objects.requireNonNull;

final class Regexp
{
    // Parse flags (re2/regexp.h). Keep bit values in sync with pinned upstream.
    // Single-bit flags.
    static final long FOLD_CASE = 1L << 0;
    static final long LITERAL = 1L << 1;
    static final long CLASS_NEWLINE = 1L << 2;
    static final long DOT_MATCHES_NEWLINE = 1L << 3;
    static final long ONE_LINE = 1L << 4;
    static final long LATIN1 = 1L << 5;
    static final long NON_GREEDY = 1L << 6;
    static final long PERL_CLASSES = 1L << 7;
    static final long PERL_WORD_BOUNDARY = 1L << 8;
    static final long PERL_EXTENSIONS = 1L << 9;
    static final long UNICODE_GROUPS = 1L << 10;
    static final long NEVER_NEWLINE = 1L << 11;
    static final long NEVER_CAPTURE = 1L << 12;

    // ASCII-only case folding, used by the Java parser and by alternation merging. This is not an
    // upstream RE2 flag.
    static final long ASCII_FOLD_CASE = 1L << 14;
    static final long WAS_DOLLAR = 1L << 15;
    static final long FINAL_LINE_END = 1L << 16;
    static final long UNICODE_WORD_BOUNDARY = 1L << 17;
    static final long FULL_CASE_FOLD = 1L << 18;
    static final long JAVA_UNIX_LINES = 1L << 19;
    static final long JAVA_UNICODE_CASE = 1L << 20;
    static final long JAVA_UNICODE_CHARACTER_CLASS = 1L << 21;
    static final long JAVA_COMMENTS = 1L << 22;
    static final long JAVA_FINAL_END = 1L << 23;
    static final long JAVA_LINE = 1L << 24;
    static final long JAVA_WORD_BOUNDARY = 1L << 25;
    static final long TRINO_LINE = 1L << 26;
    // Pattern-level Rust crate search semantics: a matcher region keeps the whole input as
    // assertion context, an empty match that splits a UTF-8 character is skipped, and iteration
    // skips an empty match ending where the previous match ended. With LATIN1, which is the
    // crate's bytes API, an empty match may split a character.
    static final long RUST_SEARCH = 1L << 27;
    // Rust crate assertions. On BEGIN_LINE and END_LINE, RUST_ASSERTION selects the crate's
    // CRLF multi-line anchors. On WORD_BOUNDARY it selects the crate's start boundary, or with
    // RUST_WORD_END its end boundary; RUST_WORD_HALF checks only that boundary's non-word side.
    // JAVA_UNICODE_CHARACTER_CLASS selects Unicode word characters. With JAVA_WORD_BOUNDARY,
    // RUST_ASSERTION selects the crate's Unicode \b and \B instead. CompiledPattern reserves bit
    // 63 for the compiler dialect.
    static final long RUST_ASSERTION = 1L << 28;
    static final long RUST_WORD_END = 1L << 29;
    static final long RUST_WORD_HALF = 1L << 30;
    static final long EXTENDED_UNICODE_PROPERTIES = 1L << 31;
    static final long NO_ANY_BYTE = 1L << 32;
    // RE2 search-behavior flags (applied at compile time, not passed to RegexpParser).
    static final long UTF8_EMPTY_MATCH_BOUNDARIES = 1L << 33;
    static final long NO_EMPTY_AFTER_MATCH = 1L << 34;

    // Composite flag groups and masks.
    static final long MATCH_NEWLINE = CLASS_NEWLINE | DOT_MATCHES_NEWLINE;
    static final long LIKE_PERL = CLASS_NEWLINE | ONE_LINE | PERL_CLASSES | PERL_WORD_BOUNDARY | PERL_EXTENSIONS | UNICODE_GROUPS;
    static final long ALL_PARSE_FLAGS = (1L << 33) - 1;

    // util/utf.h Runemax
    static final int RUNEMAX = 0x10FFFF;

    private static final Regexp[] NO_CHILDREN = new Regexp[0];

    private final RegexpOp op;
    private final long parseFlags;
    // Never mutated, and shared with the nodes built from this node's children() view.
    private final Regexp[] children;

    // Op-specific payload
    private final int rune;              // LITERAL
    private final int[] runes;           // LITERAL_STRING
    private final CharClass charClass;   // CHAR_CLASS
    private final int captureIndex;               // CAPTURE
    private final Slice name;        // CAPTURE (optional)
    private final int min;               // REPEAT
    private final int max;               // REPEAT (-1 = unbounded)
    private final int matchId;           // HAVE_MATCH

    record RequiredPrefixResult(Slice prefix, boolean foldCase, Regexp suffix) {}

    record RequiredPrefixForAccelResult(Slice prefix, boolean foldCase) {}

    /// Bytes that every match holds, compared under ASCII case folding, after leading elements
    /// that take from `minimumLead` through `maximumLead` bytes; see [#foldedRunsForAccel].
    record FoldedRun(byte[] bytes, int minimumLead, int maximumLead) {}

    // A folded run normally needs four bytes; a three-byte run qualifies only when a rare ASCII
    // letter leads it. Shorter runs, such as the le after the fi of Trino's (?i)file, are common
    // enough in text that their scan stops far more often than the DFA's start bytes would. A
    // three-byte run is led by a rare letter when its first byte is an ASCII letter rated, both
    // cases together, under 1.5%: in English b, w, y and every rarer letter pass; f, g, p and every
    // more common letter do not, so the thi, elf, cla, and pon of Trino's (?i)this, (?i)self,
    // (?i)class, and (?i)response get no run. The first byte must be a letter because English rates
    // code punctuation and digits rare, so the _id of (?i)task_id gets no run. On r9g, the runs
    // wat, wor, bac, and yor took Trino's counts of (?i)watson, (?i)works, (?i)back, and (?i)york
    // over English to 0.163x, 0.158x, 0.263x, and 0.125x main's time. A run holds at most the nine
    // bytes of a folded prefix. Its lead may vary by at most eight bytes, which bounds how often a
    // search finds the same run again while the engine steps through the lead. "Folded Prefix
    // Candidate Scan" in REGULATOR_DECISIONS.md records the measurements.
    private static final int MIN_FOLDED_RUN_BYTES = 4;
    private static final int RARE_LETTER_FOLDED_RUN_BYTES = 3;
    private static final double MAX_THREE_BYTE_RUN_FIRST_BYTE_PROBABILITY = 0.015;
    private static final int MAX_FOLDED_RUN_BYTES = Prog.MAX_FOLD_CASE_PREFIX_BYTES;
    private static final int MAX_FOLDED_RUN_LEAD_SLACK = 8;

    private Regexp(
            RegexpOp op,
            long parseFlags,
            List<Regexp> children,
            int rune,
            int[] runes,
            CharClass charClass,
            int captureIndex,
            Slice name,
            int min,
            int max,
            int matchId)
    {
        this.op = requireNonNull(op, "op is null");
        this.parseFlags = parseFlags;
        this.children = childArray(requireNonNull(children, "children is null"));
        this.rune = rune;
        this.runes = runes;
        this.charClass = charClass;
        this.captureIndex = captureIndex;
        this.name = name;
        this.min = min;
        this.max = max;
        this.matchId = matchId;
    }

    RegexpOp op()
    {
        return op;
    }

    long parseFlags()
    {
        return parseFlags;
    }

    /// Determines whether matches must be anchored with a fixed string prefix
    /// (i.e., the regexp is of the form `^literal...` in one-line mode).
    /// If so, returns the prefix (as bytes), whether it is ASCII-case-folded,
    /// and the remaining regexp suffix. A fully case-folded literal is a prefix only when
    /// `caseFolding` keeps its folds within ASCII.
    RequiredPrefixResult requiredPrefix(CaseFolding caseFolding)
    {
        // The regexp must be of the form:
        // 1. some number of BEGIN_TEXT anchors
        // 2. a literal char or string
        // 3. the rest
        if (op != RegexpOp.CONCAT) {
            return null;
        }

        int childIndex = 0;
        while (childIndex < children.length && children[childIndex].op == RegexpOp.BEGIN_TEXT) {
            childIndex++;
        }
        if (childIndex == 0 || childIndex >= children.length) {
            return null;
        }

        Regexp regexp = children[childIndex];
        if (regexp.op != RegexpOp.LITERAL && regexp.op != RegexpOp.LITERAL_STRING) {
            return null;
        }
        if ((regexp.parseFlags & FULL_CASE_FOLD) != 0 && !supportsAsciiFoldPrefix(regexp, caseFolding)) {
            return null;
        }
        childIndex++;

        Regexp suffix;
        if (childIndex < children.length) {
            if (childIndex == children.length - 1) {
                suffix = children[childIndex];
            }
            else {
                suffix = Regexp.concat(parseFlags, children().subList(childIndex, children.length));
            }
        }
        else {
            suffix = Regexp.emptyMatch(parseFlags);
        }

        boolean latin1 = (regexp.parseFlags & LATIN1) != 0;
        byte[] prefixBytes = convertRunesToBytes(latin1, regexp.op == RegexpOp.LITERAL ? new int[] {regexp.rune} : regexp.runes);
        boolean foldCase = (regexp.parseFlags & FOLD_CASE) != 0;
        return new RequiredPrefixResult(Slices.wrappedBuffer(prefixBytes), foldCase, suffix);
    }

    /// Determines whether matches must be unanchored with a fixed string prefix.
    /// This "sees through" capturing groups but does not try to glue multiple
    /// prefix fragments together. A fully case-folded literal is a prefix only when
    /// `caseFolding` keeps its folds within ASCII.
    RequiredPrefixForAccelResult requiredPrefixForAccel(CaseFolding caseFolding)
    {
        // The regexp must either begin with or be a literal char or string.
        Regexp regexp = (op == RegexpOp.CONCAT && children.length != 0) ? children[0] : this;
        while (regexp.op == RegexpOp.CAPTURE) {
            regexp = regexp.children[0];
            if (regexp.op == RegexpOp.CONCAT && regexp.children.length != 0) {
                regexp = regexp.children[0];
            }
        }
        if (regexp.op != RegexpOp.LITERAL && regexp.op != RegexpOp.LITERAL_STRING) {
            return null;
        }
        if ((regexp.parseFlags & FULL_CASE_FOLD) != 0 && !supportsAsciiFoldPrefix(regexp, caseFolding)) {
            return null;
        }

        boolean latin1 = (regexp.parseFlags & LATIN1) != 0;
        byte[] prefixBytes = convertRunesToBytes(latin1, regexp.op == RegexpOp.LITERAL ? new int[] {regexp.rune} : regexp.runes);
        boolean foldCase = (regexp.parseFlags & FOLD_CASE) != 0;
        return new RequiredPrefixForAccelResult(Slices.wrappedBuffer(prefixBytes), foldCase);
    }

    /// Returns the folded runs in the leading elements of every match, in order, each with the
    /// range of bytes its lead can take. Runs of four or more bytes qualify; a three-byte run
    /// qualifies only when its first byte is an ASCII letter that
    /// `byteFrequencies.forFoldedPairs()` rates, both cases together, under 1.5%. Under Unicode
    /// folding, `k` and `s` also match the Kelvin sign and the long s, which are wider in UTF-8, so
    /// no folded prefix reaches past them, but the ASCII letters between them still form runs at a
    /// known range of distances from the match start.
    ///
    /// The walk sees through captures and concatenations. A run byte is an ASCII byte of a
    /// literal that is a case-folded ASCII letter, which matches its two cases, or a non-letter,
    /// which matches only itself, and a run holds at least one folded ASCII letter: a run of
    /// exact bytes, like a case-sensitive ASCII letter, is what the case-sensitive scans and inner
    /// literal search serve, so the walk stops at a case-sensitive ASCII letter. A run's lead is
    /// every byte before it, earlier runs included. Besides run bytes, a lead holds literal
    /// characters outside ASCII, which take the one byte sequence they match, classes that hold
    /// exactly one fold orbit, which take their members' widths in the program's encoding, and, in
    /// a fully case-folded literal, stretches of characters whose orbits leave ASCII or that a
    /// multi-character fold such as `ss` for `ß` covers, which take the widths their folds take.
    /// The walk stops at any other element and once the leads may differ by more than eight bytes.
    /// In a fully case-folded literal it also stops at the first character outside ASCII, read in
    /// the folded literal, where `ß` continues as `ss` and the Kelvin sign and the long s are `k`
    /// and `s`. Runs longer than nine bytes are split.
    List<FoldedRun> foldedRunsForAccel(CaseFolding caseFolding, ByteFrequencies byteFrequencies)
    {
        return foldedRuns(caseFolding, byteFrequencies, false);
    }

    /// Returns the folded runs [#foldedRunsForAccel] returns, with the walk continuing past two
    /// elements that stop it there and that a transparent start literal (see
    /// [Prog#buildTransparentStartLiteral]) holds: zero-width assertions, which take no bytes, and
    /// case-sensitive ASCII letters, each a lead of one byte. Either closes the current run, so no
    /// run joins bytes across one, while the walk continues past it. In
    /// `\bthe (?i)Sherlock Holmes`, the runs `herloc` and ` holme` follow the literal `the `,
    /// behind the leads `s` and `k` that may be the long s and the Kelvin sign. A run found this
    /// way feeds only a search that verifies every possible start that holds the literal with the
    /// program, which judges each assertion where it applies.
    List<FoldedRun> foldedRunsBehindStartLiteral(CaseFolding caseFolding, ByteFrequencies byteFrequencies)
    {
        return foldedRuns(caseFolding, byteFrequencies, true);
    }

    private List<FoldedRun> foldedRuns(CaseFolding caseFolding, ByteFrequencies byteFrequencies, boolean behindStartLiteral)
    {
        FoldedRunBuilder builder = new FoldedRunBuilder(byteFrequencies.forFoldedPairs());
        boolean latin1Program = (parseFlags & LATIN1) != 0;
        Deque<Regexp> stack = new ArrayDeque<>();
        stack.addLast(this);
        while (!stack.isEmpty() && !builder.stopped()) {
            Regexp regexp = stack.removeLast();
            switch (regexp.op) {
                case CAPTURE -> stack.addLast(regexp.children[0]);
                case CONCAT -> pushChildrenReversed(stack, regexp);
                case LITERAL, LITERAL_STRING -> {
                    int[] literalRunes = regexp.op == RegexpOp.LITERAL ? new int[] {regexp.rune} : regexp.runes;
                    if ((regexp.parseFlags & FULL_CASE_FOLD) != 0) {
                        addFullCaseFoldRuns(builder, literalRunes, caseFolding);
                    }
                    else {
                        addLiteralRuns(builder, literalRunes, (regexp.parseFlags & FOLD_CASE) != 0, (regexp.parseFlags & LATIN1) != 0, behindStartLiteral);
                    }
                }
                case CHAR_CLASS -> addFoldOrbitLead(builder, regexp.charClass, caseFolding, latin1Program || (regexp.parseFlags & LATIN1) != 0);
                case BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_TEXT, END_TEXT -> {
                    if (behindStartLiteral) {
                        builder.lead(0, 0);
                    }
                    else {
                        builder.stop();
                    }
                }
                default -> builder.stop();
            }
        }
        return builder.finish();
    }

    // As the compiler matches a literal without full case folding: an ASCII letter in both cases
    // when the literal folds case, any other ASCII byte as itself, and any other character as its
    // one byte in Latin-1 or its UTF-8 sequence. Folded ASCII letters and ASCII non-letters are
    // run bytes, a case-sensitive ASCII letter stops the walk, or behind a start literal is a
    // lead of one byte, and any other character is a lead of its width.
    private static void addLiteralRuns(FoldedRunBuilder builder, int[] literalRunes, boolean foldCase, boolean latin1, boolean behindStartLiteral)
    {
        for (int literalRune : literalRunes) {
            if (literalRune >= 0x80) {
                int width = latin1 ? 1 : Utf8.encodedLength(literalRune);
                builder.lead(width, width);
            }
            else if (!foldCase && isAsciiLetter(literalRune)) {
                if (!behindStartLiteral) {
                    builder.stop();
                    return;
                }
                builder.lead(1, 1);
            }
            else {
                builder.runByte(literalRune);
            }
        }
    }

    // As the compiler matches a fully case-folded literal: each folded character matches its
    // simple fold orbit, and each multi-character fold whose folded characters the literal holds
    // also matches its sources in their place. A character whose orbit stays in ASCII and that no
    // such fold covers matches its ASCII cases at its own place, so it is a run byte; every path
    // passes it, since no fold spans it. The walk reads the folded literal, in which the Kelvin
    // sign is k and the long s is s, so they take the lead their orbits take, as k and s do.
    private static void addFullCaseFoldRuns(FoldedRunBuilder builder, int[] literalRunes, CaseFolding caseFolding)
    {
        boolean multiCharacter = caseFolding.requiresFullCaseFold(literalRunes);
        int[] folded = caseFolding.fold(literalRunes);
        boolean[] variable = new boolean[folded.length];
        for (int index = 0; index < folded.length; index++) {
            if (multiCharacter) {
                for (UnicodeFullCaseFold.FoldToken token : caseFolding.multiCharacterTokensStartingWith(folded[index])) {
                    if (token.matches(folded, index)) {
                        Arrays.fill(variable, index, index + token.foldedRunes().length, true);
                    }
                }
            }
            if (!foldsWithinAscii(folded[index], caseFolding)) {
                variable[index] = true;
            }
        }

        int index = 0;
        while (index < folded.length) {
            if (!variable[index]) {
                builder.runByte(isAsciiLetter(folded[index]) ? folded[index] | 0x20 : folded[index]);
                index++;
                continue;
            }
            int end = index + 1;
            while (end < folded.length && variable[end]) {
                end++;
            }
            int[] stretch = Arrays.copyOfRange(folded, index, end);
            for (int rune : stretch) {
                if (rune >= 0x80) {
                    builder.stop();
                    return;
                }
            }
            UnicodeFullCaseFold.ByteLength width = caseFolding.byteLength(stretch);
            builder.lead(width.minimum(), width.maximum());
            if (builder.stopped()) {
                return;
            }
            index = end;
        }
    }

    private static boolean foldsWithinAscii(int rune, CaseFolding caseFolding)
    {
        int member = rune;
        do {
            if (member >= 0x80) {
                return false;
            }
            member = caseFolding.cycleFoldRune(member);
        }
        while (member != rune);
        return true;
    }

    // A class that holds exactly the fold orbit of two or more characters, as a case-folded
    // character compiles under Unicode folding, takes the widths of its members.
    private static void addFoldOrbitLead(FoldedRunBuilder builder, CharClass charClass, CaseFolding caseFolding, boolean latin1)
    {
        if (charClass.runeCount() < 2) {
            builder.stop();
            return;
        }
        int first = charClass.range(0).low();
        int member = first;
        int memberCount = 0;
        int minimumWidth = Integer.MAX_VALUE;
        int maximumWidth = 0;
        do {
            if (!charClass.contains(member) || memberCount == charClass.runeCount()) {
                builder.stop();
                return;
            }
            memberCount++;
            int width = latin1 ? 1 : Utf8.encodedLength(member);
            minimumWidth = Math.min(minimumWidth, width);
            maximumWidth = Math.max(maximumWidth, width);
            member = caseFolding.cycleFoldRune(member);
        }
        while (member != first);
        if (memberCount != charClass.runeCount()) {
            builder.stop();
            return;
        }
        builder.lead(minimumWidth, maximumWidth);
    }

    private static boolean isAsciiLetter(int rune)
    {
        int lowerCase = rune | 0x20;
        return lowerCase >= 'a' && lowerCase <= 'z';
    }

    private static final class FoldedRunBuilder
    {
        private final ByteFrequencies pairFrequencies;
        private final List<FoldedRun> runs = new ArrayList<>();
        private final byte[] run = new byte[MAX_FOLDED_RUN_BYTES];
        private int runLength;
        private boolean runHoldsLetter;
        // The range of bytes before the current run.
        private int minimumLead;
        private int maximumLead;
        private boolean stopped;

        FoldedRunBuilder(ByteFrequencies pairFrequencies)
        {
            this.pairFrequencies = requireNonNull(pairFrequencies, "pairFrequencies is null");
        }

        boolean stopped()
        {
            return stopped;
        }

        void runByte(int value)
        {
            if (runLength == MAX_FOLDED_RUN_BYTES) {
                closeRun();
            }
            run[runLength++] = (byte) value;
            runHoldsLetter |= isAsciiLetter(value);
        }

        // Stops the walk once the leads of later runs would differ by more than the limit.
        void lead(int minimum, int maximum)
        {
            closeRun();
            minimumLead += minimum;
            maximumLead += maximum;
            if (maximumLead - minimumLead > MAX_FOLDED_RUN_LEAD_SLACK) {
                stopped = true;
            }
        }

        void stop()
        {
            closeRun();
            stopped = true;
        }

        List<FoldedRun> finish()
        {
            closeRun();
            return List.copyOf(runs);
        }

        private void closeRun()
        {
            boolean keepsRun = runLength >= MIN_FOLDED_RUN_BYTES ||
                    (runLength == RARE_LETTER_FOLDED_RUN_BYTES && isAsciiLetter(run[0]) && pairFrequencies.foldedProbability(run[0]) < MAX_THREE_BYTE_RUN_FIRST_BYTE_PROBABILITY);
            if (keepsRun && runHoldsLetter) {
                runs.add(new FoldedRun(Arrays.copyOf(run, runLength), minimumLead, maximumLead));
            }
            minimumLead += runLength;
            maximumLead += runLength;
            runLength = 0;
            runHoldsLetter = false;
        }
    }

    private static boolean supportsAsciiFoldPrefix(Regexp regexp, CaseFolding caseFolding)
    {
        return supportsAsciiFold(regexp.op == RegexpOp.LITERAL ? new int[] {regexp.rune} : regexp.runes, caseFolding);
    }

    /// Returns whether ASCII case-insensitive comparison matches exactly the text that
    /// `caseFolding` matches for these literal runes. Call it only behind the literal's
    /// case-fold flag, so the full-fold table is built only for patterns that fold case.
    static boolean supportsAsciiFold(int[] literalRunes, CaseFolding caseFolding)
    {
        for (int literalRune : literalRunes) {
            if (!foldsWithinAscii(literalRune, caseFolding)) {
                return false;
            }
        }
        return !caseFolding.requiresFullCaseFold(literalRunes);
    }

    /// Returns whether ASCII case-insensitive comparison matches exactly the text that the compiler
    /// matches for a case-folded literal with `parseFlags` and these runes. Without full case
    /// folding, the compiler matches each ASCII letter's pair only, even for `k` and
    /// `s`, whose fold orbits leave ASCII, so every ASCII literal qualifies. An ASCII letter
    /// pair such as `[Kk]` simplifies to that form. With full case folding the compiler
    /// matches the whole orbit, which [#supportsAsciiFold] checks.
    static boolean foldsAsAsciiPairs(long parseFlags, int[] literalRunes, CaseFolding caseFolding)
    {
        if ((parseFlags & FULL_CASE_FOLD) != 0) {
            return supportsAsciiFold(literalRunes, caseFolding);
        }
        for (int literalRune : literalRunes) {
            if (literalRune > 0x7F) {
                return false;
            }
        }
        return true;
    }

    /// Returns the complete encoded literal matched by this expression, or `null` when the
    /// expression contains non-literal behavior or case folding. Captures are transparent because
    /// callers use this only when capture offsets are not requested.
    Slice exactLiteral()
    {
        DynamicSliceOutput literal = new DynamicSliceOutput(16);
        Deque<Regexp> stack = new ArrayDeque<>();
        stack.addLast(this);

        while (!stack.isEmpty()) {
            Regexp regexp = stack.removeLast();
            switch (regexp.op) {
                case EMPTY_MATCH -> {}
                case CAPTURE -> stack.addLast(regexp.children[0]);
                case CONCAT -> pushChildrenReversed(stack, regexp);
                case LITERAL -> {
                    if ((regexp.parseFlags & FOLD_CASE) != 0) {
                        return null;
                    }
                    literal.writeBytes(convertRunesToBytes(
                            (regexp.parseFlags & LATIN1) != 0,
                            new int[] {regexp.rune}));
                }
                case LITERAL_STRING -> {
                    if ((regexp.parseFlags & FOLD_CASE) != 0) {
                        return null;
                    }
                    literal.writeBytes(convertRunesToBytes(
                            (regexp.parseFlags & LATIN1) != 0,
                            regexp.runes));
                }
                default -> {
                    return null;
                }
            }
        }
        return literal.slice();
    }

    /// Returns capturing group names keyed by capture number.
    Map<Integer, String> captureNames()
    {
        HashMap<Integer, String> captureNames = null;
        ArrayDeque<Regexp> stack = new ArrayDeque<>();
        stack.addLast(this);

        while (!stack.isEmpty()) {
            Regexp regexp = stack.removeLast();
            if (regexp.op == RegexpOp.CAPTURE && regexp.name != null) {
                if (captureNames == null) {
                    captureNames = new HashMap<>();
                }
                captureNames.put(regexp.captureIndex, regexp.name.toStringUtf8());
            }

            pushChildrenReversed(stack, regexp);
        }

        return (captureNames == null) ? Map.of() : Map.copyOf(captureNames);
    }

    static byte[] convertRunesToBytes(boolean latin1, int[] runes)
    {
        if (latin1) {
            byte[] bytes = new byte[runes.length];
            for (int runeIndex = 0; runeIndex < runes.length; runeIndex++) {
                bytes[runeIndex] = (byte) runes[runeIndex];
            }
            return bytes;
        }

        // UTF-8: allocate worst-case and then shrink.
        byte[] encodedBytes = new byte[runes.length * 4];
        int end = 0;
        for (int rune : runes) {
            end = Utf8.encode(encodedBytes, end, rune);
        }
        if (end == encodedBytes.length) {
            return encodedBytes;
        }
        byte[] bytes = new byte[end];
        System.arraycopy(encodedBytes, 0, bytes, 0, end);
        return bytes;
    }

    int childCount()
    {
        return children.length;
    }

    Regexp child(int childIndex)
    {
        return children[childIndex];
    }

    /// Returns the bytes this expression retains, counting each node, child array, rune array, and
    /// class once however many nodes share it, or a value above `limit` once the count passes it,
    /// so a large expression costs about `limit` bytes of counting. A class counts each of its
    /// ranges, though ranges can be shared with the Unicode tables. A capture name counts its
    /// slice but not the pattern bytes it views.
    long estimatedRetainedSize(long limit)
    {
        return estimatedRetainedSize(limit, null);
    }

    /// Returns the bytes this expression retains beyond what it shares, counting each object once
    /// as [#estimatedRetainedSize(long)] does. A class counts its own array and each range not
    /// held by a cached Unicode class, which every pattern shares; a capture name counts the
    /// bytes it holds unless it views `pattern`'s.
    long retainedSize(Slice pattern)
    {
        return estimatedRetainedSize(Long.MAX_VALUE, requireNonNull(pattern, "pattern is null"));
    }

    // Counts what a compile charges when `pattern` is null, and what the expression retains
    // beyond what it shares otherwise.
    private long estimatedRetainedSize(long limit, Slice pattern)
    {
        Set<Object> counted = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Regexp> pending = new ArrayDeque<>();
        counted.add(this);
        pending.add(this);
        // A node is counted when it is queued, so the queue holds no more nodes than the limit
        // pays for, however many children one node has.
        long size = RetainedSizes.INSTANCE_SIZE;
        // The ranges of the classes met, each once, of which those the Unicode cache also holds
        // are dropped at the end.
        Set<RuneRange> ranges = null;
        while (!pending.isEmpty() && size <= limit) {
            Regexp regexp = pending.removeLast();
            if (regexp.children.length != 0 && counted.add(regexp.children)) {
                size += SizeOf.sizeOf(regexp.children);
            }
            if (regexp.runes != null && counted.add(regexp.runes)) {
                size += SizeOf.sizeOf(regexp.runes);
            }
            if (regexp.charClass != null && counted.add(regexp.charClass)) {
                int rangeCount = regexp.charClass.rangeCount();
                size += RetainedSizes.CHAR_CLASS_INSTANCE_SIZE + SizeOf.sizeOfObjectArray(rangeCount);
                if (pattern == null) {
                    size += (long) rangeCount * RetainedSizes.RUNE_RANGE_INSTANCE_SIZE;
                }
                else {
                    if (ranges == null) {
                        ranges = Collections.newSetFromMap(new IdentityHashMap<>(rangeCount));
                    }
                    for (int index = 0; index < rangeCount; index++) {
                        ranges.add(regexp.charClass.range(index));
                    }
                }
            }
            if (regexp.name != null) {
                size += RetainedSizes.SLICE_INSTANCE_SIZE;
                byte[] nameBytes = regexp.name.byteArray();
                if (pattern != null && nameBytes != pattern.byteArray() && counted.add(nameBytes)) {
                    size += SizeOf.sizeOf(nameBytes);
                }
            }
            for (int index = 0; index < regexp.children.length && size <= limit; index++) {
                Regexp child = regexp.children[index];
                if (counted.add(child)) {
                    size += RetainedSizes.INSTANCE_SIZE;
                    pending.add(child);
                }
            }
        }
        if (ranges != null) {
            UnicodeGroups.removeCachedRanges(ranges);
            size += (long) ranges.size() * RetainedSizes.RUNE_RANGE_INSTANCE_SIZE;
        }
        return size;
    }

    // Loaded only when a size is estimated: parsing never sizes objects, and TeaVM cannot.
    private static final class RetainedSizes
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(Regexp.class);
        private static final int CHAR_CLASS_INSTANCE_SIZE = SizeOf.instanceSize(CharClass.class);
        private static final int RUNE_RANGE_INSTANCE_SIZE = SizeOf.instanceSize(RuneRange.class);
        private static final int SLICE_INSTANCE_SIZE = SizeOf.instanceSize(Slice.class);

        private RetainedSizes() {}
    }

    // Allocates a view per call; the array is never mutated, so the view is always current.
    List<Regexp> children()
    {
        return new ChildList(children);
    }

    // Pushes the children in reverse so stack pop order visits them left to right.
    private static void pushChildrenReversed(Deque<Regexp> stack, Regexp regexp)
    {
        Regexp[] children = regexp.children;
        for (int childIndex = children.length - 1; childIndex >= 0; childIndex--) {
            stack.addLast(children[childIndex]);
        }
    }

    int rune()
    {
        if (op != RegexpOp.LITERAL) {
            throw new IllegalStateException("not a literal");
        }
        return rune;
    }

    int[] runes()
    {
        if (op != RegexpOp.LITERAL_STRING) {
            throw new IllegalStateException("not a literal string");
        }
        return runes;
    }

    CharClass charClass()
    {
        if (op != RegexpOp.CHAR_CLASS) {
            throw new IllegalStateException("not a char class");
        }
        return charClass;
    }

    int captureIndex()
    {
        if (op != RegexpOp.CAPTURE) {
            throw new IllegalStateException("not a capture");
        }
        return captureIndex;
    }

    Slice name()
    {
        if (op != RegexpOp.CAPTURE) {
            throw new IllegalStateException("not a capture");
        }
        return name;
    }

    int min()
    {
        if (op != RegexpOp.REPEAT) {
            throw new IllegalStateException("not a repeat");
        }
        return min;
    }

    int max()
    {
        if (op != RegexpOp.REPEAT) {
            throw new IllegalStateException("not a repeat");
        }
        return max;
    }

    int matchId()
    {
        if (op != RegexpOp.HAVE_MATCH) {
            throw new IllegalStateException("not have-match");
        }
        return matchId;
    }

    static Regexp noMatch(long parseFlags)
    {
        return new Regexp(RegexpOp.NO_MATCH, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp emptyMatch(long parseFlags)
    {
        return new Regexp(RegexpOp.EMPTY_MATCH, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp anyChar(long parseFlags)
    {
        return new Regexp(RegexpOp.ANY_CHAR, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp anyByte(long parseFlags)
    {
        return new Regexp(RegexpOp.ANY_BYTE, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp beginLine(long parseFlags)
    {
        return new Regexp(RegexpOp.BEGIN_LINE, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp endLine(long parseFlags)
    {
        return new Regexp(RegexpOp.END_LINE, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp wordBoundary(long parseFlags)
    {
        return new Regexp(RegexpOp.WORD_BOUNDARY, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp noWordBoundary(long parseFlags)
    {
        return new Regexp(RegexpOp.NO_WORD_BOUNDARY, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp beginText(long parseFlags)
    {
        return new Regexp(RegexpOp.BEGIN_TEXT, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp endText(long parseFlags)
    {
        return new Regexp(RegexpOp.END_TEXT, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp literal(long parseFlags, int rune)
    {
        return new Regexp(RegexpOp.LITERAL, parseFlags, List.of(), rune, null, null, 0, null, 0, 0, 0);
    }

    static Regexp literalString(long parseFlags, int[] runes)
    {
        requireNonNull(runes, "runes is null");
        return new Regexp(RegexpOp.LITERAL_STRING, parseFlags, List.of(), 0, runes.clone(), null, 0, null, 0, 0, 0);
    }

    static Regexp charClass(long parseFlags, CharClass charClass)
    {
        return new Regexp(RegexpOp.CHAR_CLASS, parseFlags, List.of(), 0, null, requireNonNull(charClass, "charClass is null"), 0, null, 0, 0, 0);
    }

    static Regexp capture(long parseFlags, Regexp child, int captureIndex, Slice name)
    {
        requireNonNull(child, "child is null");
        if (captureIndex <= 0) {
            throw new IllegalArgumentException("captureIndex must be > 0");
        }
        return new Regexp(RegexpOp.CAPTURE, parseFlags, List.of(child), 0, null, null, captureIndex, name, 0, 0, 0);
    }

    static Regexp star(long parseFlags, Regexp child)
    {
        requireNonNull(child, "child is null");
        return starPlusOrQuest(RegexpOp.STAR, parseFlags, child);
    }

    static Regexp plus(long parseFlags, Regexp child)
    {
        requireNonNull(child, "child is null");
        return starPlusOrQuest(RegexpOp.PLUS, parseFlags, child);
    }

    static Regexp quest(long parseFlags, Regexp child)
    {
        requireNonNull(child, "child is null");
        return starPlusOrQuest(RegexpOp.QUEST, parseFlags, child);
    }

    /// Constructs a unary node without applying [#starPlusOrQuest] squashing rules.
    ///
    /// This is needed for fidelity with upstream `simplify.cc`, which builds unary
    /// regexps directly (instead of calling `Regexp::Star/Plus/Quest`) so that
    /// simplification preserves forms like `(?:a+)*` rather than rewriting them to `a*`.
    static Regexp rawUnary(RegexpOp operator, long parseFlags, Regexp child)
    {
        requireNonNull(operator, "operator is null");
        requireNonNull(child, "child is null");
        if (operator != RegexpOp.STAR && operator != RegexpOp.PLUS && operator != RegexpOp.QUEST) {
            throw new IllegalArgumentException("operator must be STAR/PLUS/QUEST");
        }
        return new Regexp(operator, parseFlags, List.of(child), 0, null, null, 0, null, 0, 0, 0);
    }

    private static Regexp starPlusOrQuest(RegexpOp operator, long parseFlags, Regexp child)
    {
        // Squash **, ++ and ??.
        if (operator == child.op() && parseFlags == child.parseFlags()) {
            return child;
        }

        // Squash *+, *?, +*, +?, ?* and ?+. They all squash to *.
        if ((child.op() == RegexpOp.STAR || child.op() == RegexpOp.PLUS || child.op() == RegexpOp.QUEST) &&
                parseFlags == child.parseFlags()) {
            if (child.op() == RegexpOp.STAR) {
                return child;
            }

            // Rewrite child to STAR.
            return new Regexp(RegexpOp.STAR, parseFlags, List.of(child.child(0)), 0, null, null, 0, null, 0, 0, 0);
        }

        return new Regexp(operator, parseFlags, List.of(child), 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp repeat(long parseFlags, Regexp child, int min, int max)
    {
        requireNonNull(child, "child is null");
        if (min < 0) {
            throw new IllegalArgumentException("min must be >= 0");
        }
        if (max != -1 && max < min) {
            throw new IllegalArgumentException("max must be -1 or >= min");
        }
        return new Regexp(RegexpOp.REPEAT, parseFlags, List.of(child), 0, null, null, 0, null, min, max, 0);
    }

    static Regexp concat(long parseFlags, List<Regexp> children)
    {
        requireNonNull(children, "children is null");
        if (children.size() < 2) {
            throw new IllegalArgumentException("concat requires >= 2 children");
        }
        return new Regexp(RegexpOp.CONCAT, parseFlags, children, 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp alternate(long parseFlags, List<Regexp> children)
    {
        requireNonNull(children, "children is null");
        if (children.size() < 2) {
            throw new IllegalArgumentException("alternate requires >= 2 children");
        }
        return new Regexp(RegexpOp.ALTERNATE, parseFlags, children, 0, null, null, 0, null, 0, 0, 0);
    }

    static Regexp haveMatch(long parseFlags, int matchId)
    {
        if (matchId < 0) {
            throw new IllegalArgumentException("matchId must be >= 0");
        }
        return new Regexp(RegexpOp.HAVE_MATCH, parseFlags, List.of(), 0, null, null, 0, null, 0, 0, matchId);
    }

    static final int MAX_REPEAT = 1000;

    static int maxRune(long parseFlags)
    {
        return (parseFlags & LATIN1) == 0 ? RUNEMAX : 0xFF;
    }

    @Override
    public boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Regexp right)) {
            return false;
        }
        if (op != right.op) {
            return false;
        }
        if (equalityFlags() != right.equalityFlags()) {
            return false;
        }

        return switch (op) {
            case NO_MATCH, EMPTY_MATCH, ANY_CHAR, ANY_BYTE, BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_TEXT, END_TEXT -> true;
            case LITERAL -> rune == right.rune;
            case LITERAL_STRING -> Arrays.equals(runes, right.runes);
            case CHAR_CLASS -> Objects.equals(charClass, right.charClass);
            case CAPTURE -> captureIndex == right.captureIndex && Objects.equals(name, right.name) && Objects.equals(child(0), right.child(0));
            case REPEAT -> min == right.min && max == right.max && Objects.equals(child(0), right.child(0));
            case HAVE_MATCH -> matchId == right.matchId;
            case STAR, PLUS, QUEST -> Objects.equals(child(0), right.child(0));
            case CONCAT, ALTERNATE -> Arrays.equals(children, right.children);
        };
    }

    @Override
    public int hashCode()
    {
        int result = 31 * op.hashCode() + Long.hashCode(equalityFlags());

        return switch (op) {
            case NO_MATCH, EMPTY_MATCH, ANY_CHAR, ANY_BYTE, BEGIN_LINE, END_LINE, WORD_BOUNDARY, NO_WORD_BOUNDARY, BEGIN_TEXT, END_TEXT -> result;
            case LITERAL -> 31 * result + rune;
            case LITERAL_STRING -> 31 * result + Arrays.hashCode(runes);
            case CHAR_CLASS -> 31 * result + Objects.hashCode(charClass);
            case CAPTURE -> {
                result = 31 * result + captureIndex;
                result = 31 * result + Objects.hashCode(name);
                yield 31 * result + Objects.hashCode(child(0));
            }
            case REPEAT -> {
                result = 31 * result + min;
                result = 31 * result + max;
                yield 31 * result + Objects.hashCode(child(0));
            }
            case HAVE_MATCH -> 31 * result + matchId;
            case STAR, PLUS, QUEST -> 31 * result + Objects.hashCode(child(0));
            case CONCAT, ALTERNATE -> 31 * result + Arrays.hashCode(children);
        };
    }

    private long equalityFlags()
    {
        return switch (op) {
            case BEGIN_LINE -> {
                if ((parseFlags & RUST_ASSERTION) != 0) {
                    yield RUST_ASSERTION;
                }
                if ((parseFlags & TRINO_LINE) != 0) {
                    yield TRINO_LINE;
                }
                if ((parseFlags & JAVA_LINE) == 0) {
                    yield 0;
                }
                yield parseFlags & (JAVA_LINE | JAVA_UNIX_LINES);
            }
            case END_LINE -> parseFlags & (JAVA_LINE | RUST_ASSERTION);
            case END_TEXT -> parseFlags & (WAS_DOLLAR | FINAL_LINE_END | JAVA_FINAL_END);
            case WORD_BOUNDARY, NO_WORD_BOUNDARY -> parseFlags &
                    (UNICODE_WORD_BOUNDARY | JAVA_WORD_BOUNDARY | JAVA_UNICODE_CHARACTER_CLASS | RUST_ASSERTION | RUST_WORD_END | RUST_WORD_HALF);
            case LITERAL, LITERAL_STRING -> parseFlags & (FOLD_CASE | FULL_CASE_FOLD | LATIN1);
            // A Rust byte class is not the class of the same code points.
            case CHAR_CLASS -> parseFlags & LATIN1;
            case STAR, PLUS, QUEST, REPEAT -> parseFlags & NON_GREEDY;
            default -> 0;
        };
    }

    private static Regexp[] childArray(List<Regexp> children)
    {
        if (children instanceof ChildList existing) {
            return existing.values;
        }
        if (children.isEmpty()) {
            return NO_CHILDREN;
        }
        Regexp[] values = children.toArray(new Regexp[0]);
        for (Regexp value : values) {
            requireNonNull(value, "child is null");
        }
        return values;
    }

    /// Read-only list view of a node's children. Nodes keep the bare array so the view costs
    /// nothing when retained; building a node from another node's view reuses the array.
    private static final class ChildList
            extends AbstractList<Regexp>
            implements RandomAccess
    {
        private final Regexp[] values;

        private ChildList(Regexp[] values)
        {
            this.values = values;
        }

        @Override
        public Regexp get(int index)
        {
            return values[index];
        }

        @Override
        public int size()
        {
            return values.length;
        }
    }
}
