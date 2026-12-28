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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;

public class TestCompiler
{
    // The class compiles to 67 instructions before flattening.
    private static final long MINIMUM_PROGRAM_MEMORY = Compiler.PROGRAM_OVERHEAD_BYTES + 67L * Compiler.UNFLATTENED_INSTRUCTION_BYTES;

    @Test
    public void testLargeLiteralAlternationUsesDominatorFreeRoute()
    {
        String utf8Pattern = largeAlternation("ab", "a", "δelta", "δ");

        // Pinned re2_golden reports group zero at 1:3: the earlier "ab" branch wins over "a".
        assertThat(usesDominatorFreeRoute(utf8Slice(utf8Pattern), Re2.Options.defaults())).isTrue();
        Re2 utf8 = Re2.compile(utf8Slice(utf8Pattern));
        assertFirstMatch(utf8, utf8Slice("zabz"), 1, 3);

        String latin1Pattern = largeAlternation("\\xFF", "\\xFFx", "alpha", "alphabet");
        // Pinned re2_golden reports group zero at 1:2 for the Latin-1 byte FF branch.
        assertThat(usesDominatorFreeRoute(utf8Slice(latin1Pattern), Re2.Options.latin1())).isTrue();
        Re2 latin1 = Re2.compile(
                utf8Slice(latin1Pattern),
                Re2.Options.latin1());
        assertFirstMatch(latin1, wrappedBuffer(new byte[] {0, (byte) 0xFF, 'x'}), 1, 2);
    }

    @Test
    public void testSmallAndNullableContinuationPatternsUseUpstreamRoute()
    {
        assertThat(usesDominatorFreeRoute(utf8Slice("ab|a"), Re2.Options.defaults())).isFalse();

        String nullableContinuation = largeAlternation("(?:a|)b", "cab");
        assertThat(usesDominatorFreeRoute(utf8Slice(nullableContinuation), Re2.Options.defaults())).isFalse();

        String folded = largeAlternation("alpha", "beta");
        Re2.Options foldedOptions = Re2.Options.defaults().setCaseSensitive(false);
        assertThat(usesDominatorFreeRoute(utf8Slice(folded), foldedOptions)).isFalse();

        String repeated = largeAlternation("a+", "beta");
        assertThat(usesDominatorFreeRoute(utf8Slice(repeated), Re2.Options.defaults())).isFalse();
    }

    @Test
    public void testDominatorFreeProgramsAreIdenticalToUpstreamFlattening()
    {
        List<String> patterns = List.of(
                "ab|a",
                "a|ab",
                "alpha|alpine|beta|betamax",
                "a|b|c|x|y|z",
                "δelta|δ|βeta",
                "prefix|prefix-long|presto|present");
        for (String pattern : patterns) {
            assertFlatteningIdentical(utf8Slice(pattern), Re2.Options.defaults(), false);
            assertFlatteningIdentical(utf8Slice(pattern), Re2.Options.defaults(), true);
        }
        assertFlatteningIdentical(utf8Slice("\\xFFx|\\xFF|alpha"), Re2.Options.latin1(), false);
        assertFlatteningIdentical(utf8Slice("\\xFFx|\\xFF|alpha"), Re2.Options.latin1(), true);

        String largeUtf8Pattern = largeAlternation("ab", "a", "δelta", "δ");
        assertFlatteningIdentical(utf8Slice(largeUtf8Pattern), Re2.Options.defaults(), false);
        assertFlatteningIdentical(utf8Slice(largeUtf8Pattern), Re2.Options.defaults(), true);

        String largeLatin1Pattern = largeAlternation("\\xFF", "\\xFFx", "alpha", "alphabet");
        assertFlatteningIdentical(utf8Slice(largeLatin1Pattern), Re2.Options.latin1(), false);
        assertFlatteningIdentical(utf8Slice(largeLatin1Pattern), Re2.Options.latin1(), true);
    }

    /// The dominator pass skips the predecessors of an instruction that is already a root, so
    /// optional repeats that all skip to one shared root scan linearly.
    @Test
    public void testDominatorPassSkipsSharedRoots()
    {
        // The simplifier coalesces the optional repeats into one long repeat, whose nested
        // optional elements all skip to one shared instruction.
        Slice pattern = utf8Slice("a?".repeat(10_000));
        Re2.Options options = Re2.Options.defaults();
        Regexp parsed = RegexpParser.parse(pattern, options.parseFlags()).regexp();
        // The repeats still coalesce, so the program keeps its shared instruction.
        assertThat(Simplifier.Coalescer.coalesce(parsed, CaseFolding.RE2)).isNotSameAs(parsed);
        Regexp normalized = Simplifier.simplify(parsed, CaseFolding.RE2);
        long forwardMemory = options.maxMemory() - (options.maxMemory() / 3);
        Prog program = Compiler.compileNormalizedForBenchmark(
                normalized,
                false,
                forwardMemory,
                Compiler.CompileStage.OPTIMIZED);
        int programSize = program.size();

        Prog.FlattenStructure structure = program.flattenForTesting();

        // Each alternation adds itself to the predecessor lists of its two outs, so the lists
        // hold at most twice the program size in edges, and this shape scans fewer than that.
        // Rescanning the shared instruction from every root that reaches it reads about 10,000
        // squared edges here.
        assertThat(structure.dominatorEdgesScanned()).isLessThanOrEqualTo(2L * programSize);
    }

    @Test
    @Timeout(value = 5, threadMode = SEPARATE_THREAD)
    public void testCompilingRepeatedUtf8DotIsLinear()
    {
        // This used to hang while compiling "^.........$" (nine dots) in UTF-8 mode.
        for (String pattern : List.of("^.$", "^..$", "^...$", "^....$", "^.........$")) {
            Prog program = Compiler.compile(RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL).regexp(), false, 0);
            assertThat(program.size()).as(pattern).isGreaterThan(0);
        }
    }

    @Test
    public void testUnicodeCharacterClassMemoryBudget()
    {
        Regexp regexp = unicodeCharacterClass();

        for (boolean reversed : new boolean[] {false, true}) {
            assertThatThrownBy(() -> Compiler.compile(regexp, reversed, MINIMUM_PROGRAM_MEMORY - 1))
                    .isInstanceOf(RegexpCompileMemoryLimitException.class);
            assertThat(Compiler.compile(regexp, reversed, MINIMUM_PROGRAM_MEMORY).size()).isEqualTo(44);
        }
    }

    @Test
    public void testCountedRepetitionCompilesWithoutLoop()
    {
        // A counted repetition compiles without a loop, so in a longest-match reverse search of a
        // program that cannot match empty, no state matches on a self-loop.
        Prog counted = Compiler.compile(RegexpParser.parse(utf8Slice("(?s:.){1,12}"), Regexp.LIKE_PERL).regexp(), true, 0);
        Prog repeated = Compiler.compile(RegexpParser.parse(utf8Slice("(?s:.)+"), Regexp.LIKE_PERL).regexp(), true, 0);

        assertThat(counted.hasLoop()).isFalse();
        assertThat(repeated.hasLoop()).isTrue();
        // A Java count of a body that can match empty stays counted, and an unbounded one loops on
        // its last copy.
        assertThat(JavaRegexp.compile(utf8Slice("(?:a?b?){2,}c")).forwardProgramForDiagnostics().hasLoop()).isTrue();
    }

    private static String largeAlternation(String... leadingAlternatives)
    {
        StringBuilder pattern = new StringBuilder();
        for (String alternative : leadingAlternatives) {
            if (!pattern.isEmpty()) {
                pattern.append('|');
            }
            pattern.append(alternative);
        }
        for (int index = 0; index < 4096; index++) {
            pattern.append('|').append("padding").append(index);
        }
        return pattern.toString();
    }

    private static void assertFirstMatch(Re2 pattern, Slice input, int expectedStart, int expectedEnd)
    {
        RegexpMatcher matcher = pattern.genericGroupZeroMatcherForDiagnostics(input);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isEqualTo(expectedStart);
        assertThat(matcher.end()).isEqualTo(expectedEnd);
    }

    private static void assertFlatteningIdentical(Slice pattern, Re2.Options options, boolean reversed)
    {
        Regexp parsed = RegexpParser.parse(pattern, options.parseFlags()).regexp();
        Regexp normalized = Simplifier.simplify(parsed, CaseFolding.RE2);
        long forwardMemory = options.maxMemory() - (options.maxMemory() / 3);
        Prog control = Compiler.compileNormalizedForBenchmark(
                normalized,
                reversed,
                forwardMemory,
                Compiler.CompileStage.OPTIMIZED);
        Prog candidate = Compiler.compileNormalizedForBenchmark(
                normalized,
                reversed,
                forwardMemory,
                Compiler.CompileStage.OPTIMIZED);

        Prog.FlattenStructure controlStructure = control.flattenForTesting();
        Prog.FlattenStructure candidateStructure = candidate.flattenForTesting(true);
        control.computeByteMap(true);
        candidate.computeByteMap(true);

        assertThat(controlStructure.finalRootCount())
                .as(pattern.toStringUtf8())
                .isEqualTo(controlStructure.successorRootCount());
        assertThat(candidateStructure.finalRootCount())
                .as(pattern.toStringUtf8())
                .isEqualTo(controlStructure.finalRootCount());
        assertThat(candidate.dump()).as(pattern.toStringUtf8()).isEqualTo(control.dump());
        assertThat(candidate.dumpUnanchored()).as(pattern.toStringUtf8()).isEqualTo(control.dumpUnanchored());
        assertThat(candidate.dumpByteMap()).as(pattern.toStringUtf8()).isEqualTo(control.dumpByteMap());
        assertThat(candidate.getInstCount()).containsExactly(control.getInstCount());
        assertThat(candidate.listCount()).isEqualTo(control.listCount());
        assertThat(Compiler.estimatedProgramMemory(candidate)).isEqualTo(Compiler.estimatedProgramMemory(control));
    }

    private static boolean usesDominatorFreeRoute(Slice pattern, Re2.Options options)
    {
        Regexp parsed = RegexpParser.parse(pattern, options.parseFlags()).regexp();
        Regexp normalized = Simplifier.simplify(parsed, CaseFolding.RE2);
        long forwardMemory = options.maxMemory() - (options.maxMemory() / 3);
        Prog optimized = Compiler.compileNormalizedForBenchmark(
                normalized,
                false,
                forwardMemory,
                Compiler.CompileStage.OPTIMIZED);
        return Compiler.shouldSkipDominatorPass(normalized, false, optimized.size());
    }

    private static Regexp unicodeCharacterClass()
    {
        RuneRange[] ranges = {
                new RuneRange(0x80, 0xBF),
                new RuneRange(0x100, 0x17F),
                new RuneRange(0x180, 0x24F),
                new RuneRange(0x370, 0x3FF),
                new RuneRange(0x400, 0x4FF),
                new RuneRange(0x500, 0x52F),
                new RuneRange(0x590, 0x5FF),
                new RuneRange(0x600, 0x6FF),
                new RuneRange(0x900, 0x97F),
                new RuneRange(0x3040, 0x309F),
                new RuneRange(0x30A1, 0x30FF),
                new RuneRange(0x4E00, 0x9FFF),
                new RuneRange(0x10000, 0x100FF),
                new RuneRange(0x10400, 0x1044F),
                new RuneRange(0x1F300, 0x1F5FF),
                new RuneRange(0x20000, 0x2A6DF),
        };
        int runeCount = 0;
        for (RuneRange range : ranges) {
            runeCount += range.high() - range.low() + 1;
        }
        return Regexp.charClass(Regexp.LIKE_PERL, new CharClass(false, runeCount, ranges));
    }
}
