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

import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static io.airlift.regulator.Re2BenchmarkRunner.compileProg;
import static org.assertj.core.api.Assertions.assertThat;

public class TestNfaCaptureMetadata
{
    @Test
    public void testCaptureStackSizeUsesFlattenedInstructionCounts()
    {
        Prog program = compileProg("((a)|b)(?:^|c)");

        assertThat(Nfa.captureStackSize(program)).isEqualTo(instructionScanStackSize(program));
    }

    @Test
    public void testFullMatchCapturesAcrossManyGroups()
    {
        // An alternation of 1 to 64 captured tokens: the cached stack size matches a scan of the
        // program's instructions, and a full match of the first token captures it whole.
        for (int capturingGroupCount : new int[] {1, 4, 16, 64}) {
            StringBuilder pattern = new StringBuilder("(?:");
            for (int group = 0; group < capturingGroupCount; group++) {
                if (group > 0) {
                    pattern.append('|');
                }
                pattern.append("(token").append(group).append(')');
            }
            Prog program = compileProg(pattern.append(')').toString());
            assertThat(Nfa.captureStackSize(program)).isEqualTo(instructionScanStackSize(program));

            int[] groups = new int[2 * (capturingGroupCount + 1)];
            assertThat(Nfa.search(program, Slices.utf8Slice("token0"), true, Prog.MatchKind.FULL_MATCH, groups)).isTrue();
            assertThat(Arrays.copyOf(groups, 4)).containsExactly(0, 6, 0, 6);
            assertThat(Nfa.search(program, Slices.utf8Slice("token0x"), true, Prog.MatchKind.FULL_MATCH, groups)).isFalse();
        }
    }

    // The stack a capture search needs, counted from the program's instructions rather than its
    // cached per-opcode counts.
    private static int instructionScanStackSize(Prog program)
    {
        int captureCount = 0;
        int emptyWidthCount = 0;
        int noOpCount = 0;
        for (int instructionId = 0; instructionId < program.size(); instructionId++) {
            switch (Prog.instOpcode(program.word(instructionId))) {
                case CAPTURE -> captureCount++;
                case EMPTY_WIDTH -> emptyWidthCount++;
                case NOP -> noOpCount++;
                default -> {}
            }
        }
        return Math.max(8, 2 * captureCount + emptyWidthCount + noOpCount + 1);
    }
}
