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
/// A UTF-8 rule maps each code point, in atoms and text alike, to its fold under the case folding
/// of the patterns' language: its simple fold, or under [#TRINO_FULL_UTF8], its full fold. An RE2,
/// Java, or Rust parse spells out a case-insensitive character as a class of the members of its
/// case class, each of which gives its own atom, except an ASCII letter, whose case-folded literal
/// matches the letter in either case and no other code point. For those parses, any rule that maps
/// atoms and text one code point at a time, and folds ASCII letters, is therefore sound: each code
/// point a pattern matches canonicalizes as one of its atoms does. Folding with the language's own
/// case classes maps a whole class to one code point, so the class gives one atom. A Trino parse
/// keeps a case-insensitive literal whole, and [#TRINO_FULL_UTF8] explains why its rule is sound.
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
    /// Trino's full case folding over UTF-8: each code point becomes its multi-code-point full fold
    /// when it has one, such as `ss` for `ß`, and otherwise its simple fold. A Trino
    /// case-insensitive literal matches text whose full fold equals its own, so `(?i)strasse`
    /// matches `straße`, but simple folding would leave the atom `strasse` absent from the folded
    /// text `straße`.
    ///
    /// The rule is sound because the full fold maps each code point on its own, so the fold of a
    /// concatenation is the concatenation of the folds. A case-insensitive literal matches text
    /// whose characters each lie in the simple case class of one code point of the literal's fold,
    /// or are the source of a multi-character fold that spells out a run of it; the full fold is
    /// the same for every member of a simple case class and maps its own result to itself, so such
    /// text folds to the literal's fold. Every other piece of a pattern, a case-sensitive literal
    /// or a member of a class, matches only itself. So when a pattern matches text, the fold of the
    /// text is the concatenation of the folds of what each piece matched, and the folded text holds
    /// the atoms the matching branch requires, each the fold of what its piece matched, so it
    /// passes the pattern's prefilter. A case-sensitive literal gives the fold as its atom, as the
    /// text does, so `ß` gives the atom `ss`.
    TRINO_FULL_UTF8(CaseFolding.TRINO),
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
    /// UTF-8 text replaces each valid Unicode code point with its fold under this rule's case
    /// folding, which under [#TRINO_FULL_UTF8] can be several code points. Invalid UTF-8 bytes are
    /// preserved. Latin-1 text lowercases ASCII letters and preserves every other byte.
    Slice canonicalizeText(Slice text)
    {
        requireNonNull(text, "text is null");
        byte[] bytes = text.byteArray();
        int start = text.byteArrayOffset();
        int length = text.length();

        // Latin-1 text folds one byte to one byte, so it folds into an array of the text's length.
        if (caseFolding == null) {
            byte[] folded = new byte[length];
            for (int position = 0; position < length; position++) {
                folded[position] = (byte) canonicalizeLatin1Byte(bytes[start + position] & 0xFF);
            }
            return Slices.wrappedBuffer(folded);
        }

        // ASCII folds to ASCII, and no ASCII code point has a multi-character fold, so an ASCII
        // byte is replaced without decoding. The text is scanned first, so text that is not all
        // ASCII allocates only the output below.
        byte[] asciiSimpleFolds = caseFolding.asciiSimpleFolds();
        int asciiLength = 0;
        while (asciiLength < length && bytes[start + asciiLength] >= 0) {
            asciiLength++;
        }
        if (asciiLength == length) {
            byte[] folded = new byte[length];
            for (int position = 0; position < length; position++) {
                folded[position] = asciiSimpleFolds[bytes[start + position]];
            }
            return Slices.wrappedBuffer(folded);
        }

        // From the first byte that is not ASCII, a fold can change the length. A non-ASCII byte that
        // decodes alone is invalid and preserved; every longer decode is a valid scalar value,
        // which looks up its multi-character fold, under a rule that has them, or indexes the
        // simple-fold table directly.
        DynamicSliceOutput output = new DynamicSliceOutput(length);
        for (int position = 0; position < asciiLength; position++) {
            output.writeByte(asciiSimpleFolds[bytes[start + position]]);
        }
        CodePointTable simpleFolds = caseFolding.simpleFoldTable();
        int index = start + asciiLength;
        int end = start + length;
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
                int codePoint = Utf8.decodedCodePoint(decoded);
                int[] multiCharacterFold = caseFolding.multiCharacterFold(codePoint);
                if (multiCharacterFold == null) {
                    Utf8.encode(output, simpleFolds.get(codePoint));
                }
                else {
                    for (int foldedCodePoint : multiCharacterFold) {
                        Utf8.encode(output, foldedCodePoint);
                    }
                }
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
        // Each rune folds as a code point of the text does, to one code point or, under a rule with
        // multi-character folds, to several.
        int length = 0;
        for (int rune : runes) {
            int[] multiCharacterFold = caseFolding.multiCharacterFold(rune);
            if (multiCharacterFold == null) {
                length += Utf8.encodedLength(canonicalizeCodePoint(rune));
            }
            else {
                for (int foldedCodePoint : multiCharacterFold) {
                    length += Utf8.encodedLength(foldedCodePoint);
                }
            }
        }
        byte[] bytes = new byte[length];
        int offset = 0;
        for (int rune : runes) {
            int[] multiCharacterFold = caseFolding.multiCharacterFold(rune);
            if (multiCharacterFold == null) {
                offset = Utf8.encode(bytes, offset, canonicalizeCodePoint(rune));
            }
            else {
                for (int foldedCodePoint : multiCharacterFold) {
                    offset = Utf8.encode(bytes, offset, foldedCodePoint);
                }
            }
        }
        return Slices.wrappedBuffer(bytes);
    }

    /// Returns the simple fold of `codePoint` under this UTF-8 rule's case folding. Under
    /// [#TRINO_FULL_UTF8], [#atom(int\[\])] and [#canonicalizeText(Slice)] fold a code point with a
    /// multi-character fold to that fold instead.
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
