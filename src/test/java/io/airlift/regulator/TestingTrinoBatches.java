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

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static io.airlift.slice.Slices.wrappedBuffer;
import static org.assertj.core.api.Assertions.assertThat;

/// Columns, selections, and result checks for the batch forms, which read a column laid out as
/// Trino's `VariableWidthBlock` stores one.
final class TestingTrinoBatches
{
    private TestingTrinoBatches() {}

    /// Returns a column of `sources`, each a row or, now and then, split into two rows or
    /// preceded by an empty row, with about one row in five NULL. The base, the bytes before the
    /// values slice and after the last row, the offsets before the base and after the last row,
    /// and the validity bits outside the rows are random.
    static Column column(Random random, List<Slice> sources)
    {
        List<byte[]> rows = new ArrayList<>();
        for (Slice source : sources) {
            byte[] bytes = source.getBytes();
            int choice = random.nextInt(8);
            if (choice == 0) {
                rows.add(new byte[0]);
            }
            if (choice == 1 && bytes.length > 1) {
                int split = 1 + random.nextInt(bytes.length - 1);
                rows.add(Arrays.copyOfRange(bytes, 0, split));
                rows.add(Arrays.copyOfRange(bytes, split, bytes.length));
            }
            else {
                rows.add(bytes);
            }
        }

        int base = 1 + random.nextInt(80);
        int[] offsets = new int[base + rows.size() + 1 + random.nextInt(3)];
        long[] valid = new long[(base + rows.size() + Long.SIZE - 1) / Long.SIZE + random.nextInt(2)];
        for (int index = 0; index < offsets.length; index++) {
            offsets[index] = random.nextInt();
        }
        for (int index = 0; index < valid.length; index++) {
            valid[index] = random.nextLong();
        }
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int lead = 1 + random.nextInt(Long.BYTES);
        for (int index = 0; index < lead; index++) {
            data.write(random.nextInt(256));
        }
        for (int position = 0; position < rows.size(); position++) {
            int row = base + position;
            offsets[row] = data.size() - lead;
            data.writeBytes(rows.get(position));
            if (random.nextInt(5) == 0) {
                valid[row >>> 6] &= ~(1L << row);
            }
            else {
                valid[row >>> 6] |= 1L << row;
            }
        }
        int end = data.size() - lead;
        offsets[base + rows.size()] = end;
        for (int index = random.nextInt(Long.BYTES); index > 0; index--) {
            data.write(random.nextInt(256));
        }
        byte[] bytes = data.toByteArray();
        return new Column(wrappedBuffer(bytes, lead, end + random.nextInt(bytes.length - lead - end + 1)), offsets, valid, base, rows.size());
    }

    /// Returns a random range of rows and a random list of positions, out of order and repeated,
    /// whose count is chosen apart from the length of its array and is now and then 0. The
    /// entries before and after the list are `-1`, which a batch that reads them rejects.
    static List<Selection> selections(Random random, int rowCount)
    {
        int start = random.nextInt(rowCount + 1);
        Selection range = new Selection(null, start, random.nextInt(rowCount - start + 1));
        int positionsOffset = random.nextInt(3);
        int count = random.nextInt(8) == 0 ? 0 : random.nextInt(2 * rowCount);
        int[] positions = new int[positionsOffset + count + random.nextInt(3)];
        Arrays.fill(positions, -1);
        for (int index = 0; index < count; index++) {
            positions[positionsOffset + index] = random.nextInt(rowCount);
        }
        return List.of(range, new Selection(positions, positionsOffset, count));
    }

    /// Requires a filter over `selection` to write the positions of the rows that are not NULL,
    /// counting no row NULL unless `nullable`, and that match, or with `negated` do not match,
    /// in order, for both values of `negated`. It writes them to a separate output and, for a
    /// list, in place, and leaves the entries past them as they were.
    static void assertFilterBatch(String description, Column column, boolean nullable, boolean[] matches, Selection selection, FilterBatch batch)
    {
        int[] rows = selection.rows();
        for (boolean negated : new boolean[] {false, true}) {
            String filter = "%s %s negated=%s nullable=%s".formatted(description, selection.description(), negated, nullable);
            int[] expected = Arrays.stream(rows)
                    .filter(position -> !(nullable && column.isNull(position)) && matches[position] != negated)
                    .toArray();
            int[] output = new int[selection.count() + 2];
            Arrays.fill(output, -2);
            int selected = batch.run(negated, selection, output);
            assertThat(Arrays.copyOf(output, selected)).as(filter).containsExactly(expected);
            assertThat(Arrays.copyOfRange(output, selected, output.length)).as(filter).containsOnly(-2);
            if (selection.positions() != null) {
                int[] inPlace = selection.positions().clone();
                selected = batch.run(negated, new Selection(inPlace, selection.first(), selection.count()), inPlace);
                assertThat(Arrays.copyOf(inPlace, selected)).as("%s in place", filter).containsExactly(expected);
                assertThat(Arrays.copyOfRange(inPlace, selected, inPlace.length)).as("%s in place", filter).containsExactly(Arrays.copyOfRange(selection.positions(), selected, inPlace.length));
            }
        }
    }

    /// Requires a value batch over `selection` to give, for each row, the result in `matches`
    /// for a row that is not NULL, counting no row NULL unless `nullable`, and NULL for one that
    /// is: bit `i` of its matches set for a true result and cleared otherwise, and bit `i` of
    /// its validity set for a result that is not NULL and cleared otherwise. Both outputs start
    /// with random bits, and the batch leaves those past the last result as they were.
    static void assertMatchesBatch(String description, Column column, boolean nullable, boolean[] matches, Selection selection, Random random, MatchesBatch batch)
    {
        String values = "%s %s nullable=%s".formatted(description, selection.description(), nullable);
        int[] rows = selection.rows();
        long[] results = randomBits(random, rows.length);
        long[] resultsValid = randomBits(random, rows.length);
        long[] originalResults = results.clone();
        long[] originalValid = resultsValid.clone();
        boolean anyNull = batch.run(results, resultsValid);
        boolean expectedAnyNull = false;
        for (int index = 0; index < rows.length; index++) {
            boolean isNull = nullable && column.isNull(rows[index]);
            expectedAnyNull |= isNull;
            assertThat(isSet(results, index)).as("%s result %s", values, index).isEqualTo(!isNull && matches[rows[index]]);
            assertThat(isSet(resultsValid, index)).as("%s result %s", values, index).isEqualTo(!isNull);
        }
        assertThat(anyNull).as(values).isEqualTo(expectedAnyNull);
        assertBitsUnchanged(values + " matches", results, originalResults, rows.length);
        assertBitsUnchanged(values + " valid", resultsValid, originalValid, rows.length);
    }

    /// Returns random bits with room for `count` results and a word past them.
    static long[] randomBits(Random random, int count)
    {
        long[] bits = new long[count / Long.SIZE + 2];
        for (int index = 0; index < bits.length; index++) {
            bits[index] = random.nextLong();
        }
        return bits;
    }

    static boolean isSet(long[] bits, int index)
    {
        return (bits[index >>> 6] & (1L << index)) != 0;
    }

    static void assertBitsUnchanged(String description, long[] bits, long[] original, int from)
    {
        for (int index = from; index < bits.length * Long.SIZE; index++) {
            assertThat(isSet(bits, index)).as("%s bit %s", description, index).isEqualTo(isSet(original, index));
        }
    }

    /// A column laid out as Trino's `VariableWidthBlock` stores one: row `p` holds the bytes of
    /// `values` from `offsets[base + p]` to `offsets[base + p + 1]` and is NULL when bit
    /// `base + p` of `valid` is clear.
    record Column(Slice values, int[] offsets, long[] valid, int base, int rowCount)
    {
        Slice row(int position)
        {
            int start = offsets[base + position];
            return values.slice(start, offsets[base + position + 1] - start);
        }

        /// Returns an exact-length copy of the row, which has no neighboring bytes to read.
        Slice rowCopy(int position)
        {
            return wrappedBuffer(row(position).getBytes());
        }

        boolean isNull(int position)
        {
            int row = base + position;
            return (valid[row >>> 6] & (1L << row)) == 0;
        }
    }

    /// The rows of a batch: the range of `count` rows from `first` when `positions` is null, or
    /// else the `count` positions from index `first`.
    record Selection(int[] positions, int first, int count)
    {
        int[] rows()
        {
            return positions == null ? IntStream.range(first, first + count).toArray() : Arrays.copyOfRange(positions, first, first + count);
        }

        String description()
        {
            return positions == null ? "range from " + first : "positions " + Arrays.toString(rows());
        }
    }

    /// A call of a filter batch over `selection` that writes to `output`.
    interface FilterBatch
    {
        int run(boolean negated, Selection selection, int[] output);
    }

    /// A call of a value batch with its outputs.
    interface MatchesBatch
    {
        boolean run(long[] matches, long[] outputValid);
    }
}
