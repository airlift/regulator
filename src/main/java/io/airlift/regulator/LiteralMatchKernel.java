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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

final class LiteralMatchKernel
{
    private static final VarHandle LONG_HANDLE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long LOW_BITS = 0x0101010101010101L;
    private static final long HIGH_BITS = 0x8080808080808080L;

    private LiteralMatchKernel() {}

    static int shortLiteralWidth(int length)
    {
        if (length < 1 || length > 16) {
            throw new IllegalArgumentException("short literal length must be between 1 and 16");
        }
        return Math.min(Integer.highestOneBit(length), Long.BYTES);
    }

    static long readShortLiteralWord(Slice input, int offset, int width)
    {
        return switch (width) {
            case 1 -> input.getByte(offset);
            case 2 -> input.getShort(offset);
            case 4 -> input.getInt(offset);
            case 8 -> input.getLong(offset);
            default -> throw new IllegalArgumentException("unknown literal word width: " + width);
        };
    }

    /// A short literal of 1 to 16 bytes compares as a first and a last word of the width
    /// [#shortLiteralWidth(int)] returns, which overlap for non-power-of-two lengths. Together
    /// they cover every literal byte without reading outside the matched range. This byte-equality
    /// kernel has no regex or LIKE language semantics of its own. [TrinoLikeKernelGenerator] emits
    /// a copy of these comparisons for the short literals of a generated LIKE pattern; keep the
    /// copy in step.
    ///
    /// The reads skip the slice's bounds checks, so the caller must check that `offset` is
    /// non-negative and that `offset + lastOffset + width`, the end of the literal, is at most
    /// `input.length()`. A read outside `input` could silently compare neighboring bytes of the
    /// backing array, or throw past the array's ends. [TrinoLikePattern#matches(Slice)] checks
    /// that `input` is at least the pattern's minimum size, which includes the literal, and then
    /// places the literal at the start or the end of `input`, so checking each read again would
    /// only cost instructions.
    static boolean matchesShortLiteralAt(Slice input, int offset, int width, int lastOffset, long first, long last)
    {
        return switch (width) {
            case 1 -> input.getByteUnchecked(offset) == first;
            case 2 -> ((input.getShortUnchecked(offset) ^ first) | (input.getShortUnchecked(offset + lastOffset) ^ last)) == 0;
            case 4 -> ((input.getIntUnchecked(offset) ^ first) | (input.getIntUnchecked(offset + lastOffset) ^ last)) == 0;
            case 8 -> ((input.getLongUnchecked(offset) ^ first) | (input.getLongUnchecked(offset + lastOffset) ^ last)) == 0;
            default -> throw new IllegalStateException("unknown literal word width: " + width);
        };
    }

    static boolean equals(Slice input, Slice literal)
    {
        return input.length() == literal.length() && matchesAt(input, 0, literal);
    }

    static boolean startsWith(Slice input, Slice literal)
    {
        return input.length() >= literal.length() && matchesAt(input, 0, literal);
    }

    static boolean endsWith(Slice input, Slice literal)
    {
        return input.length() >= literal.length() && matchesAt(input, input.length() - literal.length(), literal);
    }

    static boolean contains(Slice input, Slice literal)
    {
        return input.indexOf(literal) >= 0;
    }

    static int find(Slice input, Slice literal, int start)
    {
        return input.indexOf(literal, start);
    }

    static boolean matchesAt(Slice input, int offset, Slice literal)
    {
        int literalLength = literal.length();
        return input.equals(offset, literalLength, literal, 0, literalLength);
    }

    /// Returns the array index of the first `value` in `input` at an index from `offset` up to,
    /// but not including, `end`, or `-1`, as [Slice#indexOf(Slice,int)] searches for a one-byte
    /// literal: a word at a time, then byte by byte through the at most seven bytes left. The
    /// zero-byte test can also flag a byte above a zero byte, but never one below the first, so
    /// the lowest flagged byte is the first match.
    ///
    /// Unlike the other zero-byte word loops, it builds its constants in the loop, as
    /// `Slice.indexOf` does, rather than reading them from a field, which AArch64 C2 may need to
    /// avoid rebuilding them on every word. It keeps the form of the scan it replaced until a
    /// measurement on the AWS hosts shows the field form is faster.
    static int findByte(byte[] input, int offset, int end, byte value)
    {
        long broadcast = (value & 0xFFL) * LOW_BITS;
        int index = offset;
        for (; index <= end - Long.BYTES; index += Long.BYTES) {
            long difference = ((long) LONG_HANDLE.get(input, index)) ^ broadcast;
            long zeroBytes = (difference - LOW_BITS) & ~difference & HIGH_BITS;
            if (zeroBytes != 0) {
                return index + (Long.numberOfTrailingZeros(zeroBytes) >>> 3);
            }
        }
        for (; index < end; index++) {
            if (input[index] == value) {
                return index;
            }
        }
        return -1;
    }
}
