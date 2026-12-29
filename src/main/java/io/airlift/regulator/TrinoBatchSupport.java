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

import java.util.Objects;

import static java.util.Objects.requireNonNull;

/// The argument checks the batch forms of [TrinoLikePattern] and [TrinoRegexp] share. Each batch
/// form reads a column laid out as Trino's `VariableWidthBlock` stores one and checks it, its
/// selection, and its outputs before its loop reads a row. An output must not share an array with
/// an input that the loop reads after writing that output, or with another output.
final class TrinoBatchSupport
{
    private TrinoBatchSupport() {}

    /// Checks the column arguments every batch form shares and returns how many rows `offsets`
    /// holds from `base`.
    static int batchRowCount(Slice values, int[] offsets, int base)
    {
        requireNonNull(values, "values is null");
        requireNonNull(offsets, "offsets is null");
        Objects.checkIndex(base, offsets.length);
        return offsets.length - base - 1;
    }

    /// Checks a range of rows and the validity bits it covers.
    static void checkBatchRange(long[] valid, int base, int start, int count, int rowCount)
    {
        Objects.checkFromIndexSize(start, count, rowCount);
        if (valid != null && count > 0) {
            Objects.checkIndex((base + start + count - 1) >>> 6, valid.length);
        }
    }

    /// Checks a list of positions; the loop checks each position as it reads it.
    static void checkBatchPositions(int[] positions, int positionsOffset, int count)
    {
        requireNonNull(positions, "positions is null");
        Objects.checkFromIndexSize(positionsOffset, count, positions.length);
    }

    /// Checks the output of `filterBatch`, which may be the positions, whose entries the loop reads
    /// before it writes them.
    static void checkFilterOutput(int count, int[] output, int[] offsets)
    {
        requireNonNull(output, "output is null");
        if (output == offsets) {
            throw new IllegalArgumentException("output and offsets must be different arrays");
        }
        Objects.checkFromIndexSize(0, count, output.length);
    }

    /// Checks the outputs of a boolean projection, `matchesBatch` or `containsBatch`: a bit of each
    /// for each result.
    static void checkMatchesOutput(int count, long[] matches, long[] outputValid, long[] valid)
    {
        requireNonNull(matches, "matches is null");
        if (matches == valid) {
            throw new IllegalArgumentException("matches and valid must be different arrays");
        }
        if (matches == outputValid) {
            throw new IllegalArgumentException("matches and outputValid must be different arrays");
        }
        if (count > 0) {
            Objects.checkIndex((count - 1) >>> 6, matches.length);
        }
        checkOutputValid(count, outputValid, valid);
    }

    /// Checks the validity bits of a projection's results, a bit for each result.
    static void checkOutputValid(int count, long[] outputValid, long[] valid)
    {
        requireNonNull(outputValid, "outputValid is null");
        if (outputValid == valid) {
            throw new IllegalArgumentException("outputValid and valid must be different arrays");
        }
        if (count > 0) {
            Objects.checkIndex((count - 1) >>> 6, outputValid.length);
        }
    }
}
