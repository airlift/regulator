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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static io.airlift.regulator.CharClass.RUNEMAX;
import static java.util.Objects.requireNonNull;

/// Builds Unicode property classes from the pinned [UnicodeDatabase] and caches them as
/// immutable range sets. These are the Unicode lookups every language shares; each language
/// resolves its own property names to them. RE2 reads the raw property values of the database
/// by default, and with `Re2.Options.setExtendedUnicodeProperties` resolves its names as Rust
/// does. [JavaUnicodeProperties] resolves the Java property names, [TrinoUnicodeProperties]
/// resolves the Trino property names other than the POSIX names, which [TrinoRegexpParser]
/// resolves itself, and [RustUnicodeProperties] resolves the Rust names to the raw values of
/// the database's binary properties, Age, Script_Extensions, and break properties. Java and
/// Trino share the blocks and the Unknown script built here.
final class UnicodeGroups
{
    private static final ConcurrentHashMap<String, CharClass> CACHE = new ConcurrentHashMap<>();

    private UnicodeGroups() {}

    /// Returns the class of every code point.
    static CharClass any()
    {
        return cached("any", () -> codePoints(0, RUNEMAX));
    }

    /// Returns the General_Category values that UnicodeData.txt assigns, in ascending order.
    private static List<String> generalCategoryValues()
    {
        return UnicodeDatabase.generalCategories().names();
    }

    /// Returns the code points that UnicodeData.txt assigns any of the given General_Category
    /// values, or null if one of them is not a value it assigns.
    static CharClass generalCategories(List<String> values)
    {
        return propertyValues("gc", UnicodeDatabase.generalCategories(), values);
    }

    /// Returns the code points of every General_Category value whose name starts with the given
    /// letter, such as L for Lu, Ll, Lt, Lm, and Lo, or null if no value does.
    static CharClass majorClass(char letter)
    {
        List<String> values = generalCategoryValues().stream()
                .filter(value -> value.charAt(0) == letter)
                .toList();
        return values.isEmpty() ? null : generalCategories(values);
    }

    /// Returns the code points of the General_Category value or grouping with the given UAX #44
    /// short or long name, such as Lu or Uppercase_Letter, or null if no value or grouping has
    /// that name. Unassigned, Cn, holds every code point that UnicodeData.txt does not assign, and
    /// the groupings, such as L for Lu, Ll, Lt, Lm, and Lo, and LC for Lu, Ll, and Lt, hold their
    /// values' code points; Other, C, includes Cn.
    static CharClass generalCategory(String name)
    {
        return switch (name) {
            case "Cn", "Unassigned" -> unassigned();
            case "Lu", "Uppercase_Letter" -> categories("Lu");
            case "Ll", "Lowercase_Letter" -> categories("Ll");
            case "Lt", "Titlecase_Letter" -> categories("Lt");
            case "Lm", "Modifier_Letter" -> categories("Lm");
            case "Lo", "Other_Letter" -> categories("Lo");
            case "Mn", "Nonspacing_Mark" -> categories("Mn");
            case "Me", "Enclosing_Mark" -> categories("Me");
            case "Mc", "Spacing_Mark" -> categories("Mc");
            case "Nd", "Decimal_Number" -> categories("Nd");
            case "Nl", "Letter_Number" -> categories("Nl");
            case "No", "Other_Number" -> categories("No");
            case "Zs", "Space_Separator" -> categories("Zs");
            case "Zl", "Line_Separator" -> categories("Zl");
            case "Zp", "Paragraph_Separator" -> categories("Zp");
            case "Cc", "Control" -> categories("Cc");
            case "Cf", "Format" -> categories("Cf");
            case "Co", "Private_Use" -> categories("Co");
            case "Cs", "Surrogate" -> categories("Cs");
            case "Pd", "Dash_Punctuation" -> categories("Pd");
            case "Ps", "Open_Punctuation" -> categories("Ps");
            case "Pe", "Close_Punctuation" -> categories("Pe");
            case "Pc", "Connector_Punctuation" -> categories("Pc");
            case "Po", "Other_Punctuation" -> categories("Po");
            case "Sm", "Math_Symbol" -> categories("Sm");
            case "Sc", "Currency_Symbol" -> categories("Sc");
            case "Sk", "Modifier_Symbol" -> categories("Sk");
            case "So", "Other_Symbol" -> categories("So");
            case "Pi", "Initial_Punctuation" -> categories("Pi");
            case "Pf", "Final_Punctuation" -> categories("Pf");
            case "L", "Letter" -> majorClass('L');
            case "LC", "Cased_Letter" -> categories("Ll", "Lt", "Lu");
            case "M", "Mark" -> majorClass('M');
            case "N", "Number" -> majorClass('N');
            case "Z", "Separator" -> majorClass('Z');
            case "C", "Other" -> cached("gc:Cc|Cf|Cn|Co|Cs", () -> union(majorClass('C'), unassigned()));
            case "P", "Punctuation" -> majorClass('P');
            case "S", "Symbol" -> majorClass('S');
            default -> null;
        };
    }

    /// Returns the code points that UnicodeData.txt assigns any General_Category value.
    static CharClass assigned()
    {
        return requireNonNull(generalCategories(generalCategoryValues()), "missing General_Category value");
    }

    /// Returns the code points that Scripts.txt assigns the script with the given long name, such as
    /// Old_Italic, or null if it assigns no such script.
    static CharClass script(String longName)
    {
        return propertyValue("sc", UnicodeDatabase.scripts(), longName);
    }

    /// Returns the code points that Scripts.txt assigns no script, the Unknown script of Java and
    /// Trino patterns. Scripts.txt does not name Unknown, so [#script] returns null for it, as
    /// Rust patterns require.
    static CharClass unknownScript()
    {
        return cached("sc:Unknown", () -> {
            CharClassBuilder builder = new CharClassBuilder();
            for (String script : UnicodeDatabase.scripts().names()) {
                addRanges(builder, UnicodeDatabase.scripts().ranges(script));
            }
            builder.negate();
            return builder.toCharClass();
        });
    }

    /// Returns the code points that Blocks.txt assigns the block with the given name, such as
    /// Basic Latin, or null if it assigns no such block.
    static CharClass block(String name)
    {
        return propertyValue("blk", UnicodeDatabase.blocks(), name);
    }

    /// Returns the code points that the database gives the binary property with the given name,
    /// such as Hex_Digit or Other_Alphabetic, or null if it holds no such property.
    static CharClass binaryPropertyValue(String property)
    {
        return propertyValue("binary", UnicodeDatabase.binaryProperties(), property);
    }

    /// Returns the code points that DerivedAge.txt assigns any of the given Age values, versions
    /// such as 1.1, or null if one of them is not a value it assigns.
    private static CharClass ages(List<String> values)
    {
        return propertyValues("age", UnicodeDatabase.ages(), values);
    }

    /// Returns the code points that DerivedAge.txt assigns the given Age value, a version such as
    /// 6.0, or an earlier one, or null if it assigns no such value. This is the cumulative Age of
    /// Rust and Trino patterns.
    static CharClass agesThrough(String version)
    {
        if (UnicodeDatabase.ages().ranges(version) == null) {
            return null;
        }
        int key = versionKey(version);
        List<String> ages = new ArrayList<>();
        for (String age : UnicodeDatabase.ages().names()) {
            if (versionKey(age) <= key) {
                ages.add(age);
            }
        }
        return ages(ages);
    }

    // Orders Age values, which are a major and a minor version, such as 15.1.
    private static int versionKey(String version)
    {
        int dot = version.indexOf('.');
        return Integer.parseInt(version.substring(0, dot)) * 1000 + Integer.parseInt(version.substring(dot + 1));
    }

    /// Returns the code points whose Script_Extensions include the script with the given long name,
    /// such as Arabic, or null if neither ScriptExtensions.txt nor Scripts.txt names the script. Use
    /// a code point's explicit Script_Extensions list when present; otherwise use its Script value.
    static CharClass scriptExtension(String longName)
    {
        String shortName = ScriptShortNames.BY_LONG_NAME.get(longName);
        int[] listed = shortName == null ? null : UnicodeDatabase.scriptExtensions().ranges(shortName);
        CharClass script = script(longName);
        if (listed == null && script == null) {
            return null;
        }
        return cached("scx:" + longName, () -> union(
                codePoints(listed == null ? new int[0] : listed),
                script == null ? codePoints() : difference(script, scriptExtensionCodePoints())));
    }

    /// Returns the code points with the given Grapheme_Cluster_Break value, a long name such as
    /// Regional_Indicator, or null if GraphemeBreakProperty.txt assigns no such value.
    static CharClass graphemeClusterBreak(String value)
    {
        return propertyValue("gcb", UnicodeDatabase.graphemeClusterBreaks(), value);
    }

    /// Returns the code points with the given Word_Break value, a long name such as ALetter, or
    /// null if WordBreakProperty.txt assigns no such value.
    static CharClass wordBreak(String value)
    {
        return propertyValue("wb", UnicodeDatabase.wordBreaks(), value);
    }

    /// Returns the code points with the given Sentence_Break value, a long name such as ATerm, or
    /// null if SentenceBreakProperty.txt assigns no such value.
    static CharClass sentenceBreak(String value)
    {
        return propertyValue("sb", UnicodeDatabase.sentenceBreaks(), value);
    }

    /// Returns the word characters of UTS #18 (Unicode Regular Expressions, Annex C): Alphabetic,
    /// marks, Decimal_Number, Connector_Punctuation, and Join_Control. This is the class of Java's
    /// `\p{IsWord}`.
    static CharClass word()
    {
        return cached("java:Word", () -> union(
                alphabetic(),
                categories("Mc", "Me", "Mn", "Nd", "Pc"),
                binary("Join_Control")));
    }

    /// Returns the Alphabetic code points by the formula of `Character.isAlphabetic`: Lu, Ll,
    /// Lt, Lm, Lo, Nl, or Other_Alphabetic. Java patterns must give the JDK's results, so this keeps
    /// the JDK's formula rather than reading the database's Alphabetic. Rust's `\w` and word
    /// boundaries, and Trino's word boundaries, build their word characters from this set because
    /// it equals the database's Alphabetic; recheck that when moving to a new Unicode version.
    static CharClass alphabetic()
    {
        return cached("java:Alphabetic", () -> union(majorClass('L'), categories("Nl"), binary("Other_Alphabetic")));
    }

    /// Returns the code points that the database gives the binary property with the given name,
    /// which it must hold, such as Hex_Digit.
    static CharClass binary(String property)
    {
        int[] ranges = requireNonNull(UnicodeDatabase.binaryProperties().ranges(property), () -> "missing binary property " + property);
        return cached("binary:" + property, () -> codePoints(ranges));
    }

    private static CharClass categories(String... values)
    {
        return requireNonNull(generalCategories(List.of(values)), "missing General_Category value");
    }

    private static CharClass unassigned()
    {
        return cached("gc:Cn", () -> {
            CharClassBuilder builder = builder(assigned());
            builder.negate();
            return builder.toCharClass();
        });
    }

    private static CharClass propertyValue(String property, UnicodeDatabase.PropertyValues values, String value)
    {
        int[] ranges = values.ranges(value);
        if (ranges == null) {
            return null;
        }
        return cached(property + ":" + value, () -> codePoints(ranges));
    }

    private static CharClass propertyValues(String property, UnicodeDatabase.PropertyValues values, List<String> names)
    {
        for (String name : names) {
            if (values.ranges(name) == null) {
                return null;
            }
        }
        return cached(property + ":" + String.join("|", names), () -> {
            CharClassBuilder builder = new CharClassBuilder();
            for (String name : names) {
                addRanges(builder, values.ranges(name));
            }
            return builder.toCharClass();
        });
    }

    // The code points ScriptExtensions.txt lists, with any script.
    private static CharClass scriptExtensionCodePoints()
    {
        return cached("scx-listed", () -> {
            CharClassBuilder builder = new CharClassBuilder();
            UnicodeDatabase.PropertyValues extensions = UnicodeDatabase.scriptExtensions();
            for (String script : extensions.names()) {
                addRanges(builder, extensions.ranges(script));
            }
            return builder.toCharClass();
        });
    }

    /// Returns the class cached under `identity`, building it with `supplier` if none
    /// is, so each class is built once however it is named.
    static CharClass cached(String identity, Supplier<CharClass> supplier)
    {
        // Not computeIfAbsent: a class built from other classes looks them up in the cache.
        CharClass characterClass = CACHE.get(identity);
        if (characterClass != null) {
            return characterClass;
        }
        characterClass = supplier.get();
        CharClass previous = CACHE.putIfAbsent(identity, characterClass);
        return previous != null ? previous : characterClass;
    }

    /// Removes from `ranges`, an identity set, every range object a cached class holds. The
    /// cache holds those ranges for every pattern, and a parser that copies a cached class into a
    /// pattern's class shares them, so a size estimate does not count them as the pattern's. It
    /// reads the cache without a lock or a copy, and stops once `ranges` is empty; a class cached
    /// meanwhile is simply not counted as shared.
    static void removeCachedRanges(Set<RuneRange> ranges)
    {
        for (CharClass cached : CACHE.values()) {
            for (int index = 0; index < cached.rangeCount() && !ranges.isEmpty(); index++) {
                ranges.remove(cached.range(index));
            }
            if (ranges.isEmpty()) {
                return;
            }
        }
    }

    static CharClass union(CharClass... classes)
    {
        CharClassBuilder builder = new CharClassBuilder();
        for (CharClass characterClass : classes) {
            builder.addCharClass(builder(characterClass));
        }
        return builder.toCharClass();
    }

    static CharClass difference(CharClass characterClass, CharClass excluded)
    {
        CharClassBuilder builder = builder(characterClass);
        CharClassBuilder retained = builder(excluded);
        retained.negate();
        builder.retainAll(retained);
        return builder.toCharClass();
    }

    static CharClassBuilder builder(CharClass characterClass)
    {
        CharClassBuilder builder = new CharClassBuilder();
        for (RuneRange range : characterClass.rangeView()) {
            builder.addRange(range.low(), range.high());
        }
        return builder;
    }

    // Builds a class from pairs of first and last code point.
    static CharClass codePoints(int... ranges)
    {
        CharClassBuilder builder = new CharClassBuilder();
        addRanges(builder, ranges);
        return builder.toCharClass();
    }

    static void addRanges(CharClassBuilder builder, int[] ranges)
    {
        for (int index = 0; index < ranges.length; index += 2) {
            builder.addRange(ranges[index], ranges[index + 1]);
        }
    }

    /// Builds the table that Java, Trino, and Rust word boundaries read, if no boundary has yet, so
    /// that compiling a pattern with such a boundary, not its first match, reads the database.
    static void initializeWordFlags()
    {
        requireNonNull(WordFlags.FLAGS, "word flags are null");
    }

    /// Returns whether `codePoint`, from 0 through `RUNEMAX`, is a word character of
    /// `java.util.regex` with `UNICODE_CHARACTER_CLASS`, the class of
    /// `\p{IsWord}`, which Java's and Rust's Unicode word boundaries read.
    static boolean isWord(int codePoint)
    {
        return (WordFlags.FLAGS.get(codePoint) & WordFlags.JAVA_WORD) != 0;
    }

    /// Returns whether `codePoint`, from 0 through `RUNEMAX`, is a word character of
    /// Trino's word boundaries.
    static boolean isTrinoWord(int codePoint)
    {
        return (WordFlags.FLAGS.get(codePoint) & WordFlags.TRINO_WORD) != 0;
    }

    /// Returns whether `codePoint`, from 0 through `RUNEMAX`, is a nonspacing mark,
    /// `Mn`, which Java's word boundaries attach to a preceding letter or digit.
    static boolean isNonspacingMark(int codePoint)
    {
        return (WordFlags.FLAGS.get(codePoint) & WordFlags.NONSPACING_MARK) != 0;
    }

    /// Returns whether `codePoint`, from 0 through `RUNEMAX`, is a letter or decimal
    /// digit, as `Character.isLetterOrDigit` defines it, which can give a nonspacing mark a
    /// base in Java's word boundaries.
    static boolean isLetterOrDigit(int codePoint)
    {
        return (WordFlags.FLAGS.get(codePoint) & WordFlags.LETTER_OR_DIGIT) != 0;
    }

    // The word rules a DFA decides word assertions under, one bit each: Rust's Unicode word
    // characters, Java's \b without and with UNICODE_CHARACTER_CLASS, and Trino's \b.
    static final int RUST_WORD_RULE = 1;
    static final int JAVA_WORD_RULE = 1 << 1;
    static final int JAVA_UNICODE_WORD_RULE = 1 << 2;
    static final int TRINO_WORD_RULE = 1 << 3;
    private static final int WORD_RULE_COUNT = 4;

    // The class of a character under a set of word rules: a word character under every rule, a
    // non-word character under every rule, or one whose side of a boundary the character alone
    // does not settle, because the rules disagree or because Java gives a nonspacing mark the
    // class of a base before it.
    static final int WORD_CHARACTER = 1;
    static final int NON_WORD_CHARACTER = 2;
    static final int CONTEXT_CHARACTER = 3;

    /// Returns the class of `codePoint`, from 0 through `RUNEMAX`, under every rule in
    /// `wordRules`: [#WORD_CHARACTER], [#NON_WORD_CHARACTER], or [#CONTEXT_CHARACTER].
    static int wordCharacterClass(int codePoint, int wordRules)
    {
        int flags = WordFlags.FLAGS.get(codePoint);
        int characterClass = 0;
        for (int rule = 0; rule < WORD_RULE_COUNT; rule++) {
            if ((wordRules & (1 << rule)) != 0) {
                int ruleClass = wordCharacterClass(codePoint, flags, rule);
                if (characterClass != 0 && characterClass != ruleClass) {
                    return CONTEXT_CHARACTER;
                }
                characterClass = ruleClass;
            }
        }
        return characterClass;
    }

    private static int wordCharacterClass(int codePoint, int flags, int rule)
    {
        boolean nonspacingMark = (flags & WordFlags.NONSPACING_MARK) != 0;
        return switch (1 << rule) {
            case RUST_WORD_RULE -> (flags & WordFlags.JAVA_WORD) != 0 ? WORD_CHARACTER : NON_WORD_CHARACTER;
            case JAVA_WORD_RULE -> {
                if (codePoint < 0x80) {
                    yield (flags & WordFlags.JAVA_WORD) != 0 ? WORD_CHARACTER : NON_WORD_CHARACTER;
                }
                yield nonspacingMark ? CONTEXT_CHARACTER : NON_WORD_CHARACTER;
            }
            case JAVA_UNICODE_WORD_RULE -> {
                if ((flags & WordFlags.JAVA_WORD) != 0) {
                    yield WORD_CHARACTER;
                }
                yield nonspacingMark ? CONTEXT_CHARACTER : NON_WORD_CHARACTER;
            }
            case TRINO_WORD_RULE -> (flags & WordFlags.TRINO_WORD) != 0 ? WORD_CHARACTER : NON_WORD_CHARACTER;
            default -> throw new IllegalArgumentException("not a word rule: " + rule);
        };
    }

    /// Returns the class every character that lead byte `lead` starts shares under every rule in
    /// `wordRules`, or 0 when they do not share one, so that the lead alone does not settle the
    /// side of a boundary it is on. The leads E0, ED, F0, and F4, which limit the byte after them,
    /// and bytes that are no lead of a valid character, are always 0.
    static int wordLeadClass(int lead, int wordRules)
    {
        int leadClass = 0;
        for (int rule = 0; rule < WORD_RULE_COUNT; rule++) {
            if ((wordRules & (1 << rule)) != 0) {
                int ruleClass = WordLeads.CLASSES[rule][lead & 0xFF];
                if (ruleClass == 0 || (leadClass != 0 && leadClass != ruleClass)) {
                    return 0;
                }
                leadClass = ruleClass;
            }
        }
        return leadClass;
    }

    // The class every character a lead byte starts shares under each word rule, from one walk over
    // the code points outside ASCII the first time a program with a decoding word assertion
    // computes its byte map.
    private static final class WordLeads
    {
        private static final byte[][] CLASSES = leadClasses();

        private static byte[][] leadClasses()
        {
            // Bit k of a lead's entry records that the lead can start a character of class k.
            byte[][] seen = new byte[WORD_RULE_COUNT][256];
            for (int codePoint = 0x80; codePoint <= RUNEMAX; codePoint++) {
                if (codePoint == 0xD800) {
                    codePoint = 0xDFFF;
                    continue;
                }
                int lead;
                if (codePoint < 0x800) {
                    lead = 0xC0 | (codePoint >>> 6);
                }
                else if (codePoint < 0x10000) {
                    lead = 0xE0 | (codePoint >>> 12);
                }
                else {
                    lead = 0xF0 | (codePoint >>> 18);
                }
                int flags = WordFlags.FLAGS.get(codePoint);
                for (int rule = 0; rule < WORD_RULE_COUNT; rule++) {
                    seen[rule][lead] |= (byte) (1 << wordCharacterClass(codePoint, flags, rule));
                }
            }
            byte[][] classes = new byte[WORD_RULE_COUNT][256];
            for (int rule = 0; rule < WORD_RULE_COUNT; rule++) {
                for (int lead = 0xC2; lead <= 0xF4; lead++) {
                    if (lead == 0xE0 || lead == 0xED || lead == 0xF0 || lead == 0xF4) {
                        continue;
                    }
                    if (seen[rule][lead] == 1 << WORD_CHARACTER) {
                        classes[rule][lead] = WORD_CHARACTER;
                    }
                    else if (seen[rule][lead] == 1 << NON_WORD_CHARACTER) {
                        classes[rule][lead] = NON_WORD_CHARACTER;
                    }
                }
            }
            return classes;
        }
    }

    // The classes that match-time word boundaries read for each input code point, as the flags of
    // one table, built when the first pattern with such a boundary compiles rather than by each
    // pattern.
    private static final class WordFlags
    {
        private static final int JAVA_WORD = 1;
        private static final int TRINO_WORD = 1 << 1;
        private static final int NONSPACING_MARK = 1 << 2;
        private static final int LETTER_OR_DIGIT = 1 << 3;

        private static final CodePointFlags FLAGS = new CodePointFlags(List.of(
                word(),
                // Trino's word characters are Java's without Join_Control, plus six superscript and
                // fraction numbers that Joni's Java syntax includes.
                union(alphabetic(), categories("Mc", "Me", "Mn", "Nd", "Pc"), codePoints(0xB2, 0xB3, 0xB9, 0xB9, 0xBC, 0xBE)),
                categories("Mn"),
                // Character.isLetterOrDigit: Lu, Ll, Lt, Lm, Lo, or Nd.
                categories("Ll", "Lm", "Lo", "Lt", "Lu", "Nd")));
    }

    // The short name of each script by its long name; ScriptExtensions.txt lists scripts by short
    // name.
    private static final class ScriptShortNames
    {
        private static final Map<String, String> BY_LONG_NAME;

        static {
            Map<String, String> byLongName = new HashMap<>();
            UnicodeDatabase.scriptShortNames().forEach((shortName, longName) -> byLongName.put(longName, shortName));
            BY_LONG_NAME = Map.copyOf(byLongName);
        }
    }
}
