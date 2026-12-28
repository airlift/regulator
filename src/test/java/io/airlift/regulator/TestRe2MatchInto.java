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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.regulator.CompiledPattern.Anchor.UNANCHORED;
import static io.airlift.slice.Slices.utf8Slice;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestRe2MatchInto
{
    @Test
    public void testFindWithLimitedGroupsBuffer()
    {
        // A buffer with room for only the first group holds the match and that group.
        Re2 re = Re2.compile(utf8("(\\d+):(\\w+)"), Re2.Options.defaults());
        int[] oneCapture = new int[4];
        assertThat(re.findInto(utf8("answer: 42:life"), oneCapture)).isTrue();
        MatchResult result = re.findResult(utf8("answer: 42:life"));
        assertThat(result.groupUtf8(1)).isEqualTo("42");
        assertThat(result.groupUtf8(2)).isEqualTo("life");
        assertThat(oneCapture).containsExactly(result.start(0), result.end(0), result.start(1), result.end(1));
    }

    // Adapted from upstream RE2: re2/testing/re2_test.cc.
    @Test
    public void testFullMatchCaptureCount()
    {
        assertThat(Re2.compile(utf8(""), Re2.Options.defaults()).matches(utf8(""))).isTrue();
        for (String text : List.of("1", "12", "123", "1234", "12345", "123456", "1234567", "1234567890123456")) {
            int count = text.length();
            Re2 re = Re2.compile(utf8("(\\d)".repeat(count)), Re2.Options.defaults());
            int[] groups = new int[2 * (count + 1)];
            assertThat(re.matchInto(utf8(text), CompiledPattern.Anchor.ANCHOR_BOTH, groups)).isTrue();
            for (int i = 0; i < count; i++) {
                assertThat(groups[(i + 1) * 2 + 1] - groups[(i + 1) * 2]).isEqualTo(1);
                assertThat(text.charAt(groups[(i + 1) * 2])).isEqualTo(text.charAt(i));
            }
        }
    }

    @Test
    public void testFindAndMatchesInto()
    {
        Re2 re = Re2.compile(utf8("(\\w+):(\\d+)"), Re2.Options.defaults());

        int[] groups = new int[6];
        assertThat(re.matchesInto(utf8("host:9000"), groups)).isTrue();
        assertThat(groups).containsExactly(0, 9, 0, 4, 5, 9);

        assertThat(re.findInto(utf8("x host:9000 y"), groups)).isTrue();
        assertThat(groups[0]).isEqualTo(2);
        assertThat(groups[1]).isEqualTo(11);
    }

    @Test
    public void testStartEndWindow()
    {
        Re2 re = Re2.compile(utf8("(\\d+)"), Re2.Options.defaults());
        Slice text = utf8("a11 b22");

        int[] groups = new int[4];
        assertThat(re.findInto(text, 4, text.length(), groups)).isTrue();
        assertThat(groups).containsExactly(5, 7, 5, 7);
    }

    @Test
    public void testUnmatchedCapturesAreMinusOne()
    {
        Re2 re = Re2.compile(utf8("(foo)|(bar)"), Re2.Options.defaults());
        int[] groups = new int[6];

        assertThat(re.matchesInto(utf8("foo"), groups)).isTrue();
        assertThat(groups[2]).isEqualTo(0);
        assertThat(groups[3]).isEqualTo(3);
        assertThat(groups[4]).isEqualTo(-1);
        assertThat(groups[5]).isEqualTo(-1);
    }

    @Test
    public void testMatchesUsesCompleteMatchSemantics()
    {
        assertThat(Re2.compile(utf8("a|ab")).matches(utf8("ab"))).isTrue();
        assertThat(Re2.compile(utf8("a*?")).matches(utf8("a"))).isTrue();
    }

    @Test
    public void testLongestMatchUsesLongestSemantics()
    {
        Re2 regexp = Re2.compile(utf8("a|ab"), Re2.Options.defaults().setLongestMatch(true));
        int[] groups = new int[2];

        assertThat(regexp.findInto(utf8("ab"), groups)).isTrue();
        assertThat(groups).containsExactly(0, 2);
    }

    // A pattern compiled from raw Perl parse flags fills caller-owned buffers too.
    @Test
    public void testCallerOwnedCaptureBuffers()
    {
        Re2 re2 = Re2.compile(Slices.wrappedBuffer("a(b)c".getBytes(StandardCharsets.UTF_8)), Regexp.LIKE_PERL);
        Slice text = Slices.wrappedBuffer("zzabczz".getBytes(StandardCharsets.UTF_8));

        int[] submatch = new int[4];
        assertThat(re2.findInto(text, submatch)).isTrue();
        assertThat(submatch[0]).isEqualTo(2);
        assertThat(submatch[1]).isEqualTo(5);
        assertThat(submatch[2]).isEqualTo(3);
        assertThat(submatch[3]).isEqualTo(4);

        assertThat(re2.matchesInto(text, 2, 5, submatch)).isTrue();
        assertThat(submatch[0]).isEqualTo(2);
        assertThat(submatch[1]).isEqualTo(5);

        assertThat(re2.lookingAtInto(text, 2, 5, submatch)).isTrue();
        assertThat(submatch[0]).isEqualTo(2);
        assertThat(submatch[1]).isEqualTo(5);
    }

    @Test
    public void testMatchIntoAndMatchResult()
    {
        Re2 pattern = Re2.compile(utf8Slice("(?<word>\\w+)-(\\d+)"));
        Slice input = utf8Slice("prefix abc-42 suffix");
        assertThat(pattern.find(input)).isTrue();
        assertThat(pattern.matches(input)).isFalse();
        int[] groups = new int[6];
        assertThat(pattern.matchInto(input, CompiledPattern.Anchor.UNANCHORED, groups)).isTrue();
        assertThat(groups).containsExactly(7, 13, 7, 10, 11, 13);
        MatchResult result = pattern.matchResult(input, CompiledPattern.Anchor.UNANCHORED);
        assertThat(result.groupSlice(0).toStringUtf8()).isEqualTo("abc-42");
        assertThat(result.groupSlice("word").toStringUtf8()).isEqualTo("abc");

        // Offsets are relative to the start of a slice of a larger buffer.
        Slice window = Slices.wrappedBuffer(utf8Slice("xxabc-42yy").getBytes(), 2, 6);
        Re2 windowPattern = Re2.compile(utf8Slice("(abc)-(\\d+)"));
        assertThat(windowPattern.matchInto(window, CompiledPattern.Anchor.ANCHOR_BOTH, groups)).isTrue();
        assertThat(groups).containsExactly(0, 6, 0, 3, 4, 6);
        assertThat(windowPattern.matchesResult(window).groupSlice(2).toStringUtf8()).isEqualTo("42");
    }

    @Test
    public void testEmptyWindowRetainsInputContext()
    {
        Slice text = utf8Slice("a ");
        Re2 wordBoundary = Re2.compile(utf8Slice("\\b"));
        Re2 notWordBoundary = Re2.compile(utf8Slice("\\B"));
        int[] groups = new int[2];

        assertThat(wordBoundary.matchesInto(text, 0, 0, groups)).isTrue();
        assertThat(groups).containsExactly(0, 0);
        assertThat(wordBoundary.matchesInto(text, 1, 1, groups)).isTrue();
        assertThat(groups).containsExactly(1, 1);
        assertThat(wordBoundary.matchesInto(text, 2, 2, groups)).isFalse();

        assertThat(notWordBoundary.matchesInto(text, 0, 0, groups)).isFalse();
        assertThat(notWordBoundary.matchesInto(text, 1, 1, groups)).isFalse();
        assertThat(notWordBoundary.matchesInto(text, 2, 2, groups)).isTrue();
        assertThat(groups).containsExactly(2, 2);
    }

    @Test
    public void testOddGroupsLengthThrows()
    {
        Re2 re = Re2.compile(utf8("(foo)"), Re2.Options.defaults());
        assertThatThrownBy(() -> re.matchesInto(utf8("foo"), new int[3]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("groups length must be even");
        Re2 digits = Re2.compile(utf8("(\\d+)"), Re2.Options.defaults());
        assertThatThrownBy(() -> digits.matchesInto(utf8("1001"), new int[3]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("groups length must be even");
    }

    @Test
    public void testNullGroupsUsesBooleanPath()
    {
        Re2 re = Re2.compile(utf8("foo"), Re2.Options.defaults());
        assertThat(re.matchesInto(utf8("foo"), null)).isTrue();
        assertThat(re.matchesInto(utf8("bar"), null)).isFalse();
        Re2 dotStar = Re2.compile(utf8("h.*o"), Re2.Options.defaults());
        assertThat(dotStar.matchesInto(utf8("hello"), null)).isTrue();
        assertThat(dotStar.matchesInto(utf8("othello"), null)).isFalse();
    }

    @Test
    public void testExtendedOnePassCaptureLimit()
    {
        Re2 maximumSidecarPattern = Re2.compile(utf8("^" + "(a)".repeat(31) + "$"));
        int[] maximumSidecarGroups = new int[64];
        assertThat(maximumSidecarPattern.forwardProgramForDiagnostics().supportsOnePassCaptureSlots(maximumSidecarGroups.length)).isTrue();
        assertThat(maximumSidecarPattern.matchesInto(utf8("a".repeat(31)), maximumSidecarGroups)).isTrue();

        Re2 fallbackPattern = Re2.compile(utf8("^" + "(a)".repeat(32) + "$"));
        int[] fallbackGroups = new int[66];
        assertThat(fallbackPattern.forwardProgramForDiagnostics().isOnePass()).isTrue();
        assertThat(fallbackPattern.forwardProgramForDiagnostics().supportsOnePassCaptureSlots(fallbackGroups.length)).isFalse();
        assertThat(fallbackPattern.matchesInto(utf8("a".repeat(32)), fallbackGroups)).isTrue();
    }

    @Test
    public void testEmptyMatchAtSearchStartDoesNotCompileReverseProgram()
    {
        Re2 regexp = Re2.compile(utf8("x*"));
        int[] groups = new int[2];

        assertThat(regexp.findInto(utf8("a"), groups)).isTrue();
        assertThat(groups).containsExactly(0, 0);
        assertThat(regexp.isReverseProgramComputed()).isFalse();

        Re2 variableWidthRegexp = Re2.compile(utf8("a+"));
        assertThat(variableWidthRegexp.findInto(utf8("a"), groups)).isTrue();
        assertThat(variableWidthRegexp.isReverseProgramComputed()).isTrue();
    }

    @Test
    public void testFixedWidthMatchDoesNotCompileReverseProgram()
    {
        Re2 delimiter = Re2.compile(utf8("[,;]"));
        int[] match = new int[2];
        assertThat(delimiter.findInto(utf8("aaaaa,"), match)).isTrue();
        assertThat(match).containsExactly(5, 6);
        assertThat(delimiter.isReverseProgramComputed()).isFalse();

        Re2 capturedUnicode = Re2.compile(utf8("(\uD83D\uDCB0)"));
        int[] capturedMatch = new int[4];
        assertThat(capturedUnicode.findInto(utf8("a\uD83D\uDCB0"), capturedMatch)).isTrue();
        assertThat(capturedMatch).containsExactly(1, 5, 1, 5);
        assertThat(capturedUnicode.isReverseProgramComputed()).isFalse();

        Re2 variableWidth = Re2.compile(utf8("a+"));
        assertThat(variableWidth.findInto(utf8("aa"), match)).isTrue();
        assertThat(match).containsExactly(0, 2);
        assertThat(variableWidth.isReverseProgramComputed()).isTrue();
    }

    @Test
    public void testFixedWidthAnalysis()
    {
        assertFixedWidthMatch("a|b", "xb", 1, 2);
        assertFixedWidthMatch("ab|cd", "xcd", 1, 3);
        assertFixedWidthMatch("a{3}", "xaaa", 1, 4);
        assertFixedWidthMatch("[\uD83D\uDCB0-\uD83D\uDCB2]", "a\uD83D\uDCB1", 1, 5);

        assertVariableWidthMatch("a|bc", "xbc", 1, 3);
        assertVariableWidthMatch("a{2,3}", "xaaa", 1, 4);
        assertVariableWidthMatch(".", "\uD83D\uDCB0", 0, 4);
        assertVariableWidthMatch("[a\uD83D\uDCB0]", "\uD83D\uDCB0", 0, 4);

        Re2 latin1AnyCharacter = Re2.compile(utf8("."), Re2.Options.latin1());
        int[] latin1Match = new int[2];
        assertThat(latin1AnyCharacter.findInto(Slices.wrappedBuffer(new byte[] {(byte) 0xFF}), latin1Match)).isTrue();
        assertThat(latin1Match).containsExactly(0, 1);
        assertThat(latin1AnyCharacter.isReverseProgramComputed()).isFalse();
    }

    @Test
    public void testMinimumWidthRejectsShortInputBeforeReverseCompilation()
    {
        Re2 regexp = Re2.compile(utf8("a{32}$"));
        int[] match = new int[2];

        assertThat(regexp.findInto(utf8("a".repeat(31)), match)).isFalse();
        assertThat(regexp.isReverseProgramComputed()).isFalse();

        Re2 requiredPrefix = Re2.compile(utf8("^prefixa{32}$"));
        assertThat(requiredPrefix.findInto(utf8("prefix" + "a".repeat(31)), match)).isFalse();
        assertThat(requiredPrefix.isReverseProgramComputed()).isFalse();
    }

    // Ten thousand nested captures parse, analyze, match, and count on a 256 KiB stack.
    @Test
    public void testTenThousandNestedCapturesAreStackSafe()
            throws InterruptedException
    {
        int captureCount = 10_000;
        String nested = "(".repeat(captureCount) + "a" + ")".repeat(captureCount);
        AtomicReference<int[]> result = new AtomicReference<>();
        AtomicReference<Long> count = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread matcherThread = new Thread(null, () -> {
            try {
                Re2 regexp = Re2.compile(utf8(nested + "{2}"));
                assertThat(regexp.capturingGroupCount()).isEqualTo(captureCount);
                int[] match = new int[2];
                assertThat(regexp.findInto(utf8("aa"), match)).isTrue();
                result.set(match);

                SingleByteMatcher matcher = Re2.compile(utf8(nested)).sharedSingleByteMatcher();
                count.set(matcher == null ? -1 : matcher.count(utf8("aba")));
            }
            catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "match-length-small-stack", 256 * 1024);

        matcherThread.start();
        matcherThread.join();

        assertThat(failure.get()).isNull();
        assertThat(result.get()).containsExactly(0, 2);
        assertThat(count.get()).isEqualTo(2);
    }

    @Test
    public void testLongInputCapturesDfaSpanWithNfa()
    {
        Re2 pattern = Re2.compile(utf8("[0-9]+.(.*)"));
        Slice input = utf8("650-253-" + "0".repeat(100_000));

        // The input is past both BitState limits at the default budget, so the find runs the
        // forward and reverse DFA, and the NFA then captures the span they found.
        Prog program = pattern.forwardProgramForDiagnostics();
        assertThat(program.unanchoredBitStateTextMaxSize()).isLessThan(input.length());
        assertThat(program.anchoredBitStateTextMaxSize()).isLessThan(input.length());
        RegexpMatcher matcher = pattern.matcher(input);
        assertThat(matcher.find()).isTrue();
        assertThat(pattern.isReverseProgramComputed()).isTrue();
        assertThat(matcher.bitStateWorkspaceInitializedForDiagnostics()).isFalse();
        assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isTrue();
        assertThat(matcher.start()).isZero();
        assertThat(matcher.end()).isEqualTo(100_008);
        assertThat(matcher.start(1)).isEqualTo(4);
        assertThat(matcher.end(1)).isEqualTo(100_008);
    }

    @Test
    public void testOnePassCapturesDoNotUseDirectBitState()
    {
        // A class rather than a literal hyphen keeps the inner literal search from taking the pattern.
        Re2 pattern = Re2.compile(utf8("([a-z]+)[-+]([0-9]+)"));
        Slice input = utf8(".".repeat(8 * 1024) + "abc-123");

        assertThat(pattern.forwardProgramForDiagnostics().isOnePass()).isTrue();
        assertThat(pattern.canUseDirectBitStateCapture(pattern.forwardProgramForDiagnostics(), input.length(), 3)).isFalse();

        RegexpMatcher matcher = pattern.matcher(input);
        assertThat(matcher.find()).isTrue();
        assertThat(pattern.isReverseProgramComputed()).isTrue();
        assertThat(matcher.group(1).toStringUtf8()).isEqualTo("abc");
        assertThat(matcher.group(2).toStringUtf8()).isEqualTo("123");
    }

    @Test
    public void testDirectBitStateCaptureAdjustsOffsetsAndPreservesUnmatchedGroups()
    {
        Re2 pattern = Re2.compile(utf8("((ab|a)+)(b)?"));
        Slice input = utf8("x".repeat(4 * 1024) + "a");
        int[] groups = new int[8];

        assertThat(pattern.canUseDirectBitStateCapture(pattern.forwardProgramForDiagnostics(), input.length() - 1, 4)).isTrue();

        assertThat(pattern.matchInto(input, 1, input.length(), UNANCHORED, groups, new BitState.Workspace(), new Nfa.Workspace())).isTrue();
        assertThat(pattern.isReverseProgramComputed()).isFalse();
        assertThat(groups).containsExactly(
                4 * 1024,
                (4 * 1024) + 1,
                4 * 1024,
                (4 * 1024) + 1,
                4 * 1024,
                (4 * 1024) + 1,
                -1,
                -1);
    }

    @Test
    public void testDirectBitStateCaptureNoMatchDoesNotBuildReverseProgram()
    {
        Re2 pattern = Re2.compile(utf8("(a|ab)b"));
        int[] groups = new int[4];

        Slice input = utf8("x".repeat(4 * 1024));
        assertThat(pattern.canUseDirectBitStateCapture(pattern.forwardProgramForDiagnostics(), input.length(), 2)).isTrue();
        assertThat(pattern.matchInto(input, 0, input.length(), UNANCHORED, groups, new BitState.Workspace(), new Nfa.Workspace())).isFalse();
        assertThat(pattern.isReverseProgramComputed()).isFalse();
        assertThat(groups).containsExactly(-1, -1, -1, -1);
    }

    @Test
    public void testDirectBitStateCaptureAgreesWithNfa()
    {
        Map<String, String> suffixes = Map.of(
                "([ab]+)(b*)", "aabb",
                "((ab|a)+)(b)?", "aabab",
                "(a*)(a)", "aaa",
                "(a|ab)b", "abb",
                "(a+)(a*)", "aaa",
                "([0-9]+).(.*)", "650-253-0000");

        for (Map.Entry<String, String> testCase : suffixes.entrySet()) {
            Re2 pattern = Re2.compile(utf8(testCase.getKey()));
            Slice input = utf8("x".repeat(4 * 1024) + testCase.getValue());
            Prog program = pattern.forwardProgramForDiagnostics();
            int groupCount = pattern.capturingGroupCount() + 1;
            assertThat(pattern.canUseDirectBitStateCapture(program, input.length(), groupCount)).isTrue();

            int[] expected = new int[2 * groupCount];
            Arrays.fill(expected, -1);
            boolean expectedMatch = Nfa.search(program, input, 0, input.length(), false, Prog.MatchKind.FIRST_MATCH, expected);

            RegexpMatcher matcher = pattern.matcher(input);
            assertThat(matcher.find()).isEqualTo(expectedMatch);
            if (expectedMatch) {
                int[] actual = new int[expected.length];
                for (int group = 0; group < groupCount; group++) {
                    actual[2 * group] = matcher.start(group);
                    actual[(2 * group) + 1] = matcher.end(group);
                }
                assertThat(actual).containsExactly(expected);
            }
            assertThat(pattern.isReverseProgramComputed()).isFalse();

            matcher.reset(input);
            assertThat(matcher.find()).isEqualTo(expectedMatch);
        }
    }

    @Test
    public void testPhoneFullMatchCapturesOnEveryEngine()
    {
        // Each engine that admits a program captures the same groups of a full match, and none
        // fully matches the number with a newline after it. The dot of the last pattern can
        // take either hyphen, which keeps it off OnePass.
        Slice phone = utf8("650-253-0001");
        Slice phoneLine = utf8("650-253-0001\n");
        int[] threeGroups = {0, 12, 0, 3, 4, 7, 8, 12};
        int[] oneGroup = {0, 12, 4, 12};
        for (String pattern : List.of("([0-9]+)-([0-9]+)-([0-9]+)", "(\\d+)-(\\d+)-(\\d+)", "[0-9]+-(.*)", "[0-9]+.(.*)")) {
            Prog program = Re2BenchmarkRunner.compileProg(pattern);
            Re2 re2 = Re2BenchmarkRunner.compileRe2(pattern);
            int[] expected = pattern.startsWith("[") ? oneGroup : threeGroups;
            boolean onePass = !pattern.equals("[0-9]+.(.*)");
            assertThat(program.isOnePass()).as(pattern).isEqualTo(onePass);
            assertThat(program.canBitState()).as(pattern).isTrue();

            List<CaptureEngine> engines = new ArrayList<>(List.of(
                    (text, groups) -> Nfa.search(program, text, true, Prog.MatchKind.FULL_MATCH, groups),
                    (text, groups) -> BitState.search(program, text, true, Prog.MatchKind.FULL_MATCH, groups),
                    (text, groups) -> Backtrack.search(program, text, true, Prog.MatchKind.FULL_MATCH, groups),
                    (text, groups) -> re2.matchInto(text, CompiledPattern.Anchor.ANCHOR_BOTH, groups)));
            if (onePass) {
                engines.add((text, groups) -> OnePass.search(program, text, true, Prog.MatchKind.FULL_MATCH, groups));
            }
            for (int engine = 0; engine < engines.size(); engine++) {
                int[] groups = new int[expected.length];
                Arrays.fill(groups, Integer.MIN_VALUE);
                assertThat(engines.get(engine).search(phone, groups)).as("%s engine %s", pattern, engine).isTrue();
                assertThat(groups).as("%s engine %s", pattern, engine).containsExactly(expected);
                assertThat(engines.get(engine).search(phoneLine, new int[expected.length])).as("%s engine %s on a line", pattern, engine).isFalse();
            }
        }
    }

    @Test
    public void testUnanchoredCapturesOfRequestLines()
    {
        String requestLine = "GET /asdfhjasdhfasdlfhasdflkjasdfkljasdhflaskdjhfalksdjfhasdlkfhasdlkjfhasdljkfhadsjklf HTTP/1.1";
        Slice request = utf8(requestLine);
        int[] groups = new int[4];
        assertThat(Re2BenchmarkRunner.compileRe2("(?-s)^(?:GET|POST) +([^ ]+) HTTP").matchInto(request, UNANCHORED, groups)).isTrue();
        assertThat(request.slice(groups[2], groups[3] - groups[2]).toStringUtf8()).isEqualTo(requestLine.substring(4, requestLine.indexOf(" HTTP")));

        // A line-bound dot and a printable ASCII class each capture the whole line.
        for (String pattern : List.of("(?-s)^(.+)", "(?-s)^([ -~]+)")) {
            Arrays.fill(groups, -1);
            assertThat(Re2BenchmarkRunner.compileRe2(pattern).matchInto(request, UNANCHORED, groups)).as(pattern).isTrue();
            assertThat(groups).as(pattern).containsExactly(0, request.length(), 0, request.length());
        }

        // A phone number after eight random bytes, in either of two forms, captures both parts.
        byte[] text = Arrays.copyOf(Re2BenchmarkRunner.randomText(8), 8 + "(650) 253-0001".length());
        System.arraycopy("(650) 253-0001".getBytes(StandardCharsets.UTF_8), 0, text, 8, "(650) 253-0001".length());
        int[] phoneGroups = new int[6];
        assertThat(Re2BenchmarkRunner.compileRe2("(\\d{3}-|\\(\\d{3}\\)\\s+)(\\d{3}-\\d{4})").matchInto(Slices.wrappedBuffer(text), UNANCHORED, phoneGroups)).isTrue();
        assertThat(phoneGroups).containsExactly(8, 22, 8, 14, 14, 22);
    }

    @FunctionalInterface
    private interface CaptureEngine
    {
        boolean search(Slice text, int[] groups);
    }

    private static void assertFixedWidthMatch(String pattern, String text, int start, int end)
    {
        Re2 regexp = Re2.compile(utf8(pattern));
        int[] match = new int[2];
        assertThat(regexp.findInto(utf8(text), match)).isTrue();
        assertThat(match).containsExactly(start, end);
        assertThat(regexp.isReverseProgramComputed()).isFalse();
    }

    private static void assertVariableWidthMatch(String pattern, String text, int start, int end)
    {
        Re2 regexp = Re2.compile(utf8(pattern));
        int[] match = new int[2];
        assertThat(regexp.findInto(utf8(text), match)).isTrue();
        assertThat(match).containsExactly(start, end);
        assertThat(regexp.isReverseProgramComputed()).isTrue();
    }

    private static Slice utf8(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.UTF_8));
    }
}
