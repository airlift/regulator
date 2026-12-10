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
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.util.HexFormat;

import static java.util.Objects.requireNonNull;

/// The rule a filtered pattern collection canonicalizes its prefilter atoms and the searched text
/// with. [Prefilter] maps each literal rune of a pattern to atom bytes with
/// [#atom(int\[\])], and [FilteredPatterns] searches [#canonicalizeText(Slice)] for those atoms, so
/// the two must agree: text a pattern matches canonicalizes to bytes that contain every atom the
/// pattern's prefilter requires. A rule reads atoms and text either as UTF-8 or as Latin-1, one
/// byte per character.
///
/// A UTF-8 rule maps each code point, in atoms and text alike, to its simple fold under the case
/// folding of the patterns' language. A parse spells out a case-insensitive character as a class of
/// the members of its case class, each of which gives its own atom, except an ASCII letter, whose
/// case-folded literal matches the letter in either case and no other code point. Any rule that
/// maps atoms and text one code point at a time, and folds ASCII letters, is therefore sound: each
/// code point a pattern matches canonicalizes as one of its atoms does. Folding with the
/// language's own case classes maps a whole class to one code point, so the class gives one atom.
///
/// Every UTF-8 atom is valid UTF-8 ([#checkAtom(Slice)]), because [Prefilter] gives no atom to a
/// rune that is no character of the text. A surrogate code point, which an RE2 pattern can name,
/// is one: it is no Unicode scalar value. A byte above 0x7F that a pattern matches as a raw byte,
/// such as a Rust `(?-u:\xFF)`, is another.
@SuppressWarnings("ImmutableEnumChecker")
enum AtomCanonicalization
{
    /// RE2's simple case folding over UTF-8: each code point becomes its simple fold. Rust patterns
    /// fold with it too, in both the crate's string and byte modes.
    RE2_UTF8(CaseFolding.RE2),
    /// Java's case classes over UTF-8: each code point becomes
    /// `toLowerCase(toUpperCase(codePoint))`, the fold its whole case class shares. Java's
    /// `(?iu)fix` has the one atom `fix`, where [#RE2_UTF8], which keeps dotted capital I and
    /// dotless small i apart from i, would give three.
    JAVA_UTF8(CaseFolding.JAVA),
    /// RE2's Latin-1 rule: each byte is one character, and ASCII letters become lowercase.
    RE2_LATIN1(null);

    /// The case folding of a UTF-8 rule, or null for the Latin-1 rule. A folding is shared and
    /// immutable once built; it builds its tables on first use.
    private final CaseFolding caseFolding;

    AtomCanonicalization(CaseFolding caseFolding)
    {
        this.caseFolding = caseFolding;
    }

    /// Returns whether this rule reads atoms and text as UTF-8, rather than one byte per character.
    boolean readsUtf8()
    {
        return caseFolding != null;
    }

    /// Throws [IllegalStateException] when `atom` is not valid UTF-8 under a UTF-8 rule. The atom
    /// search cannot compile such an atom: a UTF-8 set reads its atoms as whole code points. A rule
    /// builds every atom from whole code points, and [Prefilter] gives no atom to a rune that is no
    /// character of the text, so this holds unless one of them breaks.
    void checkAtom(Slice atom)
    {
        if (caseFolding != null && Utf8.firstInvalidOffset(atom) >= 0) {
            throw new IllegalStateException("prefilter atom is not valid UTF-8: " + HexFormat.of().formatHex(atom.getBytes()));
        }
    }

    /// Returns the options of an atom search over this rule's atoms, a set of quoted atoms matched
    /// literally: a Latin-1 set reads each byte as one character, and a UTF-8 atom holds only whole
    /// code points, which a UTF-8 set reads as their bytes.
    Re2.Options atomSearchOptions()
    {
        return caseFolding == null ? Re2.Options.latin1() : Re2.Options.defaults();
    }

    /// Returns a canonical copy of `text` suitable for literal searches for this rule's atoms.
    ///
    /// UTF-8 text replaces each valid Unicode code point with its simple fold under this rule's
    /// case folding. Invalid UTF-8 bytes are preserved. Latin-1 text lowercases ASCII letters and
    /// preserves every other byte.
    Slice canonicalizeText(Slice text)
    {
        requireNonNull(text, "text is null");
        DynamicSliceOutput output = new DynamicSliceOutput(text.length());
        byte[] bytes = text.byteArray();
        int index = text.byteArrayOffset();
        int end = index + text.length();

        if (caseFolding == null) {
            for (; index < end; index++) {
                output.writeByte(canonicalizeLatin1Byte(bytes[index] & 0xFF));
            }
            return output.slice();
        }

        // ASCII folds to ASCII, so an ASCII byte is replaced without decoding. Any other byte that
        // decodes alone is invalid and preserved; every longer decode is a valid scalar value, which
        // indexes the table directly.
        byte[] asciiSimpleFolds = caseFolding.asciiSimpleFolds();
        CodePointTable simpleFolds = caseFolding.simpleFoldTable();
        while (index < end) {
            byte value = bytes[index];
            if (value >= 0) {
                output.writeByte(asciiSimpleFolds[value]);
                index++;
                continue;
            }
            long decoded = Utf8.decode(bytes, index, end);
            int width = Utf8.decodedWidth(decoded);
            if (width == 1) {
                output.writeByte(value);
            }
            else {
                Utf8.encode(output, simpleFolds.get(Utf8.decodedCodePoint(decoded)));
            }
            index += width;
        }
        return output.slice();
    }

    /// Returns the canonical atom bytes of `runes`, a pattern's literal string.
    Slice atom(int[] runes)
    {
        if (caseFolding == null) {
            byte[] bytes = new byte[runes.length];
            for (int runeIndex = 0; runeIndex < runes.length; runeIndex++) {
                bytes[runeIndex] = (byte) canonicalizeLatin1Byte(runes[runeIndex]);
            }
            return Slices.wrappedBuffer(bytes);
        }
        // Atoms apply only the simple fold; multi-character folds are not canonicalized.
        int length = 0;
        for (int rune : runes) {
            length += Utf8.encodedLength(canonicalizeCodePoint(rune));
        }
        byte[] bytes = new byte[length];
        int offset = 0;
        for (int rune : runes) {
            offset = Utf8.encode(bytes, offset, canonicalizeCodePoint(rune));
        }
        return Slices.wrappedBuffer(bytes);
    }

    /// Returns the simple fold of `codePoint` under this UTF-8 rule's case folding.
    ///
    /// @throws IllegalArgumentException if `codePoint` is a surrogate or outside the Unicode range,
    ///         neither of which has a fold
    int canonicalizeCodePoint(int codePoint)
    {
        if (!Character.isValidCodePoint(codePoint) ||
                (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
            throw new IllegalArgumentException("invalid Unicode code point: " + codePoint);
        }
        return caseFolding.simpleFold(codePoint);
    }

    /// Canonicalizes one unsigned Latin-1 byte using the rule used to construct [#RE2_LATIN1]
    /// atoms.
    static int canonicalizeLatin1Byte(int value)
    {
        if (value < 0 || value > 0xFF) {
            throw new IllegalArgumentException("not an unsigned byte: " + value);
        }
        if (value >= 'A' && value <= 'Z') {
            return value + ('a' - 'A');
        }
        return value;
    }
}
