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
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static io.airlift.slice.Slices.utf8Slice;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestProg
{
    @Test
    public void testRemovingTheLastInstructionShrinksTheCount()
    {
        Prog program = Compiler.compile(RegexpParser.parse(utf8Slice("abc"), Regexp.LIKE_PERL).regexp(), false, 0);
        int size = program.size();
        assertThat(size).isGreaterThan(2);

        // Only the last instruction can be removed; the backing array may keep spare capacity.
        assertThatThrownBy(() -> program.removeLastInst(size - 2)).isInstanceOf(IllegalArgumentException.class);
        program.removeLastInst(size - 1);
        assertThat(program.size()).isEqualTo(size - 1);
    }

    @Test
    public void testOutputListsArePopulatedForSmallPrograms()
    {
        Prog prog = everyOpcodeProgram();
        assertThat(prog.didFlatten()).isTrue();
        assertThat(prog.canBitState()).isTrue();
        assertThat(prog.anchoredBitStateTextMaxSize()).isGreaterThan(0);
        assertOutputLists(prog);
    }

    @Test
    public void testFlattenCountsEachOpcode()
    {
        Prog prog = everyOpcodeProgram();
        int[] instructionCounts = new int[InstOp.values().length];
        for (int id = 0; id < prog.size(); id++) {
            instructionCounts[Prog.instOpcode(prog.word(id)).ordinal()]++;
        }
        assertThat(prog.getInstCount()).containsExactly(instructionCounts);
    }

    @Test
    public void testOutputListsUpToMaximumListCount()
    {
        // A list id is a short, so a program of at most 32,767 lists gets output list ids at any
        // size.
        ParseResult parsed = RegexpParser.parse(utf8Slice("[ab]".repeat(32764)), Regexp.LIKE_PERL | Regexp.LATIN1);

        Prog prog = Compiler.compile(parsed.regexp(), false, 0);
        assertThat(prog.listCount()).isEqualTo(Short.MAX_VALUE);
        assertThat(prog.canBitState()).isTrue();
        assertOutputLists(prog);
    }

    @Test
    public void testRepeatedGroupsMatchSignaturePartition()
    {
        Random random = new Random(20260922);
        for (int trial = 0; trial < 300; trial++) {
            List<int[]> distinctGroups = new ArrayList<>();
            int distinctGroupCount = 1 + random.nextInt(80);
            for (int group = 0; group < distinctGroupCount; group++) {
                int[] ranges = new int[2 * (1 + random.nextInt(5))];
                for (int range = 0; range < ranges.length; range += 2) {
                    int low = random.nextBoolean() ? 0x80 + random.nextInt(0x40) : random.nextInt(256);
                    int high = Math.min(255, low + random.nextInt(random.nextBoolean() ? 4 : 64));
                    ranges[range] = low;
                    ranges[range + 1] = high;
                }
                distinctGroups.add(ranges);
            }
            List<int[]> mergedGroups = new ArrayList<>();
            for (int merge = 0; merge < 200; merge++) {
                mergedGroups.add(distinctGroups.get(random.nextInt(distinctGroups.size())));
            }

            Prog.ByteMapBuilder builder = new Prog.ByteMapBuilder();
            for (int[] ranges : mergedGroups) {
                for (int range = 0; range < ranges.length; range += 2) {
                    builder.mark(ranges[range], ranges[range + 1]);
                }
                builder.merge();
            }
            byte[] bytemap = new byte[256];
            int[] bytemapRange = new int[1];
            builder.build(bytemap, bytemapRange);

            byte[] expected = signaturePartition(mergedGroups);
            assertThat(bytemap).as("trial %s", trial).isEqualTo(expected);
            assertThat(bytemapRange[0]).as("trial %s", trial).isEqualTo(Arrays.stream(toInts(expected)).max().orElseThrow() + 1);
        }
    }

    @Test
    public void testByteRangeHintsMatchReference()
    {
        List<String> patterns = List.of(
                "abc",
                "a|b|c",
                "[a-c]|[b-d]x|z",
                "x*[ab]|[bc]|[cd]|q",
                "(?i)abc|ABD",
                "(?i)[a-k]|[j-z]",
                "(?i)[a-c]|[b-d]x|z",
                "(?i)k",
                "(?i)(?:ss|st)ra",
                "[^a]",
                "\\pL",
                "[0-9]+-[a-f]{2}",
                "(?s).*foo",
                "\\d{4}-\\d{2}-\\d{2}");
        int hints = 0;
        int foldCaseHints = 0;
        for (String pattern : patterns) {
            Prog program = Re2.compile(utf8Slice(pattern)).forwardProgramForDiagnostics();
            for (int id = 0; id < program.size(); id++) {
                long instruction = program.word(id);
                if (Prog.instOpcode(instruction) != InstOp.BYTE_RANGE) {
                    continue;
                }
                assertThat(Prog.instHint(instruction)).as("%s instruction %s", pattern, id).isEqualTo(referenceHint(program, id));
                if (Prog.instHint(instruction) != 0) {
                    hints++;
                    if (Prog.instFoldCase(instruction)) {
                        foldCaseHints++;
                    }
                }
            }
        }
        // Zero hints everywhere would also match a broken reference, so require real ones.
        assertThat(hints).isPositive();
        assertThat(foldCaseHints).isPositive();
    }

    @Test
    public void testEliminateNopsInOuts()
    {
        Prog prog = new Prog();

        prog.add(Prog.altWord(2, 3));     // 1
        prog.add(Prog.nopWord(4));        // 2
        prog.add(Prog.nopWord(5));        // 3
        prog.add(Prog.matchWord(0));      // 4
        prog.add(Prog.matchWord(1));      // 5
        prog.setStart(1);

        prog.optimize();

        long alt = prog.word(1);
        assertThat(Prog.instOpcode(alt)).isEqualTo(InstOp.ALT);
        assertThat(Prog.instOut(alt)).isEqualTo(4);
        assertThat(Prog.instOut1(alt)).isEqualTo(5);
    }

    @Test
    public void testAltMatchInsertedInBothForms()
    {
        // An any-byte loop beside a match becomes ALT_MATCH whichever output reads the byte.
        for (boolean greedy : new boolean[] {true, false}) {
            Prog prog = new Prog();
            prog.add(greedy ? Prog.altWord(2, 4) : Prog.altWord(4, 2)); // 1
            prog.add(Prog.byteRangeWord(0x00, 0xFF, false, 1));       // 2
            prog.add(Prog.failWord());                                // 3 (unused)
            prog.add(Prog.matchWord(0));                              // 4
            prog.setStart(1);

            prog.optimize();

            assertThat(Prog.instOpcode(prog.word(1))).as("greedy %s", greedy).isEqualTo(InstOp.ALT_MATCH);
        }
    }

    @Test
    public void testAltMatchCompiledProgramsFullMatchLongText()
    {
        // \C* compiles to an ALT_MATCH that ends the search at once; .*$ has none, since its dot
        // stops at a newline. Both match all of random printable text, in the public full match
        // and in the NFA.
        Prog success = Re2BenchmarkRunner.compileProg(".*$");
        Prog altMatch = Re2BenchmarkRunner.compileProg("\\C*");
        assertThat(hasAltMatch(success)).isFalse();
        assertThat(hasAltMatch(altMatch)).isTrue();
        for (int size : new int[] {64, 32_768}) {
            Slice text = Slices.wrappedBuffer(Re2BenchmarkRunner.randomText(size));
            assertThat(Re2BenchmarkRunner.compileRe2(".*$").matches(text)).as("size %s", size).isTrue();
            assertThat(Nfa.search(success, text, true, Prog.MatchKind.LONGEST_MATCH, null)).as("size %s", size).isTrue();
            assertThat(Re2BenchmarkRunner.compileRe2("\\C*").matches(text)).as("size %s", size).isTrue();
            assertThat(Nfa.search(altMatch, text, true, Prog.MatchKind.LONGEST_MATCH, null)).as("size %s", size).isTrue();
        }
    }

    @Test
    @Timeout(30)
    public void testOptimizeStaysLinear()
    {
        // Nested repeated captures loop back through every capture inside them, lazy any-byte loops
        // under many groups share every closing capture, and many instructions share one nop chain,
        // as Trino's nested nullable loops build. The old walks allocated nothing, so only the
        // timeout guards these cases.
        int depth = 200_000;
        String nestedCaptures = "(".repeat(depth) + "a" + ")+".repeat(depth);
        assertOptimizes(nestedCaptures);

        int width = 200_000;
        String sharedClosingCaptures = "(".repeat(width) + "(?:" + String.join("|", Collections.nCopies(width, "(\\C*?)")) + ")" + ")".repeat(width);
        assertOptimizes(sharedClosingCaptures);

        int chainLength = 400_000;
        Prog sharedNops = new Prog();
        for (int alt = 1; alt <= chainLength; alt++) {
            sharedNops.add(Prog.altWord(chainLength + 1, alt < chainLength ? alt + 1 : 2 * chainLength + 1));
        }
        for (int nop = chainLength + 1; nop <= 2 * chainLength; nop++) {
            sharedNops.add(Prog.nopWord(nop + 1));
        }
        sharedNops.add(Prog.matchWord(0));
        sharedNops.setStart(1);
        assertThatCode(sharedNops::optimize).doesNotThrowAnyException();
    }

    @Test
    public void testPackedInstructionsRequireFlattenedProgram()
    {
        Prog program = new Prog();

        assertThatThrownBy(program::getOrCreateCaptureInstructionWords)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("flattened");
    }

    @Test
    public void testPackedInstructionsRejectOutputOverflow()
    {
        assertThatThrownBy(() -> Prog.nopWord(1 << 28))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("output exceeds packed instruction limit");
    }

    private static boolean hasAltMatch(Prog program)
    {
        for (int instruction = 0; instruction < program.size(); instruction++) {
            if (Prog.instOpcode(program.word(instruction)) == InstOp.ALT_MATCH) {
                return true;
            }
        }
        return false;
    }

    // This pattern covers every opcode a flattened program holds.
    private static Prog everyOpcodeProgram()
    {
        ParseResult parsed = RegexpParser.parse(utf8Slice("(a+)\\b(?s:.*)"), Regexp.LIKE_PERL | Regexp.LATIN1);
        Prog prog = Compiler.compile(parsed.regexp(), false, 0);
        assertThat(prog).isNotNull();
        return prog;
    }

    private static void assertOutputLists(Prog prog)
    {
        // A flattened program lays its lists out in order, each beginning at instruction 0 or after
        // an instruction marked last.
        int[] lists = new int[prog.size()];
        Arrays.fill(lists, -1);
        int listCount = 0;
        for (int id = 0; id < prog.size(); id++) {
            if (id == 0 || Prog.instLast(prog.word(id - 1))) {
                lists[id] = listCount++;
            }
        }
        assertThat(prog.listCount()).isEqualTo(listCount);

        // Each step BitState takes enters the list of its instruction's output, and an attempt
        // begins in the start instruction's list. Alt, alt-match, match and fail instructions get
        // -1, since BitState never enters their outputs through a visited check.
        short[] outputLists = prog.outputLists();
        assertThat(outputLists).hasSize(prog.size());
        assertThat(prog.startList()).isEqualTo(lists[prog.start()]).isNotNegative();
        for (int id = 0; id < prog.size(); id++) {
            long instruction = prog.word(id);
            int expected = switch (Prog.instOpcode(instruction)) {
                case BYTE_RANGE, CAPTURE, EMPTY_WIDTH, NOP -> {
                    int list = lists[Prog.instOut(instruction)];
                    assertThat(list).as("instruction %s", id).isNotNegative();
                    yield list;
                }
                case ALT, ALT_MATCH, MATCH, FAIL -> -1;
            };
            assertThat((int) outputLists[id]).as("instruction %s", id).isEqualTo(expected);
        }
    }

    // Two bytes share a class exactly when every merged group contains both or neither.
    private static byte[] signaturePartition(List<int[]> groups)
    {
        Map<String, Integer> classes = new HashMap<>();
        byte[] bytemap = new byte[256];
        for (int value = 0; value < 256; value++) {
            StringBuilder signature = new StringBuilder();
            for (int[] ranges : groups) {
                boolean inside = false;
                for (int range = 0; range < ranges.length; range += 2) {
                    inside |= ranges[range] <= value && value <= ranges[range + 1];
                }
                signature.append(inside ? '1' : '0');
            }
            bytemap[value] = (byte) (int) classes.computeIfAbsent(signature.toString(), _ -> classes.size());
        }
        return bytemap;
    }

    private static int[] toInts(byte[] bytes)
    {
        int[] values = new int[bytes.length];
        for (int index = 0; index < bytes.length; index++) {
            values[index] = bytes[index] & 0xFF;
        }
        return values;
    }

    // A byte range's hint is the distance to the nearest later byte range in the same run of
    // consecutive byte ranges that can match a byte this one matches, or to the instruction
    // following the run, capped at 32767. There is no hint when that instruction would be the end
    // of the list.
    private static int referenceHint(Prog program, int id)
    {
        int end = id;
        while (!Prog.instLast(program.word(end))) {
            end++;
        }
        end++;
        int runEnd = id + 1;
        while (runEnd < end && Prog.instOpcode(program.word(runEnd)) == InstOp.BYTE_RANGE) {
            runEnd++;
        }
        int first = end;
        for (int value = 0; value < 256; value++) {
            if (!matchesByte(program.word(id), value)) {
                continue;
            }
            int next = id + 1;
            while (next < runEnd && !matchesByte(program.word(next), value)) {
                next++;
            }
            first = Math.min(first, next);
        }
        return first == end ? 0 : Math.min(first - id, 32767);
    }

    private static boolean matchesByte(long instruction, int value)
    {
        if (Prog.instLo(instruction) <= value && value <= Prog.instHi(instruction)) {
            return true;
        }
        if (Prog.instFoldCase(instruction) && value >= 'A' && value <= 'Z') {
            int lower = value + ('a' - 'A');
            return Prog.instLo(instruction) <= lower && lower <= Prog.instHi(instruction);
        }
        return false;
    }

    private static void assertOptimizes(String pattern)
    {
        Regexp regexp = RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL).regexp();
        // The widest pattern compiles to 1.4 million instructions, which need 161 MiB.
        Prog prog = Compiler.compileForBenchmark(regexp, false, 161L << 20, Compiler.CompileStage.RAW);

        assertThatCode(prog::optimize).doesNotThrowAnyException();
    }
}
