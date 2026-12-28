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
import java.util.List;

import static io.airlift.regulator.Re2BenchmarkRunner.compileProg;
import static io.airlift.slice.Slices.utf8Slice;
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

    @Test
    public void testAnchoredSearchWithStopScansMatchingSelfLoop()
    {
        // Object rows hold no match transitions, so the confirmation scans the rest of a matching
        // self-loop, such as the run of \w+, on the int table.
        Prog prog = Compiler.compile(RegexpParser.parse(utf8Slice("\\w+"), Regexp.LIKE_PERL).regexp(), false, 0);
        Slice text = utf8Slice("x".repeat(10_000) + " ");

        assertThat(Dfa.searchAnchoredWithStop(prog, text, 0, text.length(), 0, text.length())).isEqualTo(10_000);
        assertThat(prog.getCachedDfa(Dfa.DfaInstance.Kind.FIRST_MATCH).matchingSelfLoopScanCount()).isPositive();
    }

    @Test
    public void testAnchoredSearchWithStopContinuesAfterCacheGrowth()
    {
        // The warm-ups fill the cache tables to just below their next growth. The long `x` run then
        // passes the matching loop's stepped prefix, so the scan computes the loop's exit-byte set;
        // the loop stays on one range, `x`, so the run is scanned in the stay form, but computing
        // the set added transitions that grew the tables. The confirmation then continues through
        // states allocated after that growth, so it must read the grown tables.
        Prog prog = Re2.compile(utf8Slice("(?:[ab]*a[ab]{4}|abx*![A-Z]+|abx*\\B)")).forwardProgramForDiagnostics();
        for (String warm : List.of("abxxxxxxxxxx", "b".repeat(300), "abbbbbba", "aabbabaa", "aaabbabb")) {
            Slice input = utf8Slice(warm);
            Dfa.searchAnchoredWithStop(prog, input, 0, input.length(), 0, input.length());
        }
        Dfa.DfaInstance dfa = prog.getCachedDfa(Dfa.DfaInstance.Kind.FIRST_MATCH);
        int transitionsLength = dfa.cacheTablesForTesting().transitions.length;
        int matchingSelfLoopScanCount = dfa.matchingSelfLoopScanCount();

        Slice text = utf8Slice("ab" + "x".repeat(300) + "!AAA");
        assertThat(Dfa.searchAnchoredWithStop(prog, text, 0, text.length(), 0, text.length())).isEqualTo(306);
        assertThat(dfa.cacheTablesForTesting().transitions.length).isGreaterThan(transitionsLength);
        assertThat(dfa.matchingSelfLoopScanCount()).isGreaterThan(matchingSelfLoopScanCount);
    }

    @Test
    public void testConfirmationWithStopCrossesLongSelfLoops()
    {
        // The host, path, query, and fragment loops of this URI pattern are matching self-loops:
        // the host loop exits on whitespace, /, ? and #, the path loop on whitespace, ? and #, the
        // query loop on whitespace and #, and the fragment loop on whitespace.
        String uri = "[\\w]+://[^/\\s?#]+[^\\s?#]+(?:\\?[^\\s#]*)?(?:#[^\\s]*)?";
        String url = "http://" + "h".repeat(1_000) + ".com/" + "p/".repeat(500) + "?" + "q".repeat(1_000) + "#" + "f".repeat(1_000);
        String text = "x " + url + " tail";
        assertConfirmation(uri, text, 2, text.length(), 2 + url.length());
        // A window that ends inside a loop or just before an exit byte matches through its end.
        for (int end : List.of(500, text.indexOf(".com"), text.indexOf('?'), text.indexOf('?') + 500, text.indexOf('#'), text.length() - 100)) {
            assertConfirmation(uri, text, 2, end, end);
        }

        // Inside a quoted string the DFA is in a self-loop that is not a match state. It matches
        // through the closing quote, stops after a line break, where it dies, or stops at the
        // window end.
        for (String quoted : List.of("\"[^\"\\\\\\r\\n]*\"", "\"[^\"\\n]*\"")) {
            String body = "x \"" + "s".repeat(1_000);
            assertConfirmation(quoted, body + "\" y", 2, body.length() + 2, body.length() + 1);
            assertConfirmationStop(quoted, body + "\n\" y", 2, body.length() + 3, body.length() + 1);
            assertConfirmationStop(quoted, body + "\" y", 2, 500, 500);
        }
    }

    @Test
    public void testReverseMatchingSelfLoopUsesDirectScan()
    {
        // A dot-all loop scans to the search start, a dot loop stops at the newline, and a loop
        // the program compiles as a repetition that cannot match empty scans like the first.
        for (ReverseScanCase testCase : List.of(
                new ReverseScanCase("(?s).*", "x".repeat(10_000), 0),
                new ReverseScanCase(".*", "before\nsuffix", "before\n".length()),
                new ReverseScanCase("(?s:.)+", "x".repeat(10_000), 0))) {
            Prog reverse = Compiler.compile(RegexpParser.parse(utf8Slice(testCase.pattern()), Regexp.LIKE_PERL).regexp(), true, 0);
            Slice text = utf8Slice(testCase.text());

            assertThat(Dfa.search(reverse, text, 0, text.length(), true, Prog.MatchKind.LONGEST_MATCH, true))
                    .as(testCase.pattern())
                    .isEqualTo(testCase.expected());
            assertThat(reverse.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH).matchingSelfLoopScanCount())
                    .as(testCase.pattern())
                    .isPositive();
        }
        assertThat(Compiler.compile(RegexpParser.parse(utf8Slice("(?s:.)+"), Regexp.LIKE_PERL).regexp(), true, 0).canMatchEmpty()).isFalse();
    }

    @Test
    public void testReverseSearchSkipsTrailingSelfLoop()
    {
        // Read backward, the cloud-flare ReDoS pattern's trailing run loops in a non-matching state
        // that leaves only on `=`, a newline, or in UTF-8 a byte outside ASCII, so the search skips
        // to the last of them, once a search has computed the transitions the probe follows. UTF-8
        // takes the high-byte scan and Latin-1 the plain one. A 100-byte search takes the object
        // loop, a 10,000-byte one the absolute-pointer loop.
        for (int flags : new int[] {Regexp.LIKE_PERL, Regexp.LIKE_PERL | Regexp.LATIN1}) {
            ParseResult parsed = RegexpParser.parse(utf8Slice(".*.*=.*"), flags);
            Prog reverse = Compiler.compile(parsed.regexp(), true, 0);
            Dfa.DfaInstance dfa = reverse.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
            for (int runLength : new int[] {100, 10_000}) {
                int absolutePointerSearchCount = dfa.absolutePointerBackwardSearchCount();
                String run = "x".repeat(runLength);
                assertReverseSkip(reverse, utf8Slice("a\nb=" + run), 0, 2, true);
                // In UTF-8 a character outside ASCII ends the skip, and the search steps through it
                // and the rest; in Latin-1 its bytes are part of the run.
                assertReverseSkip(reverse, utf8Slice("a=" + run + "é" + run), 0, 0, true);
                // A run that reaches the search start leaves only the end-of-text transition, which
                // reads the byte before the start as context.
                assertReverseSkip(reverse, utf8Slice("=" + run), 1, Dfa.SEARCH_NO_MATCH, true);
                // A match within the probe leaves the search as it was.
                assertReverseSkip(reverse, utf8Slice(run + "="), 0, 0, false);
                assertThat(dfa.absolutePointerBackwardSearchCount() > absolutePointerSearchCount)
                        .as("flags=%s runLength=%s", flags, runLength)
                        .isEqualTo(runLength == 10_000);
            }
            // A search of the minimum 64 bytes skips, and a shorter one leaves the search as it was.
            assertReverseSkip(reverse, utf8Slice("=" + "x".repeat(63)), 0, 0, true);
            assertReverseSkip(reverse, utf8Slice("=" + "x".repeat(62)), 0, 0, false);
        }

        // Read backward, `=[A-Z]*` loops on capitals and leaves on every other byte, too many for
        // the exit form. The backward scans read only the exit form, so the search steps the run.
        Prog stayForm = Compiler.compile(RegexpParser.parse(utf8Slice("=[A-Z]*"), Regexp.LIKE_PERL).regexp(), true, 0);
        assertReverseSkip(stayForm, utf8Slice("=" + "B".repeat(1_000)), 0, 0, false);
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

    private static void assertConfirmation(String pattern, String text, int start, int end, int matchEnd)
    {
        assertThat(searchAnchoredWithStop(pattern, text, start, end))
                .as("%s [%s, %s)", pattern, start, end)
                .isEqualTo(matchEnd);
    }

    private static void assertConfirmationStop(String pattern, String text, int start, int end, int stop)
    {
        long result = searchAnchoredWithStop(pattern, text, start, end);
        assertThat(result)
                .as("%s [%s, %s)", pattern, start, end)
                .isLessThanOrEqualTo(-2);
        assertThat(Dfa.anchoredStopPosition(result))
                .as("%s [%s, %s) stop", pattern, start, end)
                .isEqualTo(stop);
    }

    private static long searchAnchoredWithStop(String pattern, String text, int start, int end)
    {
        Prog prog = RustRegexp.compile(utf8Slice(pattern), RustRegexp.Options.defaults().setBytes(true).setUnicode(false)).forwardProgramForDiagnostics();
        Slice input = utf8Slice(text);
        return Dfa.searchAnchoredWithStop(prog, input, 0, input.length(), start, end);
    }

    private static void assertReverseSkip(Prog reverse, Slice text, int start, long expected, boolean skips)
    {
        Dfa.DfaInstance dfa = reverse.getCachedDfa(Dfa.DfaInstance.Kind.LONGEST_MATCH);
        assertThat(Dfa.search(reverse, text, start, text.length(), true, Prog.MatchKind.LONGEST_MATCH, true))
                .as("length=%s", text.length())
                .isEqualTo(expected);
        int skipCount = dfa.reverseSelfLoopExitByteScanCount();
        assertThat(Dfa.search(reverse, text, start, text.length(), true, Prog.MatchKind.LONGEST_MATCH, true))
                .as("length=%s", text.length())
                .isEqualTo(expected);
        assertThat(dfa.reverseSelfLoopExitByteScanCount() > skipCount)
                .as("length=%s", text.length())
                .isEqualTo(skips && VectorSupport.isAvailable());
    }

    private record ReverseScanCase(String pattern, String text, long expected) {}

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
