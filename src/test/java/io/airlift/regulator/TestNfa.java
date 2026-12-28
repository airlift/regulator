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
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static io.airlift.regulator.CompiledPattern.Anchor.UNANCHORED;
import static io.airlift.regulator.GoldenJsonl.decodeHex;
import static io.airlift.regulator.Re2BenchmarkRunner.compileProg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestNfa
{
    private static final int FLAGS = Regexp.LIKE_PERL | Regexp.LATIN1;

    @Test
    public void testScratchStorageIsReusedAndReset()
            throws ReflectiveOperationException
    {
        Prog program = compileProg("(a+)(b)?");
        Nfa.Workspace workspace = new Nfa.Workspace();
        int[] groups = new int[6];

        Arrays.fill(groups, -1);
        assertThat(Nfa.search(
                program,
                Slices.utf8Slice("aaab"),
                0,
                4,
                true,
                Prog.MatchKind.FULL_MATCH,
                groups,
                workspace)).isTrue();
        assertThat(groups).containsExactly(0, 4, 0, 3, 3, 4);

        Object firstQueue = field("firstQueue").get(workspace);
        Object match = field("match").get(workspace);
        Object threadCaptures = field("threadCaptures").get(workspace);

        assertThat(Nfa.search(
                program,
                Slices.utf8Slice("a"),
                0,
                1,
                true,
                Prog.MatchKind.FULL_MATCH,
                groups,
                workspace)).isTrue();
        assertThat(groups).containsExactly(0, 1, 0, 1, -1, -1);
        assertThat(field("firstQueue").get(workspace)).isSameAs(firstQueue);
        assertThat(field("match").get(workspace)).isSameAs(match);
        assertThat(field("threadCaptures").get(workspace)).isSameAs(threadCaptures);

        Arrays.fill(groups, -1);
        assertThat(Nfa.search(
                program,
                Slices.utf8Slice("x"),
                0,
                1,
                true,
                Prog.MatchKind.FULL_MATCH,
                groups,
                workspace)).isFalse();
        assertThat(groups).containsExactly(-1, -1, -1, -1, -1, -1);
        assertThat((int[]) field("threadReferences").get(workspace)).containsOnly(0);

        // Groups the simplifier removed have no CAPTURE, so the search tracks only the program's
        // six slots. A match still sets every pair of the buffer, including the removed groups'
        // pairs, which the caller need not fill with -1 beforehand, in one pass and in bounded
        // passes, which take two passes here.
        Prog removedGroups = compileProg("(a+)(a*)(?:(b)(c)){0}");
        assertThat(removedGroups.captureSlotCount()).isEqualTo(6);
        int[] allGroups = new int[10];
        Arrays.fill(allGroups, 7);
        assertThat(Nfa.search(removedGroups, Slices.utf8Slice("aa"), 0, 2, true, Prog.MatchKind.FULL_MATCH, allGroups, workspace)).isTrue();
        assertThat(allGroups).containsExactly(0, 2, 0, 2, 2, 2, -1, -1, -1, -1);
        assertThat((int[]) field("match").get(workspace)).hasSize(removedGroups.captureSlotCount());
        Arrays.fill(allGroups, 7);
        assertThat(Nfa.searchInBoundedPassesForTesting(removedGroups, Slices.utf8Slice("aa"), 0, 2, true, Prog.MatchKind.FULL_MATCH, allGroups, 4)).isTrue();
        assertThat(allGroups).containsExactly(0, 2, 0, 2, 2, 2, -1, -1, -1, -1);
    }

    @Test
    public void testMatcherOwnsAndReusesWorkspace()
            throws ReflectiveOperationException
    {
        String patternText = "((?:a|aa){1000})(b{1000})(c{1000})(d{1000})(e{1000})(f{1000})";
        Slice input = Slices.utf8Slice("a".repeat(1000) + "b".repeat(1000) + "c".repeat(1000) + "d".repeat(1000) + "e".repeat(1000) + "f".repeat(1000));
        Re2 pattern = Re2.compile(Slices.utf8Slice(patternText));
        assertThat(pattern.forwardProgramForDiagnostics().isOnePass()).isFalse();
        assertThat(input.length()).isGreaterThan(pattern.forwardProgramForDiagnostics().anchoredBitStateTextMaxSize());

        RegexpMatcher matcher = pattern.matcher(input);
        Field workspaceField = matcherWorkspace("nfaWorkspace");
        assertThat(workspaceField.get(matcher)).isNull();

        assertThat(matcher.find()).isTrue();
        Nfa.Workspace workspace = (Nfa.Workspace) workspaceField.get(matcher);
        assertThat(workspace).isNotNull();
        assertThat(matcherWorkspace("onePassWorkspace").get(matcher)).isNull();
        assertThat(matcherWorkspace("bitStateWorkspace").get(matcher)).isNull();
        Object firstQueue = field("firstQueue").get(workspace);
        Object match = field("match").get(workspace);
        assertThat(firstQueue).isNotNull();

        matcher.reset(input);
        assertThat(matcher.find()).isTrue();
        assertThat(field("firstQueue").get(workspace)).isSameAs(firstQueue);
        assertThat(field("match").get(workspace)).isSameAs(match);
        assertThat(matcher.start()).isZero();
        assertThat(matcher.end()).isEqualTo(input.length());
    }

    @Test
    public void testCaptureThreadsStayWithinBound()
    {
        // Bounded passes size their thread tables by Nfa.captureThreadBound up front, so no search
        // may hold more threads. Twenty (a?) groups hold 60 threads against a bound of 63.
        assertCaptureThreads("(a?)".repeat(20), "a".repeat(20), 60, 63);
        assertCaptureThreads("(?:(a)|b)*", "abababab", 4, 7);
        assertCaptureThreads("((a)|(b))*c", "ababababx", 6, 12);
        assertCaptureThreads("(?:(a)|(a)|(a))*", "aaaa", 8, 12);
        assertCaptureThreads("x*(a?)(a?)(a?)(a?)y", "xxxaaaay", 11, 17);
    }

    @Test
    public void testDifferentBackingOffsets()
    {
        Prog program = compileProg("(ab)");
        Nfa.Workspace workspace = new Nfa.Workspace();
        int[] groups = new int[4];
        Slice input = Slices.utf8Slice("xxabyy").slice(2, 2);

        assertThat(Nfa.search(
                program,
                input,
                0,
                input.length(),
                true,
                Prog.MatchKind.FULL_MATCH,
                groups,
                workspace)).isTrue();
        assertThat(groups).containsExactly(0, 2, 0, 2);

        Re2 pattern = Re2.compile(Slices.utf8Slice("(ab)"));
        assertThat(pattern.matchInto(input, UNANCHORED, groups)).isTrue();
        assertThat(groups).containsExactly(0, 2, 0, 2);
    }

    @Test
    public void testExceptionInvalidatesWorkspaceBeforeReuse()
            throws ReflectiveOperationException
    {
        Prog program = compileProg("(a+)");
        Nfa.Workspace workspace = new Nfa.Workspace();
        int[] groups = new int[4];
        Slice input = Slices.utf8Slice("aaa");

        assertThat(Nfa.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, groups, workspace)).isTrue();
        field("addInstructionIdStack").set(workspace, new int[0]);
        field("addRestoreThreadStack").set(workspace, new int[0]);

        assertThatThrownBy(() -> Nfa.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, groups, workspace))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThat(field("program").get(workspace)).isNull();
        assertThat(field("firstQueue").get(workspace)).isNull();
        assertThat(field("threadCaptures").get(workspace)).isNull();

        assertThat(Nfa.search(program, input, 0, input.length(), true, Prog.MatchKind.FULL_MATCH, groups, workspace)).isTrue();
        assertThat(groups).containsExactly(0, 3, 0, 3);
    }

    @Test
    public void testCaptureSearchKeepsThreadPriority()
    {
        Prog program = compileProg("((a|aa)+)(a?)");
        Slice text = Slices.utf8Slice(".".repeat(70) + "aaa" + ".".repeat(10));
        int[] groups = new int[8];
        assertThat(Nfa.search(program, text, false, Prog.MatchKind.FIRST_MATCH, groups)).isTrue();
        assertThat(groups).containsExactly(70, 73, 70, 73, 72, 73, 73, 73);
    }

    @Test
    public void testNoSubmatchParityAcrossRepresentativePatterns()
    {
        String[] patterns = {
                "(fo|foo)",
                "([ab]+)(cd)?e",
                "\\b(foo|bar)\\b",
                "[XYZ]ABCDEFGHIJKLMNOPQRSTUVWXYZ$",
                "^([A-Z]+)$",
        };

        Slice[] texts = {
                latin1(""),
                latin1("foo"),
                latin1("x foobar baz y"),
                randomPrintableText(256, 11),
                randomPrintableText(4096, 12),
        };

        for (String pattern : patterns) {
            Prog prog = compile(pattern);
            for (Slice text : texts) {
                assertParity(prog, text, text, false, false, pattern);
                assertParity(prog, text, text, false, true, pattern);
                assertParity(prog, text, text, true, false, pattern);
                assertParity(prog, text, text, true, true, pattern);
            }
        }
    }

    @Test
    public void testNoSubmatchParityWithAnchorsAndContextSlices()
    {
        Prog beginAndEnd = compile("^a$");

        Slice singleA = latin1("a");
        assertParity(beginAndEnd, singleA, singleA, false, false, "^a$");
        assertParity(beginAndEnd, singleA, singleA, true, false, "^a$");

        Slice context = latin1("xa");
        Slice suffix = Slices.wrappedBuffer(context.byteArray(), context.byteArrayOffset() + 1, 1);
        assertParity(beginAndEnd, suffix, context, false, false, "^a$");
        assertParity(beginAndEnd, suffix, context, true, false, "^a$");

        Prog endOnly = compile("a$");
        Slice ba = latin1("ba");
        Slice ab = latin1("ab");
        assertParity(endOnly, ba, ba, false, false, "a$");
        assertParity(endOnly, ab, ab, false, false, "a$");

        Slice endContext = latin1("baZ");
        Slice endSlice = Slices.wrappedBuffer(endContext.byteArray(), endContext.byteArrayOffset(), 2);
        assertParity(endOnly, endSlice, endContext, false, false, "a$");
    }

    @Test
    public void testNoSubmatchParityOnHardAndParensPatterns()
    {
        Prog hard = compile("[ -~]*ABCDEFGHIJKLMNOPQRSTUVWXYZ$");
        Prog parens = compile(
                "([ -~])*(A)(B)(C)(D)(E)(F)(G)(H)(I)(J)(K)(L)(M)(N)(O)(P)(Q)(R)(S)(T)(U)(V)(W)(X)(Y)(Z)$");

        Slice text8 = randomPrintableText(8, 1);
        Slice text64 = randomPrintableText(64, 1);
        Slice text256k = randomPrintableText(262_144, 1);

        assertParity(hard, text8, text8, false, false, "hard");
        assertParity(hard, text64, text64, false, false, "hard");
        assertParity(hard, text256k, text256k, false, false, "hard");

        assertParity(parens, text8, text8, false, false, "parens");
        assertParity(parens, text64, text64, false, false, "parens");
        assertParity(parens, text256k, text256k, false, false, "parens");
    }

    @Test
    public void testFullMatch()
    {
        // The full-match entry point runs the search without capture storage.
        List<FullMatchCase> cases = List.of(
                new FullMatchCase("a", "a", Regexp.LIKE_PERL, true),
                new FullMatchCase("a", "b", Regexp.LIKE_PERL, false),
                new FullMatchCase("a*", "", Regexp.LIKE_PERL, true),
                new FullMatchCase("a*", "aaaa", Regexp.LIKE_PERL, true),
                new FullMatchCase("a*", "aaab", Regexp.LIKE_PERL, false),
                new FullMatchCase("a*hello", "hello", Regexp.LIKE_PERL, true),
                new FullMatchCase("a*hello", "aahello", Regexp.LIKE_PERL, true),
                new FullMatchCase("a*hello", "ahell", Regexp.LIKE_PERL, false),
                new FullMatchCase("(ab|x)?(c|z)?", "", Regexp.LIKE_PERL | Regexp.LATIN1, true),
                new FullMatchCase("(ab|x)?(c|z)?", "abc", Regexp.LIKE_PERL | Regexp.LATIN1, true),
                new FullMatchCase("(ab|x)?(c|z)?", "xz", Regexp.LIKE_PERL | Regexp.LATIN1, true),
                new FullMatchCase("(ab|x)?(c|z)?", "abz", Regexp.LIKE_PERL | Regexp.LATIN1, true),
                new FullMatchCase("(ab|x)?(c|z)?", "abcz", Regexp.LIKE_PERL | Regexp.LATIN1, false),
                new FullMatchCase("\\Aa*hello", "hello", Regexp.LIKE_PERL, true),
                new FullMatchCase("\\Aa*hello", "xhello", Regexp.LIKE_PERL, false));

        for (FullMatchCase testCase : cases) {
            Prog program = compile(latin1(testCase.pattern()), testCase.flags());
            assertThat(Nfa.fullMatch(program, latin1(testCase.text())))
                    .as("pattern=%s text=%s", testCase.pattern(), testCase.text())
                    .isEqualTo(testCase.expected());
        }
    }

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

    @Test
    public void testGroupZeroPrototypePreservesPinnedNativeBoundaries()
    {
        Nfa.Workspace workspace = new Nfa.Workspace();
        Prog workspaceProgram = compile("[a-q][^u-z]{3}x");
        assertGroupZero(workspaceProgram, latin1("--abcdx--"), 0, 9, false, false, 2, 7, workspace);
        assertGroupZero(workspaceProgram, latin1("--abcdx--"), 2, 9, false, false, 0, 5, workspace);
        assertThat(workspace.groupZeroWorkspaceReuseCountForDiagnostics()).isEqualTo(1);

        assertGroupZero("a|aa", latin1("aa"), 0, 2, false, false, 0, 1);
        assertGroupZero("a|aa", latin1("aa"), 0, 2, false, true, 0, 2);
        assertGroupZero(".*x", latin1("x--"), 0, 3, false, false, 0, 1);
        assertGroupZero(".*?", latin1("abc"), 0, 3, false, false, 0, 0);
        assertGroupZero("(ab)(c)", latin1("zabcq"), 1, 4, false, false, 0, 3);

        Prog utf8 = compile("(?:Привет|世界)", Regexp.LIKE_PERL);
        Slice text = Slices.utf8Slice("x世界y");
        int[] groupZero = new int[2];
        assertThat(Nfa.searchGroupZero(
                utf8,
                text,
                0,
                text.length(),
                false,
                Prog.MatchKind.FIRST_MATCH,
                groupZero)).isTrue();
        assertThat(groupZero).containsExactly(1, 7);
    }

    @Test
    public void testGroupZeroSkipsToTransparentStartLiteral()
    {
        // The DFA cannot run Java's multiline caret outside UNIX_LINES mode, so the group-zero NFA
        // skips to the literal behind it when no thread is live. The capture NFA steps every byte,
        // and from every search start the two find the same match under each Java line terminator.
        Slice text = Slices.utf8Slice("ab xab\r\nab\rab\u0085ab\u2028ab\nab\r\n\nab ab\u2029abab\n");
        for (String pattern : List.of("(?m)^ab|ab$", "(?m)^ab")) {
            Prog prog = JavaRegexp.compile(Slices.utf8Slice(pattern)).forwardProgramForDiagnostics();
            assertThat(prog.canSkipToStartCandidate()).as(pattern).isTrue();
            assertThat(prog.canPrefixAccel()).as(pattern).isFalse();
            for (int start = 0; start <= text.length(); start++) {
                int[] groupZero = new int[2];
                int[] stepped = new int[2];
                boolean matched = Nfa.searchGroupZero(prog, text, start, text.length(), false, Prog.MatchKind.FIRST_MATCH, groupZero);
                boolean steppedMatched = Nfa.search(prog, text, start, text.length(), false, Prog.MatchKind.FIRST_MATCH, stepped, null);
                String description = "%s from %s".formatted(pattern, start);
                assertThat(matched).as(description).isEqualTo(steppedMatched);
                if (matched) {
                    assertThat(groupZero).as(description).isEqualTo(stepped);
                }
            }
        }
    }

    @TestFactory
    public List<DynamicTest> testGroupZeroPrototypeAgainstPinnedNativeCases()
    {
        return GoldenJsonl.readObjects("io/airlift/regulator/upstream_public_match.jsonl").stream()
                .filter(testCase -> Integer.parseInt(testCase.getString("groupCount")) > 0)
                .map(testCase -> DynamicTest.dynamicTest(testCase.getString("id"), () -> assertGroupZeroNativeCase(testCase)))
                .toList();
    }

    private static void assertGroupZeroNativeCase(GoldenJsonl.JsonObject testCase)
    {
        Re2.Options options = switch (testCase.getString("encoding")) {
            case "utf8" -> Re2.Options.defaults();
            case "latin1" -> Re2.Options.latin1();
            default -> throw new IllegalArgumentException("unknown encoding: " + testCase.getString("encoding"));
        };
        options.setLongestMatch(testCase.getBoolean("longest"));

        Prog program = compile(decodeHex(testCase.getString("patternHex")), options.parseFlags());
        Slice context = decodeHex(testCase.getString("textHex"));
        int start = Integer.parseInt(testCase.getString("start"));
        int end = Integer.parseInt(testCase.getString("end"));
        Prog.MatchKind matchKind = switch (testCase.getString("anchor")) {
            case "unanchored", "start" -> testCase.getBoolean("longest")
                    ? Prog.MatchKind.LONGEST_MATCH
                    : Prog.MatchKind.FIRST_MATCH;
            case "both" -> Prog.MatchKind.FULL_MATCH;
            default -> throw new IllegalArgumentException("unknown anchor: " + testCase.getString("anchor"));
        };
        boolean anchored = !testCase.getString("anchor").equals("unanchored");

        int[] groupZero = new int[2];
        boolean matched = Nfa.searchGroupZero(
                program,
                context,
                start,
                end,
                anchored,
                matchKind,
                groupZero);
        assertThat(matched).as("matched").isEqualTo(testCase.getBoolean("matched"));
        if (matched) {
            String[] offsets = testCase.getString("groups").split(",", 2)[0].split(":");
            assertThat(groupZero).containsExactly(
                    Integer.parseInt(offsets[0]) - start,
                    Integer.parseInt(offsets[1]) - start);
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

    private static void assertCaptureThreads(String patternText, String text, int threads, int bound)
    {
        Prog program = compileProg(patternText);
        assertThat(Nfa.captureThreadBound(program)).isEqualTo(bound);
        for (Prog.MatchKind matchKind : List.of(Prog.MatchKind.FIRST_MATCH, Prog.MatchKind.LONGEST_MATCH)) {
            Nfa.Workspace workspace = new Nfa.Workspace();
            Nfa.search(program, Slices.utf8Slice(text), 0, text.length(), false, matchKind, new int[42], workspace);
            assertThat(workspace.captureThreadCountForDiagnostics()).isEqualTo(threads);
        }
    }

    private static Field field(String name)
            throws ReflectiveOperationException
    {
        Field field = Nfa.Workspace.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Field matcherWorkspace(String name)
            throws NoSuchFieldException
    {
        Field field = RegexpMatcher.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void assertGroupZero(
            String pattern,
            Slice context,
            int start,
            int end,
            boolean anchored,
            boolean longest,
            int expectedStart,
            int expectedEnd)
    {
        assertGroupZero(pattern, context, start, end, anchored, longest, expectedStart, expectedEnd, null);
    }

    private static void assertGroupZero(
            String pattern,
            Slice context,
            int start,
            int end,
            boolean anchored,
            boolean longest,
            int expectedStart,
            int expectedEnd,
            Nfa.Workspace workspace)
    {
        assertGroupZero(compile(pattern), context, start, end, anchored, longest, expectedStart, expectedEnd, workspace);
    }

    private static void assertGroupZero(
            Prog program,
            Slice context,
            int start,
            int end,
            boolean anchored,
            boolean longest,
            int expectedStart,
            int expectedEnd,
            Nfa.Workspace workspace)
    {
        int[] groupZero = new int[2];
        assertThat(Nfa.searchGroupZero(
                program,
                context,
                start,
                end,
                anchored,
                longest ? Prog.MatchKind.LONGEST_MATCH : Prog.MatchKind.FIRST_MATCH,
                groupZero,
                workspace)).isTrue();
        assertThat(groupZero).containsExactly(expectedStart, expectedEnd);
    }

    private static Prog compile(String pattern)
    {
        return compile(pattern, FLAGS);
    }

    private static Prog compile(String pattern, int flags)
    {
        return compile(Slices.wrappedBuffer(pattern.getBytes(StandardCharsets.UTF_8)), flags);
    }

    private static Prog compile(Slice pattern, int flags)
    {
        ParseResult parsed = RegexpParser.parse(pattern, flags);

        Prog prog = Compiler.compile(parsed.regexp(), false, 0);
        assertThat(prog).as("compile: %s", pattern).isNotNull();
        return prog;
    }

    private static Slice latin1(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static Slice randomPrintableText(int size, int seed)
    {
        Random random = new Random(seed);
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            int c = random.nextInt(128);
            if (c < 0x20) {
                c = 0x20;
            }
            bytes[i] = (byte) c;
        }
        return Slices.wrappedBuffer(bytes);
    }

    private static void assertParity(Prog prog, Slice text, Slice context, boolean anchored, boolean longest, String pattern)
    {
        int start = text.byteArrayOffset() - context.byteArrayOffset();
        int end = start + text.length();
        boolean noSubmatch = Nfa.search(prog, context, start, end, anchored, (longest ? Prog.MatchKind.LONGEST_MATCH : Prog.MatchKind.FIRST_MATCH), null);
        boolean withSubmatch = Nfa.search(prog, context, start, end, anchored, (longest ? Prog.MatchKind.LONGEST_MATCH : Prog.MatchKind.FIRST_MATCH), new int[8]);

        assertThat(noSubmatch)
                .as(
                        "parity pattern=%s textLen=%s contextLen=%s anchored=%s longest=%s",
                        pattern,
                        text.length(),
                        context.length(),
                        anchored,
                        longest)
                .isEqualTo(withSubmatch);
    }

    private record FullMatchCase(String pattern, String text, int flags, boolean expected) {}
}
