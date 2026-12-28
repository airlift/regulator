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
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static io.airlift.regulator.Re2BenchmarkRunner.compileProg;
import static org.assertj.core.api.Assertions.assertThat;

public class TestDfaSelfLoopScans
{
    // An alternative too large for paired transitions keeps the DFA on its unpaired self-loop
    // route.
    private static final String LARGE_ALTERNATIVE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".repeat(10);
    private static final int SOURCE_LENGTH = 128 * 1024;

    @Test
    public void testUnpairedSelfLoopScansExitBytes()
    {
        for (int exitByteCount = 1; exitByteCount <= 3; exitByteCount++) {
            for (InputShape inputShape : InputShape.values()) {
                Prog program = selfLoopProgram(exitByteCount);
                Dfa.DfaInstance dfa = program.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
                String description = "exitByteCount=%s %s".formatted(exitByteCount, inputShape);
                byte[] bytes = new byte[SOURCE_LENGTH];
                Arrays.fill(bytes, inputShape.dense() ? (byte) 'x' : (byte) 'a');
                if (inputShape.sparseFalsePositive()) {
                    bytes[(bytes.length * 3) / 4] = 'x';
                }
                bytes[bytes.length - 1] = inputShape.match() ? (byte) 'x' : (byte) 'a';
                Slice input = Slices.wrappedBuffer(bytes);
                long expected = inputShape.match() ? SOURCE_LENGTH : Dfa.SEARCH_NO_MATCH;
                assertThat(search(program, input)).as(description).isEqualTo(expected);

                // The first search builds the states, so only the second shows its scans.
                int exitByteScanCount = dfa.selfLoopExitByteScanCount();
                int stayRangeScanCount = dfa.selfLoopStayRangeScanCount();
                assertThat(search(program, input)).as(description).isEqualTo(expected);
                assertThat(dfa.selfLoopExitByteScanCount() > exitByteScanCount)
                        .as(description)
                        .isEqualTo(VectorSupport.isAvailable());
                // After the first exit byte, dense input reaches a state that loops on the original
                // exit set; the stay-range scan finds the first byte outside it.
                assertThat(dfa.selfLoopStayRangeScanCount() > stayRangeScanCount)
                        .as(description)
                        .isEqualTo(inputShape.dense() && VectorSupport.isAvailable());
                if (!inputShape.dense() && VectorSupport.isAvailable()) {
                    int expectedExitByteCount = exitByteCount;
                    assertThat(Arrays.stream(dfa.cacheTablesForTesting().selfLoopExitByteSets).anyMatch(exitByteSet -> exitByteSet >>> 24 == expectedExitByteCount))
                            .as(description)
                            .isTrue();
                }
            }
        }
    }

    @Test
    public void testCacheResetRebuildsExitPlan()
    {
        Prog program = selfLoopProgram(3);
        Dfa.DfaInstance dfa = program.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
        byte[] bytes = new byte[SOURCE_LENGTH];
        Arrays.fill(bytes, (byte) 'a');
        bytes[bytes.length - 1] = 'x';
        Slice input = Slices.wrappedBuffer(bytes);
        assertThat(search(program, input)).isEqualTo(SOURCE_LENGTH);

        int scanCount = dfa.selfLoopExitByteScanCount();
        dfa.resetCacheExternal();

        assertThat(search(program, input)).isEqualTo(SOURCE_LENGTH);
        assertThat(dfa.selfLoopExitByteScanCount()).isEqualTo(scanCount);
        assertThat(search(program, input)).isEqualTo(SOURCE_LENGTH);
        assertThat(dfa.selfLoopExitByteScanCount() > scanCount).isEqualTo(VectorSupport.isAvailable());
    }

    @Test
    public void testMalformedUtf8AndSliceOffset()
    {
        for (int exitByteCount = 1; exitByteCount <= 3; exitByteCount++) {
            Prog program = compileProg(selfLoopPattern(exitByteCount));

            byte[] warmup = new byte[1536];
            Arrays.fill(warmup, (byte) 0x80);
            warmup[warmup.length - 1] = 'x';
            assertThat(search(program, Slices.wrappedBuffer(warmup))).isEqualTo(warmup.length);

            byte[] backing = new byte[SOURCE_LENGTH + 30];
            Arrays.fill(backing, (byte) 0x80);
            Slice input = Slices.wrappedBuffer(backing, 17, SOURCE_LENGTH);
            for (boolean match : new boolean[] {false, true}) {
                backing[input.byteArrayOffset() + input.length() - 1] = match ? (byte) 'x' : (byte) 0x80;
                long expected = match ? input.length() : Dfa.SEARCH_NO_MATCH;
                assertThat(search(program, input)).isEqualTo(expected);
                assertThat(search(program, input)).isEqualTo(expected);
            }
            assertThat(program.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH).selfLoopExitByteScanCount() > 0).isEqualTo(VectorSupport.isAvailable());
        }
    }

    // A program that stays on any byte until one of `exitByteCount` exit bytes, warmed so its
    // DFA exists, and checked to be on the unpaired self-loop route.
    private static Prog selfLoopProgram(int exitByteCount)
    {
        Prog program = compileProg(selfLoopPattern(exitByteCount));

        byte[] warmup = new byte[1536];
        Arrays.fill(warmup, (byte) 'a');
        warmup[warmup.length - 1] = 'x';
        assertThat(search(program, Slices.wrappedBuffer(warmup))).isEqualTo(warmup.length);

        Dfa.DfaInstance dfa = program.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
        assertThat(dfa.estimatedPairedTransitionMemory()).isGreaterThan(Dfa.MAX_PAIRED_TRANSITION_MEMORY);
        assertThat(dfa.pairedTransitionRowCount()).isZero();
        assertThat(dfa.selfLoopTransitionCount()).isPositive();
        return program;
    }

    // Any bytes up to one of `exitByteCount` exit bytes at the end, or a large alternative that
    // keeps the DFA from pairing its transitions.
    private static String selfLoopPattern(int exitByteCount)
    {
        String exitBytes = "xyz".substring(0, exitByteCount);
        String exitExpression = exitByteCount == 1 ? exitBytes : "[" + exitBytes + "]";
        return "^(?:\\C*" + exitExpression + "|" + LARGE_ALTERNATIVE + ")$";
    }

    private static long search(Prog program, Slice input)
    {
        return Dfa.search(program, input, false, Prog.MatchKind.FIRST_MATCH, true);
    }

    private enum InputShape
    {
        ABSENT(false, false, false),
        LATE_MATCH(false, true, false),
        SPARSE_FALSE_POSITIVE(false, false, true),
        DENSE_FALSE_POSITIVE(true, false, false),
        DENSE_MATCH(true, true, false);

        private final boolean dense;
        private final boolean match;
        private final boolean sparseFalsePositive;

        InputShape(boolean dense, boolean match, boolean sparseFalsePositive)
        {
            this.dense = dense;
            this.match = match;
            this.sparseFalsePositive = sparseFalsePositive;
        }

        boolean dense()
        {
            return dense;
        }

        boolean match()
        {
            return match;
        }

        boolean sparseFalsePositive()
        {
            return sparseFalsePositive;
        }
    }
}
