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

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

/// The result of a uap-core parse, written into storage that every parse of one thread reuses, as
/// every engine of the application rows writes its results: the winning rule, and for each result
/// field either a constant its [Fields] prepared when the parser was built or the field's text
/// copied from the match into the field's own buffer. Once the buffers have grown, writing a parse
/// here allocates nothing.
///
/// `T` is the text an engine reads, and a field's buffer holds the code units the engine's groups
/// are in: [Utf8] the bytes of a [Slice], and [Utf16] the chars of a [String], so no group is
/// decoded or encoded in a parse. The Joni comparator stores its parses here too.
public abstract sealed class TestingUapCoreResult<T>
        permits TestingUapCoreResult.Utf8, TestingUapCoreResult.Utf16
{
    /// The highest group a field reads: a replacement names `$1` to `$9`, and a field without one
    /// reads a group up to the fifth.
    public static final int MAX_GROUP = 9;

    private static final int NO_MATCH_RULE_ID = -1;
    private static final String NO_MATCH_FAMILY = "Other";
    private static final HexFormat HEX = HexFormat.of();

    private final Fields fields;
    private final int[] starts = new int[MAX_GROUP + 1];
    private final int[] ends = new int[MAX_GROUP + 1];
    private final Constant[] constants;
    final int[] lengths;
    private int ruleId = NO_MATCH_RULE_ID;

    private TestingUapCoreResult(Fields fields, boolean utf8)
    {
        this.fields = requireNonNull(fields, "fields is null");
        if (fields.utf8 != utf8) {
            throw new IllegalArgumentException("fields are prepared for the other text type");
        }
        constants = new Constant[fields.fieldCount];
        lengths = new int[fields.fieldCount];
    }

    /// Records where group `group`, from `1` to [#MAX_GROUP], starts and ends in the text, in code
    /// units, both `-1` when it did not participate, for the next [#match].
    public final void group(int group, int start, int end)
    {
        starts[group] = start;
        ends[group] = end;
    }

    /// Writes the parse of a match of rule `ruleId` over `text`, whose pattern has `groupCount`
    /// capturing groups, each up to [#MAX_GROUP] recorded with [#group]. Field `i` is the rule's
    /// replacement for it, with each `$1` to `$9` replaced by that group's text, or else the text of
    /// group `i + 1`. A field whose text is empty is absent.
    public final void match(int ruleId, int groupCount, T text)
    {
        this.ruleId = ruleId;
        for (int field = 0; field < lengths.length; field++) {
            lengths[field] = 0;
            Constant constant = fields.constants[ruleId][field];
            constants[field] = constant;
            if (constant != null) {
                continue;
            }
            for (int unit : fields.templates[ruleId][field]) {
                if (unit >= 0) {
                    append(field, unit);
                }
                else if (-unit <= groupCount && starts[-unit] >= 0) {
                    copy(field, text, starts[-unit], ends[-unit]);
                }
            }
        }
    }

    /// Writes the parse of a text no rule matches: rule ID `-1`, the family `Other`, and every
    /// other field absent.
    public final void noMatch()
    {
        ruleId = NO_MATCH_RULE_ID;
        Arrays.fill(constants, null);
        Arrays.fill(lengths, 0);
        constants[0] = fields.noMatchFamily;
    }

    /// Folds the parse into a pass's checksum as `checksum * 31 + value` for the rule ID and then
    /// each field: a constant's hash, prepared when the parser was built, a copied field's hash
    /// computed over its buffer, or `0` when absent. A hash is `hash * 31 + unit` over the field's
    /// code units, so a field's hash depends on its text alone.
    public final long fold(long checksum)
    {
        checksum = checksum * 31 + ruleId;
        for (int field = 0; field < lengths.length; field++) {
            Constant constant = constants[field];
            checksum = checksum * 31 + (constant != null ? constant.hash() : lengths[field] == 0 ? 0 : hash(field));
        }
        return checksum;
    }

    /// The winning rule's ID, or `-1`.
    final int ruleId()
    {
        return ruleId;
    }

    /// The number of result fields of the section.
    final int fieldCount()
    {
        return lengths.length;
    }

    /// Returns result field `field`'s text, or `null` when absent.
    final String field(int field)
    {
        Constant constant = constants[field];
        if (constant != null) {
            return constant.text();
        }
        return lengths[field] == 0 ? null : text(field);
    }

    /// Returns the parse's canonical line: the winning rule ID, or `-1`, then each result field in
    /// result order, tab-separated, a present field as the lowercase hex of its UTF-8 bytes and an
    /// absent one as `-`. A present field is never empty, so its hex is never empty.
    public final String canonicalLine()
    {
        StringBuilder line = new StringBuilder().append(ruleId);
        for (int field = 0; field < lengths.length; field++) {
            Constant constant = constants[field];
            line.append('\t');
            if (constant != null) {
                line.append(HEX.formatHex(constant.text().getBytes(UTF_8)));
            }
            else if (lengths[field] == 0) {
                line.append('-');
            }
            else {
                line.append(utf8Hex(field));
            }
        }
        return line.toString();
    }

    abstract void append(int field, int unit);

    abstract void copy(int field, T text, int start, int end);

    abstract int hash(int field);

    abstract String text(int field);

    /// The lowercase hex of a copied field's text as UTF-8.
    abstract String utf8Hex(int field);

    /// A field whose replacement names no group: its text and the hash of its code units.
    private record Constant(String text, int hash) {}

    /// How each rule of a section fills each result field, prepared from the rules' replacements
    /// when the section's parser is built: a non-empty replacement that names no group is a
    /// constant, with its hash; any other field is a template of the code units it appends, a
    /// literal unit as itself and a group `n` as `-n`. Field `i` without a replacement is the
    /// template of group `i + 1`, and an empty replacement the empty template, always absent.
    public static final class Fields
    {
        private final boolean utf8;
        private final int fieldCount;
        private final Constant noMatchFamily;
        private final Constant[][] constants;
        private final int[][][] templates;

        /// Prepares the fields of rules whose texts are [Slice]s, from each rule's replacement for
        /// each field, `null` where it has none, in rule order.
        public static Fields utf8(List<List<String>> replacements)
        {
            return new Fields(true, replacements, text -> {
                byte[] bytes = text.getBytes(UTF_8);
                int[] units = new int[bytes.length];
                for (int index = 0; index < bytes.length; index++) {
                    units[index] = bytes[index] & 0xFF;
                }
                return units;
            });
        }

        /// Prepares the fields of rules whose texts are [String]s, as [#utf8(List)] does.
        static Fields utf16(List<List<String>> replacements)
        {
            return new Fields(false, replacements, text -> text.chars().toArray());
        }

        private Fields(boolean utf8, List<List<String>> replacements, Function<String, int[]> codeUnits)
        {
            this.utf8 = utf8;
            fieldCount = replacements.getFirst().size();
            noMatchFamily = constant(NO_MATCH_FAMILY, codeUnits);
            constants = new Constant[replacements.size()][fieldCount];
            templates = new int[replacements.size()][fieldCount][];
            for (int rule = 0; rule < replacements.size(); rule++) {
                List<String> ruleReplacements = replacements.get(rule);
                if (ruleReplacements.size() != fieldCount) {
                    throw new IllegalArgumentException("rule %s has %s replacements, not %s".formatted(rule, ruleReplacements.size(), fieldCount));
                }
                for (int field = 0; field < fieldCount; field++) {
                    String replacement = ruleReplacements.get(field);
                    if (replacement == null) {
                        templates[rule][field] = new int[] {-(field + 1)};
                    }
                    else if (!replacement.isEmpty() && !namesGroup(replacement)) {
                        constants[rule][field] = constant(replacement, codeUnits);
                    }
                    else {
                        templates[rule][field] = template(replacement, codeUnits);
                    }
                }
            }
        }

        private static Constant constant(String text, Function<String, int[]> codeUnits)
        {
            int hash = 0;
            for (int unit : codeUnits.apply(text)) {
                hash = hash * 31 + unit;
            }
            return new Constant(text, hash);
        }

        private static boolean namesGroup(String replacement)
        {
            for (int index = 0; index + 1 < replacement.length(); index++) {
                if (replacement.charAt(index) == '$' && isGroupDigit(replacement.charAt(index + 1))) {
                    return true;
                }
            }
            return false;
        }

        /// Splits a replacement at each `$1` to `$9`; a `$` and a digit are one code unit in either
        /// encoding, so no literal run is split inside a character.
        private static int[] template(String replacement, Function<String, int[]> codeUnits)
        {
            IntStream.Builder template = IntStream.builder();
            int literalStart = 0;
            for (int index = 0; index + 1 < replacement.length(); index++) {
                if (replacement.charAt(index) == '$' && isGroupDigit(replacement.charAt(index + 1))) {
                    for (int unit : codeUnits.apply(replacement.substring(literalStart, index))) {
                        template.add(unit);
                    }
                    template.add(-(replacement.charAt(index + 1) - '0'));
                    index++;
                    literalStart = index + 1;
                }
            }
            for (int unit : codeUnits.apply(replacement.substring(literalStart))) {
                template.add(unit);
            }
            return template.build().toArray();
        }

        private static boolean isGroupDigit(char character)
        {
            return character >= '1' && character <= '9';
        }
    }

    /// Fields copied from the bytes of a [Slice].
    public static final class Utf8
            extends TestingUapCoreResult<Slice>
    {
        private final byte[][] buffers;

        public Utf8(Fields fields)
        {
            super(fields, true);
            buffers = new byte[lengths.length][16];
        }

        @Override
        void append(int field, int unit)
        {
            room(field, 1)[lengths[field]++] = (byte) unit;
        }

        @Override
        void copy(int field, Slice text, int start, int end)
        {
            int length = end - start;
            text.getBytes(start, room(field, length), lengths[field], length);
            lengths[field] += length;
        }

        @Override
        int hash(int field)
        {
            byte[] buffer = buffers[field];
            int hash = 0;
            for (int index = 0; index < lengths[field]; index++) {
                hash = hash * 31 + (buffer[index] & 0xFF);
            }
            return hash;
        }

        @Override
        String text(int field)
        {
            return new String(buffers[field], 0, lengths[field], UTF_8);
        }

        @Override
        String utf8Hex(int field)
        {
            return HEX.formatHex(buffers[field], 0, lengths[field]);
        }

        private byte[] room(int field, int length)
        {
            int needed = lengths[field] + length;
            if (needed > buffers[field].length) {
                buffers[field] = Arrays.copyOf(buffers[field], Math.max(needed, buffers[field].length * 2));
            }
            return buffers[field];
        }
    }

    /// Fields copied from the chars of a [String].
    static final class Utf16
            extends TestingUapCoreResult<String>
    {
        private final char[][] buffers;

        Utf16(Fields fields)
        {
            super(fields, false);
            buffers = new char[lengths.length][16];
        }

        @Override
        void append(int field, int unit)
        {
            room(field, 1)[lengths[field]++] = (char) unit;
        }

        @Override
        void copy(int field, String text, int start, int end)
        {
            text.getChars(start, end, room(field, end - start), lengths[field]);
            lengths[field] += end - start;
        }

        @Override
        int hash(int field)
        {
            char[] buffer = buffers[field];
            int hash = 0;
            for (int index = 0; index < lengths[field]; index++) {
                hash = hash * 31 + buffer[index];
            }
            return hash;
        }

        @Override
        String text(int field)
        {
            return new String(buffers[field], 0, lengths[field]);
        }

        @Override
        String utf8Hex(int field)
        {
            return HEX.formatHex(text(field).getBytes(UTF_8));
        }

        private char[] room(int field, int length)
        {
            int needed = lengths[field] + length;
            if (needed > buffers[field].length) {
                buffers[field] = Arrays.copyOf(buffers[field], Math.max(needed, buffers[field].length * 2));
            }
            return buffers[field];
        }
    }
}
