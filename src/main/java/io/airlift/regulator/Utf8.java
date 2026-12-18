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
import io.airlift.slice.SliceOutput;

/// Minimal UTF-8 utilities. Each decoder states how it reads malformed bytes; the matching contract
/// for malformed input belongs to each language frontend.
final class Utf8
{
    static final int RUNE_ERROR = 0xFFFD;

    private Utf8() {}

    /// Decodes a single UTF-8 code point starting at `index`.
    ///
    /// Returns a packed long:
    /// - high 32 bits: width in bytes (0 at end)
    /// - low 32 bits: code point (unsigned)
    ///
    /// For invalid sequences, returns `RUNE_ERROR` with width 1.
    /// Copied as `ScanKernelSupport.decode`; keep the copy in step.
    /// `BoundedCharacterClassCounter.skipScalarValues` repeats its rules for well-formed UTF-8;
    /// keep them in step.
    static long decode(byte[] bytes, int index, int end)
    {
        if (index >= end) {
            return pack(0, 0);
        }

        int b0 = bytes[index] & 0xFF;
        if (b0 < 0x80) {
            return pack(b0, 1);
        }

        // Reject invalid leading bytes and overlong 2-byte sequences.
        if (b0 < 0xC2) {
            return pack(RUNE_ERROR, 1);
        }

        if (b0 < 0xE0) {
            if (index + 1 >= end) {
                return pack(RUNE_ERROR, 1);
            }
            int b1 = bytes[index + 1] & 0xFF;
            if ((b1 & 0xC0) != 0x80) {
                return pack(RUNE_ERROR, 1);
            }
            int codePoint = ((b0 & 0x1F) << 6) | (b1 & 0x3F);
            return pack(codePoint, 2);
        }

        if (b0 < 0xF0) {
            if (index + 2 >= end) {
                return pack(RUNE_ERROR, 1);
            }
            int b1 = bytes[index + 1] & 0xFF;
            int b2 = bytes[index + 2] & 0xFF;
            if (((b1 & 0xC0) != 0x80) || ((b2 & 0xC0) != 0x80)) {
                return pack(RUNE_ERROR, 1);
            }
            int codePoint = ((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F);
            // Reject overlongs and surrogates.
            if (codePoint < 0x800 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
                return pack(RUNE_ERROR, 1);
            }
            return pack(codePoint, 3);
        }

        if (b0 < 0xF5) {
            if (index + 3 >= end) {
                return pack(RUNE_ERROR, 1);
            }
            int b1 = bytes[index + 1] & 0xFF;
            int b2 = bytes[index + 2] & 0xFF;
            int b3 = bytes[index + 3] & 0xFF;
            if (((b1 & 0xC0) != 0x80) || ((b2 & 0xC0) != 0x80) || ((b3 & 0xC0) != 0x80)) {
                return pack(RUNE_ERROR, 1);
            }
            int codePoint = ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
            // Reject overlongs and outside Unicode range.
            if (codePoint < 0x10000 || codePoint > 0x10FFFF) {
                return pack(RUNE_ERROR, 1);
            }
            return pack(codePoint, 4);
        }

        return pack(RUNE_ERROR, 1);
    }

    /// Returns the width of the character starting at `index`, which must be before
    /// `end`, when malformed input is read as if each maximal subpart had been replaced by
    /// U+FFFD (Unicode chapter 3, "U+FFFD Substitution of Maximal Subparts"). A well-formed sequence
    /// is one character. Otherwise the character is the longest prefix of a well-formed sequence
    /// that a bad byte or `end` cuts off, or one byte when no well-formed sequence starts
    /// with it. Only continuation bytes can follow the first byte of a character, so every ASCII
    /// byte and every lead byte starts a new character.
    /// Copied as `TrinoLikeKernelSupport.characterWidth`; keep the copy in step.
    static int characterWidth(byte[] bytes, int index, int end)
    {
        int b0 = bytes[index] & 0xFF;
        if (b0 < 0x80) {
            return 1;
        }
        if (b0 < 0xC2 || index + 1 >= end) {
            return 1;
        }
        int b1 = bytes[index + 1] & 0xFF;
        if ((b1 & 0xC0) != 0x80) {
            return 1;
        }
        if (b0 < 0xE0) {
            return 2;
        }
        if (b0 < 0xF0) {
            // After E0 a continuation byte below A0 would be overlong; after ED one above 9F, a surrogate.
            if ((b0 == 0xE0 && b1 < 0xA0) || (b0 == 0xED && b1 > 0x9F)) {
                return 1;
            }
            return index + 2 < end && (bytes[index + 2] & 0xC0) == 0x80 ? 3 : 2;
        }
        // After F0 a continuation byte below 90 would be overlong; after F4 one above 8F, beyond U+10FFFF.
        if (b0 > 0xF4 || (b0 == 0xF0 && b1 < 0x90) || (b0 == 0xF4 && b1 > 0x8F)) {
            return 1;
        }
        if (index + 2 >= end || (bytes[index + 2] & 0xC0) != 0x80) {
            return 2;
        }
        return index + 3 < end && (bytes[index + 3] & 0xC0) == 0x80 ? 4 : 3;
    }

    /// Returns the width of the non-ASCII character starting at `index`, which must be
    /// before `end`, as an RE2 class holding all of U+0080 through U+10FFFF reads it, or
    /// `0` when that class rejects the bytes there. Such a class consumes a lead byte
    /// C2-DF, E0-EF, or F0-F4 followed by one, two, or three continuation bytes, so it accepts
    /// overlong three- and four-byte forms, encoded surrogates, and values above U+10FFFF. It
    /// rejects bare continuation bytes, C0, C1, F5-FF, and sequences that a non-continuation byte
    /// or `end` cuts short.
    /// Copied as `ScanKernelSupport.re2CharacterWidth` and as the width table of
    /// `DotStarLiteralSpanMatcher`; keep the copies in step.
    static int re2CharacterWidth(byte[] bytes, int index, int end)
    {
        int b0 = bytes[index] & 0xFF;
        if (b0 < 0xC2 || b0 > 0xF4) {
            return 0;
        }
        int width = b0 < 0xE0 ? 2 : b0 < 0xF0 ? 3 : 4;
        if (width > end - index) {
            return 0;
        }
        for (int offset = 1; offset < width; offset++) {
            if ((bytes[index + offset] & 0xC0) != 0x80) {
                return 0;
            }
        }
        return width;
    }

    /// Reads the non-ASCII bytes at `index`, which [#decode] rejects, as the compiler's UTF-8 byte
    /// ranges for an RE2 class read them, and returns the code point and width packed as
    /// [#decode] packs them. A class holding every non-ASCII character (`matchesAllNonAscii`) has
    /// lenient byte ranges, so it matches a character of [#re2CharacterWidth] bytes, returned as
    /// U+0080, which such a class holds. Any other class accepts exactly the encodings of its
    /// members (see [Utf8MemberTable]), so an encoded surrogate is returned as its code point for
    /// the class to decide. Any other rejected bytes return code point `-1`, which no class holds,
    /// with width 1.
    static long re2DecodeMalformed(byte[] bytes, int index, int end, boolean matchesAllNonAscii)
    {
        if (matchesAllNonAscii) {
            int width = re2CharacterWidth(bytes, index, end);
            if (width != 0) {
                return pack(0x80, width);
            }
        }
        else if (isEncodedSurrogate(bytes, index, end)) {
            int surrogate = 0xD000 | ((bytes[index + 1] & 0x3F) << 6) | (bytes[index + 2] & 0x3F);
            return pack(surrogate, 3);
        }
        return pack(-1, 1);
    }

    /// Reads the character at `index`, which must be before `end`, as the compiler's UTF-8 byte
    /// ranges for an RE2 class read it, and returns the code point and width packed as [#decode]
    /// packs them: a valid character as [#decode] reads it, and other bytes as
    /// [#re2DecodeMalformed] reads them, with code point `-1`, which no class holds, where the
    /// class accepts nothing. Every sequence such a class accepts begins with a byte that is not
    /// a continuation byte, and any bytes after it are continuation bytes, so the character that
    /// ends at a position starts at [#previousCharacterStart].
    static long re2DecodeClassCharacter(byte[] bytes, int index, int end, boolean matchesAllNonAscii)
    {
        long decoded = decode(bytes, index, end);
        if (bytes[index] >= 0 || decodedWidth(decoded) > 1) {
            return decoded;
        }
        return re2DecodeMalformed(bytes, index, end, matchesAllNonAscii);
    }

    /// Returns where the character that [#re2DecodeClassCharacter] would read ending at `end`
    /// starts: the last byte before `end` that is not a continuation byte, at or after `start`
    /// and at most four bytes back, or else the earliest of those bytes, where no character can
    /// start. Requires `start < end`. A caller that does not know `end` to end a character reads
    /// the character there and checks that it ends at `end`.
    static int previousCharacterStart(byte[] bytes, int start, int end)
    {
        int position = end - 1;
        int minimum = Math.max(start, end - 4);
        while (position > minimum && (bytes[position] & 0xC0) == 0x80) {
            position--;
        }
        return position;
    }

    /// Returns whether the three bytes at `index` encode a surrogate code point, which [#decode]
    /// rejects.
    static boolean isEncodedSurrogate(byte[] bytes, int index, int end)
    {
        return (bytes[index] & 0xFF) == 0xED && end - index >= 3 && (bytes[index + 1] & 0xE0) == 0xA0 && (bytes[index + 2] & 0xC0) == 0x80;
    }

    static int decodedWidth(long decoded)
    {
        return (int) (decoded >>> 32);
    }

    static int decodedCodePoint(long decoded)
    {
        return (int) decoded;
    }

    static int firstInvalidOffset(Slice input)
    {
        byte[] bytes = input.byteArray();
        int startOffset = input.byteArrayOffset();
        int byteOffset = startOffset;
        int endOffset = startOffset + input.length();

        // Fast path: pure ASCII input is always valid UTF-8.
        while (byteOffset < endOffset && (bytes[byteOffset] & 0x80) == 0) {
            byteOffset++;
        }
        if (byteOffset == endOffset) {
            return -1;
        }

        while (byteOffset < endOffset) {
            long decodedRune = decode(bytes, byteOffset, endOffset);
            int decodedWidth = decodedWidth(decodedRune);
            if (decodedWidth == 0) {
                return byteOffset - startOffset;
            }
            int decodedCodePoint = decodedCodePoint(decodedRune);
            if (decodedWidth == 1 && decodedCodePoint == RUNE_ERROR && (bytes[byteOffset] & 0xFF) >= 0x80) {
                return byteOffset - startOffset;
            }
            byteOffset += decodedWidth;
        }
        return -1;
    }

    // Returns whether an offset in valid UTF-8 input is a character boundary.
    static boolean isCharacterBoundary(Slice input, int offset)
    {
        return offset == input.length() || (input.getByte(offset) & 0xC0) != 0x80;
    }

    /// Returns whether `offset` does not split a valid multi-byte UTF-8 character that lies within
    /// `[contextStart, contextEnd)`. The context's ends and offsets outside it are boundaries.
    /// Unlike [#isCharacterBoundary(Slice,int)], which assumes valid input and so treats every
    /// continuation byte as inside a character, this treats an offset inside malformed bytes, such
    /// as a stray continuation byte, a truncated sequence, or an encoded surrogate, as a boundary.
    static boolean isCharacterBoundary(Slice input, int contextStart, int contextEnd, int offset)
    {
        if (offset <= contextStart || offset >= contextEnd) {
            return true;
        }
        byte[] bytes = input.byteArray();
        int base = input.byteArrayOffset();
        int absoluteOffset = base + offset;
        if ((bytes[absoluteOffset] & 0xC0) != 0x80) {
            return true;
        }
        int absoluteStart = base + contextStart;
        int absoluteEnd = base + contextEnd;
        int lead = absoluteOffset - 1;
        int limit = Math.max(absoluteStart, absoluteOffset - 3);
        while (lead > limit && (bytes[lead] & 0xC0) == 0x80) {
            lead--;
        }
        if ((bytes[lead] & 0xC0) == 0x80) {
            return true;
        }
        int width = decodedWidth(decode(bytes, lead, absoluteEnd));
        return lead + width <= absoluteOffset;
    }

    /// Returns the start of the valid UTF-8 character that ends at `end` and starts at or after
    /// `start`, or `-1` when the bytes before `end` do not end in one. Requires `start < end`.
    static int previousRuneStart(byte[] bytes, int start, int end)
    {
        int position = end - 1;
        if (bytes[position] >= 0) {
            return position;
        }
        int minimum = Math.max(start, end - 4);
        while (position > minimum && (bytes[position] & 0xC0) == 0x80) {
            position--;
        }
        long decoded = decode(bytes, position, end);
        int width = decodedWidth(decoded);
        // A malformed byte decodes to RUNE_ERROR with width one, so this returns -1. A real
        // encoded U+FFFD has width three and is a valid character.
        return width > 1 && position + width == end ? position : -1;
    }

    static int encodedLength(int codePoint)
    {
        if (!Character.isValidCodePoint(codePoint)) {
            throw new IllegalArgumentException("invalid rune: " + codePoint);
        }
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    static int encode(byte[] output, int offset, int codePoint)
    {
        if (!Character.isValidCodePoint(codePoint)) {
            throw new IllegalArgumentException("invalid rune: " + codePoint);
        }
        // Branch on the code point, never on a length computed first: "UTF-8 Encoding By Code
        // Point" in REGULATOR_DECISIONS.md records the C2 miscompile (JDK-8376400) this avoids.
        if (codePoint <= 0x7F) {
            output[offset] = (byte) codePoint;
            return offset + 1;
        }
        if (codePoint <= 0x7FF) {
            output[offset] = (byte) (0xC0 | (codePoint >>> 6));
            output[offset + 1] = (byte) (0x80 | (codePoint & 0x3F));
            return offset + 2;
        }
        if (codePoint <= 0xFFFF) {
            output[offset] = (byte) (0xE0 | (codePoint >>> 12));
            output[offset + 1] = (byte) (0x80 | ((codePoint >>> 6) & 0x3F));
            output[offset + 2] = (byte) (0x80 | (codePoint & 0x3F));
            return offset + 3;
        }
        output[offset] = (byte) (0xF0 | (codePoint >>> 18));
        output[offset + 1] = (byte) (0x80 | ((codePoint >>> 12) & 0x3F));
        output[offset + 2] = (byte) (0x80 | ((codePoint >>> 6) & 0x3F));
        output[offset + 3] = (byte) (0x80 | (codePoint & 0x3F));
        return offset + 4;
    }

    static void encode(SliceOutput output, int codePoint)
    {
        if (!Character.isValidCodePoint(codePoint)) {
            throw new IllegalArgumentException("invalid rune: " + codePoint);
        }
        // Branch on the code point, never on a length computed first: "UTF-8 Encoding By Code
        // Point" in REGULATOR_DECISIONS.md records the C2 miscompile (JDK-8376400) this avoids.
        if (codePoint <= 0x7F) {
            output.writeByte(codePoint);
        }
        else if (codePoint <= 0x7FF) {
            output.writeByte(0xC0 | (codePoint >>> 6));
            output.writeByte(0x80 | (codePoint & 0x3F));
        }
        else if (codePoint <= 0xFFFF) {
            output.writeByte(0xE0 | (codePoint >>> 12));
            output.writeByte(0x80 | ((codePoint >>> 6) & 0x3F));
            output.writeByte(0x80 | (codePoint & 0x3F));
        }
        else {
            output.writeByte(0xF0 | (codePoint >>> 18));
            output.writeByte(0x80 | ((codePoint >>> 12) & 0x3F));
            output.writeByte(0x80 | ((codePoint >>> 6) & 0x3F));
            output.writeByte(0x80 | (codePoint & 0x3F));
        }
    }

    // Copied as ScanKernelSupport.pack; keep the copy in step.
    private static long pack(int codePoint, int width)
    {
        return (((long) width) << 32) | (codePoint & 0xFFFFFFFFL);
    }
}
