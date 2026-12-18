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

import static java.util.Objects.requireNonNull;

final class EmptyOp
{
    public static final int EMPTY_BEGIN_LINE = 1 << 0;
    public static final int EMPTY_END_LINE = 1 << 1;
    public static final int EMPTY_BEGIN_TEXT = 1 << 2;
    public static final int EMPTY_END_TEXT = 1 << 3;
    public static final int EMPTY_WORD_BOUNDARY = 1 << 4;
    public static final int EMPTY_NO_WORD_BOUNDARY = 1 << 5;
    // The DFA keeps the first eight assertions as state flags and maps the Rust ones and the Java
    // and Trino word boundaries below onto its own flags; these use the last two of the eight.
    public static final int EMPTY_TRINO_BEGIN_LINE = 1 << 6;
    public static final int EMPTY_TRINO_END_LINE = 1 << 7;
    public static final int EMPTY_END_TEXT_OR_FINAL_NEWLINE = 1 << 8;
    public static final int EMPTY_UNICODE_WORD_BOUNDARY = 1 << 9;
    public static final int EMPTY_NO_UNICODE_WORD_BOUNDARY = 1 << 10;
    public static final int EMPTY_JAVA_BEGIN_LINE = 1 << 11;
    public static final int EMPTY_JAVA_END_LINE = 1 << 12;
    public static final int EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR = 1 << 13;
    public static final int EMPTY_JAVA_WORD_BOUNDARY = 1 << 14;
    public static final int EMPTY_JAVA_NO_WORD_BOUNDARY = 1 << 15;
    public static final int EMPTY_JAVA_UNICODE_WORD_BOUNDARY = 1 << 16;
    public static final int EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY = 1 << 17;
    // The Rust crate's CRLF multi-line anchors, its Unicode \b and \B, and the sides of its start
    // and end word boundaries. A start or end boundary requires one side of each kind; a half
    // boundary requires only the non-word side, and for Unicode word characters also that the
    // text on that side, if any, decodes as UTF-8.
    public static final int EMPTY_RUST_CRLF_BEGIN_LINE = 1 << 18;
    public static final int EMPTY_RUST_CRLF_END_LINE = 1 << 19;
    public static final int EMPTY_RUST_WORD_BEFORE = 1 << 20;
    public static final int EMPTY_RUST_NON_WORD_BEFORE = 1 << 21;
    public static final int EMPTY_RUST_WORD_AFTER = 1 << 22;
    public static final int EMPTY_RUST_NON_WORD_AFTER = 1 << 23;
    public static final int EMPTY_RUST_UNICODE_WORD_BEFORE = 1 << 24;
    public static final int EMPTY_RUST_UNICODE_NON_WORD_BEFORE = 1 << 25;
    public static final int EMPTY_RUST_UNICODE_WORD_AFTER = 1 << 26;
    public static final int EMPTY_RUST_UNICODE_NON_WORD_AFTER = 1 << 27;
    public static final int EMPTY_RUST_UNICODE_WORD_BOUNDARY = 1 << 28;
    public static final int EMPTY_RUST_NO_UNICODE_WORD_BOUNDARY = 1 << 29;
    public static final int EMPTY_RUST_UNICODE_VALID_BEFORE = 1 << 30;
    public static final int EMPTY_RUST_UNICODE_VALID_AFTER = 1 << 31;
    // All 32 assertion bits are allocated.

    static final int RUST_CRLF_LINE = EMPTY_RUST_CRLF_BEGIN_LINE | EMPTY_RUST_CRLF_END_LINE;
    private static final int RUST_WORD_SIDES =
            EMPTY_RUST_WORD_BEFORE |
                    EMPTY_RUST_NON_WORD_BEFORE |
                    EMPTY_RUST_WORD_AFTER |
                    EMPTY_RUST_NON_WORD_AFTER;
    static final int RUST_UNICODE_WORD_ASSERTIONS =
            EMPTY_RUST_UNICODE_WORD_BEFORE |
                    EMPTY_RUST_UNICODE_NON_WORD_BEFORE |
                    EMPTY_RUST_UNICODE_WORD_AFTER |
                    EMPTY_RUST_UNICODE_NON_WORD_AFTER |
                    EMPTY_RUST_UNICODE_WORD_BOUNDARY |
                    EMPTY_RUST_NO_UNICODE_WORD_BOUNDARY |
                    EMPTY_RUST_UNICODE_VALID_BEFORE |
                    EMPTY_RUST_UNICODE_VALID_AFTER;
    static final int RUST_WORD_ASSERTIONS = RUST_WORD_SIDES | RUST_UNICODE_WORD_ASSERTIONS;
    static final int RUST_ASSERTIONS = RUST_CRLF_LINE | RUST_WORD_ASSERTIONS;

    // The assertions that a program whose empty assertions stay on character boundaries (see
    // Prog#emptyAssertionsStayOnCharacterBoundaries) holds only where the byte at the position is
    // not a continuation byte, or at an edge of the context: the ASCII \B, which can hold inside a
    // character while failing at the boundaries around it, and the ASCII non-word side that reads
    // the byte at the position, which \b{end-half}, \b{end} and \> check. Paired with
    // \b{start-half}, that side too can hold inside a character while failing around it. These
    // are the forward program's bits, and the ones contextFlags reads; a reversed program reads
    // that byte before its position, so its side is EMPTY_RUST_NON_WORD_BEFORE.
    static final int CHARACTER_BOUNDARY_ASSERTIONS = EMPTY_NO_WORD_BOUNDARY | EMPTY_RUST_NON_WORD_AFTER;
    static final int REVERSED_CHARACTER_BOUNDARY_ASSERTIONS = EMPTY_NO_WORD_BOUNDARY | EMPTY_RUST_NON_WORD_BEFORE;

    // The JDK's Dollar assertions: $, multiline $, and \Z.
    static final int JAVA_END_ASSERTIONS = EMPTY_JAVA_END_LINE | EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR;
    private static final int JAVA_WORD_BOUNDARIES = EMPTY_JAVA_WORD_BOUNDARY | EMPTY_JAVA_NO_WORD_BOUNDARY;
    private static final int JAVA_UNICODE_WORD_BOUNDARIES = EMPTY_JAVA_UNICODE_WORD_BOUNDARY | EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY;
    // Assertions that hold only at a code point boundary.
    private static final int CODE_POINT_ASSERTIONS = JAVA_WORD_BOUNDARIES | JAVA_UNICODE_WORD_BOUNDARIES;
    // Java's \b and \B and Trino's Unicode \b and \B, which decode the character on each side.
    static final int JAVA_TRINO_WORD_BOUNDARIES = CODE_POINT_ASSERTIONS | EMPTY_UNICODE_WORD_BOUNDARY | EMPTY_NO_UNICODE_WORD_BOUNDARY;
    // The word assertions that decode the text. Between ASCII bytes and text edges each is its
    // ASCII form; next to a byte outside ASCII the DFA decides them from a lead byte whose
    // characters share one class or from the decoded text, and quits only on malformed text.
    static final int DECODING_WORD_ASSERTIONS = RUST_UNICODE_WORD_ASSERTIONS | JAVA_TRINO_WORD_BOUNDARIES;

    public static final int TEXT_DEPENDENT =
            EMPTY_END_TEXT_OR_FINAL_NEWLINE |
                    EMPTY_UNICODE_WORD_BOUNDARY |
                    EMPTY_NO_UNICODE_WORD_BOUNDARY |
                    EMPTY_JAVA_BEGIN_LINE |
                    EMPTY_JAVA_END_LINE |
                    EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR |
                    EMPTY_JAVA_WORD_BOUNDARY |
                    EMPTY_JAVA_NO_WORD_BOUNDARY |
                    EMPTY_JAVA_UNICODE_WORD_BOUNDARY |
                    EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY |
                    EMPTY_TRINO_BEGIN_LINE |
                    EMPTY_TRINO_END_LINE |
                    RUST_ASSERTIONS;

    // The kinds of byte a DFA that decides word assertions tells apart, in the low three bits of
    // decodingByteKind, with the character length of a word or non-word lead above them.
    static final int ASCII_BYTE = 0;
    static final int CONTINUATION_BYTE = 1;
    // A lead whose characters do not share one class or that limits the byte after it, or a
    // byte that starts no valid character (C0, C1, and F5 through FF): next to an assertion, its
    // transition is read from the text, so its length does not matter.
    static final int MIXED_LEAD_BYTE = 2;
    static final int WORD_LEAD_BYTE = 3;
    static final int NON_WORD_LEAD_BYTE = 4;
    static final int BYTE_KIND_MASK = 0x7;
    static final int LEAD_LENGTH_SHIFT = 3;

    private EmptyOp() {}

    /// Returns the word rules, as [UnicodeGroups#wordCharacterClass] takes them, of the word
    /// assertions among `assertions` that decode the text.
    static int wordRules(int assertions)
    {
        int wordRules = 0;
        if ((assertions & RUST_UNICODE_WORD_ASSERTIONS) != 0) {
            wordRules |= UnicodeGroups.RUST_WORD_RULE;
        }
        if ((assertions & JAVA_WORD_BOUNDARIES) != 0) {
            wordRules |= UnicodeGroups.JAVA_WORD_RULE;
        }
        if ((assertions & JAVA_UNICODE_WORD_BOUNDARIES) != 0) {
            wordRules |= UnicodeGroups.JAVA_UNICODE_WORD_RULE;
        }
        if ((assertions & (EMPTY_UNICODE_WORD_BOUNDARY | EMPTY_NO_UNICODE_WORD_BOUNDARY)) != 0) {
            wordRules |= UnicodeGroups.TRINO_WORD_RULE;
        }
        return wordRules;
    }

    /// Returns the kind of the byte `value` under `wordRules`, with the length of the character
    /// it leads above [#LEAD_LENGTH_SHIFT] for a word or non-word lead.
    static int decodingByteKind(int value, int wordRules)
    {
        if (value < 0x80) {
            return ASCII_BYTE;
        }
        if (value < 0xC0) {
            return CONTINUATION_BYTE;
        }
        if (value < 0xC2 || value > 0xF4) {
            return MIXED_LEAD_BYTE;
        }
        int length = value < 0xE0 ? 2 : value < 0xF0 ? 3 : 4;
        return switch (UnicodeGroups.wordLeadClass(value, wordRules)) {
            case UnicodeGroups.WORD_CHARACTER -> WORD_LEAD_BYTE | (length << LEAD_LENGTH_SHIFT);
            case UnicodeGroups.NON_WORD_CHARACTER -> NON_WORD_LEAD_BYTE | (length << LEAD_LENGTH_SHIFT);
            default -> MIXED_LEAD_BYTE;
        };
    }

    /// Returns the valid character that holds the byte before `position`, as `(bytes << 2) |
    /// class`: its class under `wordRules`, and how many of its bytes lie at or after
    /// `position`, 0 when it ends there. Returns -1 when that byte is in no valid character, or
    /// when stray continuation bytes follow the character it is in. `position` must be after
    /// `begin`.
    static int characterBefore(byte[] bytes, int begin, int end, int position, int wordRules)
    {
        int start = previousCodePointStart(bytes, begin, position);
        long decoded = Utf8.decode(bytes, start, end);
        int width = Utf8.decodedWidth(decoded);
        if (!isValid(decoded) || start + width < position) {
            return -1;
        }
        int characterClass = UnicodeGroups.wordCharacterClass(Utf8.decodedCodePoint(decoded), wordRules);
        return ((start + width - position) << 2) | characterClass;
    }

    /// Returns the bits of [#CHARACTER_BOUNDARY_ASSERTIONS] that the rule of a program whose empty
    /// assertions stay on character boundaries clears at `position`: all of them when the byte at
    /// `position` is a continuation byte and `position` is strictly inside the context from
    /// `begin` to `end`, and none otherwise. The context's start counts as a boundary, as RE2's
    /// empty-match filter treats a matcher region's start, though the byte there may continue a
    /// character.
    static int assertionsFailingInsideCharacter(byte[] bytes, int begin, int end, int position)
    {
        return position > begin && position < end && (bytes[position] & 0xC0) == 0x80 ? CHARACTER_BOUNDARY_ASSERTIONS : 0;
    }

    /// As [#assertionsFailingInsideCharacter(byte[],int,int,int)], for `position` in the backing
    /// array of `context`, the whole context. Unlike [#contextFlags(Slice,int)], it checks neither:
    /// its callers have already passed both to `contextFlags`, which does.
    static int assertionsFailingInsideCharacter(Slice context, int position)
    {
        int begin = context.byteArrayOffset();
        return assertionsFailingInsideCharacter(context.byteArray(), begin, begin + context.length(), position);
    }

    static int contextFlags(Slice text, int position)
    {
        requireNonNull(text, "text is null");
        int begin = text.byteArrayOffset();
        int end = begin + text.length();
        checkPosition(position, begin, end);
        return contextFlags(text.byteArray(), begin, end, position);
    }

    static int contextFlags(Slice text, int position, int textDependentAssertions)
    {
        requireNonNull(text, "text is null");
        int begin = text.byteArrayOffset();
        int end = begin + text.length();
        checkPosition(position, begin, end);
        return contextFlags(text.byteArray(), begin, end, position, textDependentAssertions);
    }

    static int contextFlags(byte[] bytes, int begin, int end, int position, int textDependentAssertions)
    {
        int flags = contextFlags(bytes, begin, end, position);
        if ((textDependentAssertions & TEXT_DEPENDENT) == 0) {
            return flags;
        }

        if ((textDependentAssertions & EMPTY_END_TEXT_OR_FINAL_NEWLINE) != 0 &&
                (position == end || (position + 1 == end && bytes[position] == '\n'))) {
            flags |= EMPTY_END_TEXT_OR_FINAL_NEWLINE;
        }

        if ((textDependentAssertions & EMPTY_JAVA_BEGIN_LINE) != 0 &&
                isJavaBeginLine(bytes, begin, end, position)) {
            flags |= EMPTY_JAVA_BEGIN_LINE;
        }

        if ((textDependentAssertions & EMPTY_JAVA_END_LINE) != 0 &&
                isJavaEndLine(bytes, begin, end, position)) {
            flags |= EMPTY_JAVA_END_LINE;
        }

        if ((textDependentAssertions & EMPTY_TRINO_BEGIN_LINE) != 0 &&
                isTrinoBeginLine(bytes, begin, end, position)) {
            flags |= EMPTY_TRINO_BEGIN_LINE;
        }

        if ((textDependentAssertions & EMPTY_TRINO_END_LINE) != 0 &&
                isTrinoEndLine(bytes, begin, end, position)) {
            flags |= EMPTY_TRINO_END_LINE;
        }

        if ((textDependentAssertions & EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR) != 0 && isJavaEndTextOrFinalTerminator(bytes, begin, end, position)) {
            flags |= EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR;
        }

        if ((textDependentAssertions &
                (EMPTY_UNICODE_WORD_BOUNDARY | EMPTY_NO_UNICODE_WORD_BOUNDARY)) != 0 &&
                isCodePointBoundary(bytes, begin, end, position)) {
            boolean unicodeBoundary = isUnicodeWord(previousCodePoint(bytes, begin, position)) !=
                    isUnicodeWord(nextCodePoint(bytes, end, position));
            flags |= unicodeBoundary ? EMPTY_UNICODE_WORD_BOUNDARY : EMPTY_NO_UNICODE_WORD_BOUNDARY;
        }

        // No program mixes Rust and Java assertions, so the Rust arm excludes both Java arms.
        if ((textDependentAssertions & (CODE_POINT_ASSERTIONS | RUST_ASSERTIONS)) != 0) {
            if ((textDependentAssertions & JAVA_WORD_BOUNDARIES) != 0) {
                if (hasAsciiNeighbors(bytes, begin, end, position)) {
                    boolean asciiBoundary = (flags & EMPTY_WORD_BOUNDARY) != 0;
                    flags |= asciiBoundary ? EMPTY_JAVA_WORD_BOUNDARY : EMPTY_JAVA_NO_WORD_BOUNDARY;
                    if ((textDependentAssertions & JAVA_UNICODE_WORD_BOUNDARIES) != 0) {
                        flags |= asciiBoundary ? EMPTY_JAVA_UNICODE_WORD_BOUNDARY : EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY;
                    }
                }
                else if (isCodePointBoundary(bytes, begin, end, position)) {
                    boolean javaBoundary = isJavaWordBoundary(bytes, begin, end, position, false, null);
                    flags |= javaBoundary ? EMPTY_JAVA_WORD_BOUNDARY : EMPTY_JAVA_NO_WORD_BOUNDARY;
                    if ((textDependentAssertions & JAVA_UNICODE_WORD_BOUNDARIES) != 0) {
                        flags |= javaUnicodeWordBoundaryFlags(bytes, begin, end, position);
                    }
                }
            }
            else if ((textDependentAssertions & RUST_ASSERTIONS) != 0) {
                flags |= rustContextFlags(bytes, begin, end, position, textDependentAssertions);
            }
            else if (hasAsciiNeighbors(bytes, begin, end, position)) {
                flags |= (flags & EMPTY_WORD_BOUNDARY) != 0 ? EMPTY_JAVA_UNICODE_WORD_BOUNDARY : EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY;
            }
            else if (isCodePointBoundary(bytes, begin, end, position)) {
                flags |= javaUnicodeWordBoundaryFlags(bytes, begin, end, position);
            }
        }

        return flags;
    }

    // An ASCII byte is a whole character and never a nonspacing mark, and Java's word characters,
    // with or without (?U), are exactly [A-Za-z0-9_] in ASCII. So with an ASCII byte or a text edge
    // on each side, Java's \b and \B take the word boundary bit the overload without assertions
    // sets, as they do on the DFA.
    private static boolean hasAsciiNeighbors(byte[] bytes, int begin, int end, int position)
    {
        return (position == begin || bytes[position - 1] >= 0) && (position == end || bytes[position] >= 0);
    }

    private static int javaUnicodeWordBoundaryFlags(byte[] bytes, int begin, int end, int position)
    {
        boolean javaBoundary = isJavaWordBoundary(bytes, begin, end, position, true, null);
        return javaBoundary ? EMPTY_JAVA_UNICODE_WORD_BOUNDARY : EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY;
    }

    // The crate's assertions from regex-automata's util/look.rs, which read bytes at any position,
    // including inside a character or in text that is not UTF-8.
    private static int rustContextFlags(byte[] bytes, int begin, int end, int position, int textDependentAssertions)
    {
        int flags = 0;
        if ((textDependentAssertions & RUST_CRLF_LINE) != 0) {
            if (position == begin ||
                    bytes[position - 1] == '\n' ||
                    (bytes[position - 1] == '\r' && (position == end || bytes[position] != '\n'))) {
                flags |= EMPTY_RUST_CRLF_BEGIN_LINE;
            }
            if (position == end ||
                    bytes[position] == '\r' ||
                    (bytes[position] == '\n' && (position == begin || bytes[position - 1] != '\r'))) {
                flags |= EMPTY_RUST_CRLF_END_LINE;
            }
        }
        if ((textDependentAssertions & RUST_WORD_SIDES) != 0) {
            flags |= isAsciiWord(position > begin ? bytes[position - 1] : -1) ? EMPTY_RUST_WORD_BEFORE : EMPTY_RUST_NON_WORD_BEFORE;
            flags |= isAsciiWord(position < end ? bytes[position] : -1) ? EMPTY_RUST_WORD_AFTER : EMPTY_RUST_NON_WORD_AFTER;
        }
        if ((textDependentAssertions & RUST_UNICODE_WORD_ASSERTIONS) != 0) {
            // The crate's utf8::decode_last and utf8::decode: the character before the position is
            // the one decoded from the nearest byte that is not a continuation byte, within the
            // four bytes before the position, even if stray continuation bytes follow it before the
            // position. A side that does not decode is not a word character.
            long before = position == begin ? 0 : Utf8.decode(bytes, previousCodePointStart(bytes, begin, position), position);
            long after = position == end ? 0 : Utf8.decode(bytes, position, end);
            boolean validBefore = position == begin || isValid(before);
            boolean validAfter = position == end || isValid(after);
            boolean wordBefore = position > begin && validBefore && UnicodeGroups.isWord(Utf8.decodedCodePoint(before));
            boolean wordAfter = position < end && validAfter && UnicodeGroups.isWord(Utf8.decodedCodePoint(after));
            flags |= wordBefore ? EMPTY_RUST_UNICODE_WORD_BEFORE : EMPTY_RUST_UNICODE_NON_WORD_BEFORE;
            flags |= wordAfter ? EMPTY_RUST_UNICODE_WORD_AFTER : EMPTY_RUST_UNICODE_NON_WORD_AFTER;
            if (wordBefore != wordAfter) {
                flags |= EMPTY_RUST_UNICODE_WORD_BOUNDARY;
            }
            // \B requires each side that is present to decode, and a half boundary its non-word
            // side, so neither matches inside a character. A missing side at the start or end of
            // the text counts as valid and non-word.
            if (validBefore) {
                flags |= EMPTY_RUST_UNICODE_VALID_BEFORE;
            }
            if (validAfter) {
                flags |= EMPTY_RUST_UNICODE_VALID_AFTER;
            }
            if (wordBefore == wordAfter && validBefore && validAfter) {
                flags |= EMPTY_RUST_NO_UNICODE_WORD_BOUNDARY;
            }
        }
        return flags;
    }

    private static boolean isValid(long decoded)
    {
        return Utf8.decodedCodePoint(decoded) != Utf8.RUNE_ERROR || Utf8.decodedWidth(decoded) != 1;
    }

    private static boolean isJavaBeginLine(byte[] bytes, int begin, int end, int position)
    {
        if (position == end) {
            return false;
        }
        if (position == begin) {
            return true;
        }

        int previousCodePoint = previousCodePoint(bytes, begin, position);
        if (!isJavaLineTerminator(previousCodePoint)) {
            return false;
        }
        return previousCodePoint != '\r' || nextCodePoint(bytes, end, position) != '\n';
    }

    private static boolean isTrinoBeginLine(byte[] bytes, int begin, int end, int position)
    {
        return position == begin || (position < end && bytes[position - 1] == '\n');
    }

    private static boolean isTrinoEndLine(byte[] bytes, int begin, int end, int position)
    {
        return position == end || (position > begin && bytes[position] == '\n');
    }

    private static boolean isJavaEndLine(byte[] bytes, int begin, int end, int position)
    {
        if (position == end) {
            return true;
        }

        int nextCodePoint = nextCodePoint(bytes, end, position);
        if (!isJavaLineTerminator(nextCodePoint)) {
            return false;
        }
        return nextCodePoint != '\n' || previousCodePoint(bytes, begin, position) != '\r';
    }

    private static boolean isJavaEndTextOrFinalTerminator(byte[] bytes, int begin, int end, int position)
    {
        if (position == end) {
            return true;
        }

        int nextCodePoint = nextCodePoint(bytes, end, position);
        int nextPosition = nextCodePointPosition(bytes, end, position);
        if (nextCodePoint == '\r' && nextPosition < end && nextCodePoint(bytes, end, nextPosition) == '\n') {
            return nextCodePointPosition(bytes, end, nextPosition) == end;
        }
        // A final CR LF is one terminator, so the JDK refuses the position between its bytes.
        if (nextCodePoint == '\n' && position > begin && bytes[position - 1] == '\r') {
            return false;
        }
        return isJavaLineTerminator(nextCodePoint) && nextPosition == end;
    }

    /// Returns whether `text` ends in a line terminator before which `assertion`, an end
    /// assertion [Prog#finalTerminatorEndAssertion()] names, also matches: an LF for
    /// [#EMPTY_END_TEXT_OR_FINAL_NEWLINE], and any Java line terminator for
    /// [#EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR]. If false, the assertion can hold only at the
    /// text end.
    static boolean endsWithFinalTerminator(int assertion, Slice text)
    {
        byte[] bytes = text.byteArray();
        int begin = text.byteArrayOffset();
        int end = begin + text.length();
        if (end == begin) {
            return false;
        }
        int last = bytes[end - 1] & 0xFF;
        if (last == '\n') {
            return true;
        }
        if (assertion != EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR) {
            return false;
        }
        // CR, or the last byte of U+0085 (C2 85), U+2028 (E2 80 A8), or U+2029 (E2 80 A9).
        return last == '\r' ||
                (last == 0x85 && end - begin >= 2 && (bytes[end - 2] & 0xFF) == 0xC2) ||
                ((last == 0xA8 || last == 0xA9) && end - begin >= 3 && (bytes[end - 2] & 0xFF) == 0x80 && (bytes[end - 3] & 0xFF) == 0xE2);
    }

    /// Returns the Java $ flags to clear when a CR precedes the context: at a context start on the
    /// LF of a CR LF, because the JDK's $ reads the CR before a matcher region.
    static int javaEndFlagsRefusedAfterCarriageReturn(byte[] bytes, int begin, int end, int position)
    {
        if (position == begin && position < end && bytes[position] == '\n') {
            return JAVA_END_ASSERTIONS;
        }
        return 0;
    }

    private static boolean isJavaLineTerminator(int codePoint)
    {
        return codePoint == '\n' ||
                codePoint == '\r' ||
                codePoint == 0x0085 ||
                codePoint == 0x2028 ||
                codePoint == 0x2029;
    }

    /// Returns how many code points Java's `\b` reads before nonspacing marks to find their
    /// bases, when evaluated at every code point boundary of `text`.
    static int javaBoundaryBaseStepsForDiagnostics(Slice text)
    {
        byte[] bytes = text.byteArray();
        int begin = text.byteArrayOffset();
        int end = begin + text.length();
        int[] baseSteps = new int[1];
        for (int position = begin; position <= end; position++) {
            if (isCodePointBoundary(bytes, begin, end, position)) {
                isJavaWordBoundary(bytes, begin, end, position, false, baseSteps);
            }
        }
        return baseSteps[0];
    }

    private static boolean isJavaWordBoundary(byte[] bytes, int begin, int end, int position, boolean unicodeCharacterClass, int[] baseSteps)
    {
        // Java ignores a nonspacing mark for boundary purposes unless a preceding letter or digit gives it a base.
        // The JDK reads a mark after the boundary whole, but starts its walk at the last UTF-16 unit of a mark
        // before it, which for a supplementary mark is a lone low surrogate that gives no base.
        int previousStart = position;
        boolean wordBefore = false;
        boolean markBeforeNeedsBase = false;
        if (position > begin) {
            previousStart = previousCodePointStart(bytes, begin, position);
            int previous = nextCodePoint(bytes, end, previousStart);
            wordBefore = isJavaWordCharacter(previous, unicodeCharacterClass);
            markBeforeNeedsBase = !wordBefore && UnicodeGroups.isNonspacingMark(previous) && !Character.isSupplementaryCodePoint(previous);
        }
        boolean wordAfter = false;
        boolean markAfterNeedsBase = false;
        if (position < end) {
            int next = nextCodePoint(bytes, end, position);
            wordAfter = isJavaWordCharacter(next, unicodeCharacterClass);
            markAfterNeedsBase = !wordAfter && UnicodeGroups.isNonspacingMark(next);
        }

        if (markBeforeNeedsBase) {
            // The walk for a mark after the position first reads the mark before it, and then goes on as that
            // mark's own walk does, so the two sides agree. There is no boundary inside a run of marks, and only
            // the run's last mark walks back over it.
            if (markAfterNeedsBase) {
                return false;
            }
            return hasJavaBoundaryBaseCharacter(bytes, begin, end, previousStart, baseSteps) != wordAfter;
        }
        if (markAfterNeedsBase) {
            // The code point before is not a mark that needs a base, so the walk stops there.
            wordAfter = hasJavaBoundaryBaseCharacter(bytes, begin, end, position, baseSteps);
        }
        return wordBefore != wordAfter;
    }

    private static boolean isJavaWordCharacter(int codePoint, boolean unicodeCharacterClass)
    {
        return unicodeCharacterClass ? UnicodeGroups.isWord(codePoint) : isAsciiWord(codePoint);
    }

    private static boolean hasJavaBoundaryBaseCharacter(byte[] bytes, int begin, int end, int markStart, int[] baseSteps)
    {
        // The JDK walks back one UTF-16 unit at a time, so it reads any supplementary character it steps onto as a
        // lone low surrogate, which ends the walk with no base.
        int codePointStart = markStart;
        while (codePointStart > begin) {
            if (baseSteps != null) {
                baseSteps[0]++;
            }
            codePointStart = previousCodePointStart(bytes, begin, codePointStart);
            int codePoint = nextCodePoint(bytes, end, codePointStart);
            if (Character.isSupplementaryCodePoint(codePoint)) {
                return false;
            }
            if (UnicodeGroups.isLetterOrDigit(codePoint)) {
                return true;
            }
            if (!UnicodeGroups.isNonspacingMark(codePoint)) {
                return false;
            }
        }
        return false;
    }

    private static int contextFlags(byte[] bytes, int begin, int end, int position)
    {
        int flags = 0;

        if (position == begin) {
            flags |= EMPTY_BEGIN_TEXT | EMPTY_BEGIN_LINE;
        }
        else if (bytes[position - 1] == '\n') {
            flags |= EMPTY_BEGIN_LINE;
        }

        if (position == end) {
            flags |= EMPTY_END_TEXT | EMPTY_END_LINE;
        }
        else if (bytes[position] == '\n') {
            flags |= EMPTY_END_LINE;
        }

        boolean asciiBoundary = isAsciiWord(position > begin ? bytes[position - 1] : -1) !=
                isAsciiWord(position < end ? bytes[position] : -1);
        flags |= asciiBoundary ? EMPTY_WORD_BOUNDARY : EMPTY_NO_WORD_BOUNDARY;
        return flags;
    }

    private static void checkPosition(int position, int begin, int end)
    {
        if (position < begin || position > end) {
            throw new IllegalArgumentException("position out of range for text slice: position=" + position +
                    " begin=" + begin + " end=" + end);
        }
    }

    private static boolean isCodePointBoundary(byte[] bytes, int begin, int end, int position)
    {
        return position == begin ||
                position == end ||
                (bytes[position] & 0xC0) != 0x80;
    }

    private static int previousCodePoint(byte[] bytes, int begin, int position)
    {
        if (position == begin) {
            return -1;
        }

        int codePointStart = previousCodePointStart(bytes, begin, position);
        long decoded = Utf8.decode(bytes, codePointStart, position);
        if (Utf8.decodedWidth(decoded) != position - codePointStart) {
            return Utf8.RUNE_ERROR;
        }
        return Utf8.decodedCodePoint(decoded);
    }

    private static int previousCodePointStart(byte[] bytes, int begin, int position)
    {
        int codePointStart = position - 1;
        while (codePointStart > begin &&
                position - codePointStart < 4 &&
                (bytes[codePointStart] & 0xC0) == 0x80) {
            codePointStart--;
        }
        return codePointStart;
    }

    private static int nextCodePoint(byte[] bytes, int end, int position)
    {
        if (position == end) {
            return -1;
        }
        return Utf8.decodedCodePoint(Utf8.decode(bytes, position, end));
    }

    private static int nextCodePointPosition(byte[] bytes, int end, int position)
    {
        return position + Utf8.decodedWidth(Utf8.decode(bytes, position, end));
    }

    private static boolean isAsciiWord(int value)
    {
        return ('A' <= value && value <= 'Z') ||
                ('a' <= value && value <= 'z') ||
                ('0' <= value && value <= '9') ||
                value == '_';
    }

    static boolean isUnicodeWord(int codePoint)
    {
        return codePoint >= 0 && UnicodeGroups.isTrinoWord(codePoint);
    }
}
