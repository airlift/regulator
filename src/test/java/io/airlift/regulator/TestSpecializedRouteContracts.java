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

import java.util.List;

import static io.airlift.regulator.TestScanPlan.disableOrdinaryEngine;
import static io.airlift.slice.Slices.utf8Slice;
import static org.assertj.core.api.Assertions.assertThat;

/// Which shapes each specialized matcher takes, what its plan costs the DFA budget, and that a
/// specialized route runs without the general engine's automata.
public class TestSpecializedRouteContracts
{
    @Test
    public void testSingleByteMatcherRejectsWiderShapes()
    {
        List<String> patterns = List.of(
                "",
                "a*",
                "a?",
                "a+",
                "ab",
                "a|",
                "^a",
                "a$",
                "\\ba\\b",
                ".",
                "é",
                "[\\x{80}-\\x{ff}]",
                "^ab[,;]");

        for (String pattern : patterns) {
            Re2 re2 = Re2.compile(utf8Slice(pattern));
            assertThat(re2.sharedSingleByteMatcher()).as(pattern).isNull();
        }
    }

    @Test
    public void testWholeInputCaptureEligibility()
    {
        for (String expression : List.of("(?s)^((.*)()()($))", "(?s)\\A(()(.*)())\\z", "(?s)(^(()).*(())$)")) {
            assertThat(analyzeWholeInputCapture(expression)).as(expression).isNotNull();
        }
        for (String expression : List.of("^((.*)()()($))", "(?s)^((.*?)()()($))", "(?sm)^((.*)()()($))", "(?s)(.*)$", "(?s)^(.*)", "(?s)^(.*)(.*)$", "(?s)^((.)*)$", "(?s)^(.*)x$", "(?s)^((.*)?)$", "(?s)^.*$")) {
            assertThat(analyzeWholeInputCapture(expression)).as(expression).isNull();
        }
    }

    @Test
    public void testWordRunEligibility()
    {
        for (String pattern : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "(?U)\\b[a-z]+\\b", "(?i)\\b[a-z]+\\b", "\\b\\w{12,}\\b", "\\b[a-z]{2,4}\\b")) {
            assertThat(analyzeWordRun(pattern)).as(pattern).isNotNull();
        }
        for (String pattern : List.of("(?U)\\b\\w+\\b", "\\b\\w+?\\b", "\\B\\w+\\b", "\\b(\\w+)\\b", "\\b[a-z!]+\\b", "\\b\\w*\\b", "\\b\\w+", "\\b\\w{0,3}\\b", "\\b\\w{2,}?\\b")) {
            assertThat(analyzeWordRun(pattern)).as(pattern).isNull();
        }
    }

    @Test
    public void testWordRunAsciiBoundaryEligibility()
    {
        for (String pattern : List.of("\\b\\w+\\b", "\\b[a-z]+\\b", "\\b\\w{25,}\\b", "\\b[0-9A-Za-z_]{12,}\\b")) {
            assertThat(analyzeWordRun(RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL))).as("re2 %s", pattern).isNotNull();
            for (boolean bytes : new boolean[] {false, true}) {
                RustRegexp.Options options = RustRegexp.Options.defaults().setBytes(bytes).setUnicode(false);
                assertThat(analyzeWordRun(RustRegexpParser.parse(utf8Slice(pattern), options.syntaxFlags(), options.nestLimit()))).as("rust bytes %s %s", bytes, pattern).isNotNull();
            }
        }
        Slice caseInsensitive = utf8Slice("(?i)\\b[a-z]+\\b");
        // In UTF-8, RE2's (?i)[a-z] folds to the Kelvin sign and the long s, so only Rust's ASCII fold is a word run.
        assertThat(analyzeWordRun(RegexpParser.parse(caseInsensitive, Regexp.LIKE_PERL))).as("re2").isNull();
        assertThat(analyzeWordRun(RegexpParser.parse(caseInsensitive, Regexp.LIKE_PERL | Regexp.LATIN1))).as("re2 latin1").isNotNull();
        for (boolean bytes : new boolean[] {false, true}) {
            RustRegexp.Options options = RustRegexp.Options.defaults().setBytes(bytes).setUnicode(false);
            assertThat(analyzeWordRun(RustRegexpParser.parse(caseInsensitive, options.syntaxFlags(), options.nestLimit()))).as("rust bytes %s", bytes).isNotNull();
        }
        for (String pattern : List.of("\\B\\w+\\b", "\\b\\w+?\\b", "\\b(\\w+)\\b", "\\b[a-z!]+\\b")) {
            assertThat(analyzeWordRun(RegexpParser.parse(utf8Slice(pattern), Regexp.LIKE_PERL))).as("re2 %s", pattern).isNull();
        }
        RustRegexp.Options options = RustRegexp.Options.defaults().setBytes(true).setUnicode(false);
        for (String pattern : List.of("\\b{start}\\w+\\b{end}", "\\b{start-half}\\w+\\b{end-half}")) {
            assertThat(analyzeWordRun(RustRegexpParser.parse(utf8Slice(pattern), options.syntaxFlags(), options.nestLimit()))).as("rust %s", pattern).isNull();
        }
    }

    @Test
    public void testWordRunRustUnicodeBoundaryEligibility()
    {
        for (boolean bytes : new boolean[] {false, true}) {
            RustRegexp.Options options = RustRegexp.Options.defaults().setBytes(bytes);
            ParseResult parsed = RustRegexpParser.parse(utf8Slice("\\b[a-z]+\\b"), options.syntaxFlags(), options.nestLimit());
            Prog program = Compiler.compile(parsed.regexp(), false, Re2.Options.DEFAULT_MAX_MEMORY);
            assertThat(WordRunMatcher.analyze(parsed.regexp(), program)).as("bytes %s", bytes).isNotNull();
        }
    }

    @Test
    public void testRetainedPlansUseForwardBudget()
    {
        // A retained plan's size comes out of the forward program's DFA budget.
        int flags = JavaRegexp.Options.defaults().parseFlags();
        long maxMemory = Re2.Options.DEFAULT_MAX_MEMORY;

        Slice wholeInput = utf8Slice("(?s)^((.*)()()($))");
        ParseResult parsed = JavaRegexpParser.parse(wholeInput, flags);
        Prog control = Compiler.compile(parsed.regexp(), false, maxMemory - maxMemory / 3);
        WholeInputCapturePlan wholeInputPlan = WholeInputCapturePlan.analyze(parsed.regexp(), parsed.capturingGroupCount());
        assertThat(Re2.compileParsed(wholeInput, parsed, flags, maxMemory).forwardProgramForDiagnostics().dfaMemory())
                .isEqualTo(control.dfaMemory() - wholeInputPlan.estimatedRetainedSize());

        Slice wordRun = utf8Slice("\\b\\w+\\b");
        parsed = JavaRegexpParser.parse(wordRun, flags);
        control = Compiler.compile(parsed.regexp(), false, maxMemory - maxMemory / 3);
        WordRunMatcher wordRunPlan = WordRunMatcher.analyze(parsed.regexp(), control);
        assertThat(Re2.compileParsed(wordRun, parsed, flags, maxMemory).forwardProgramForDiagnostics().dfaMemory())
                .isEqualTo(control.dfaMemory() - wordRunPlan.estimatedRetainedSize());
    }

    @Test
    public void testRepeatedClassCountAvoidsDfaConstruction()
    {
        Slice expression = utf8Slice("[a-q][^u-z]{80}x");
        int flags = JavaRegexp.Options.defaults().parseFlags();
        ParseResult parsed = JavaRegexpParser.parse(expression, flags);
        Slice input = utf8Slice("b".repeat(100_000) + "x");
        // RE2's Latin-1 mode and Rust's byte mode read [^u-z] one byte per character.
        for (CompiledPattern pattern : List.of(
                Re2.compileParsed(expression, parsed, flags),
                Re2.compile(expression, Re2.Options.latin1()),
                RustRegexp.compile(expression, RustRegexp.Options.bytes().setUnicode(false)))) {
            assertThat(pattern.count(input)).isEqualTo(1);
            assertThat(pattern.forwardProgramForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.FIRST_MATCH)).isNull();
        }
    }

    @Test
    public void testWholeInputCaptureAvoidsAutomatonWorkspace()
    {
        String value = "abcδ💰\n".repeat(100_000);
        RegexpMatcher matcher = JavaRegexp.compile(utf8Slice("(?s)^((.*)()()($))")).matcher(utf8Slice(value));
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start(2)).isZero();
        assertThat(matcher.end(2)).isEqualTo(utf8Slice(value).length());
        assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
    }

    @Test
    public void testWordRunAvoidsAutomatonWorkspace()
    {
        // JDK finds the first complete ASCII word at 0:4, even with later Unicode input.
        RegexpMatcher matcher = JavaRegexp.compile(utf8Slice("\\b\\w+\\b"))
                .matcher(utf8Slice("word ".repeat(200_000) + "é"));
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.start()).isZero();
        assertThat(matcher.end()).isEqualTo(4);
        assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).isFalse();
    }

    @Test
    public void testWordRunMatcherIterationTakesPlan()
    {
        // Matcher iteration skips the DFA group-zero cursor, and with the ordinary engine
        // disabled it finds these only through the word-run plan.
        for (String expression : List.of("\\b\\w+\\b", "\\b[a-z]{2,4}\\b")) {
            for (CompiledPattern pattern : List.of(Re2.compile(utf8Slice(expression)), RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.defaults().setUnicode(false)))) {
                String description = pattern.getClass().getSimpleName() + " " + expression;
                assertThat(pattern.createGroupZeroForwardCursor()).as(description).isNull();
                disableOrdinaryEngine(pattern);
                RegexpMatcher matcher = pattern.matcher(utf8Slice("!ab cdef?"));
                assertThat(matcher.find()).as(description).isTrue();
                assertThat(matcher.start()).as(description).isEqualTo(1);
                assertThat(matcher.end()).as(description).isEqualTo(3);
                assertThat(matcher.find()).as(description).isTrue();
                assertThat(matcher.start()).as(description).isEqualTo(4);
                assertThat(matcher.end()).as(description).isEqualTo(8);
                assertThat(matcher.find()).as(description).isFalse();
            }
        }
    }

    private static WholeInputCapturePlan analyzeWholeInputCapture(String expression)
    {
        ParseResult parsed = JavaRegexpParser.parse(utf8Slice(expression), JavaRegexp.Options.defaults().parseFlags());
        return WholeInputCapturePlan.analyze(parsed.regexp(), parsed.capturingGroupCount());
    }

    private static WordRunMatcher analyzeWordRun(String pattern)
    {
        return analyzeWordRun(JavaRegexpParser.parse(utf8Slice(pattern), JavaRegexp.Options.defaults().parseFlags()));
    }

    private static WordRunMatcher analyzeWordRun(ParseResult parsed)
    {
        Prog program = Compiler.compile(parsed.regexp(), false, Re2.Options.DEFAULT_MAX_MEMORY);
        return WordRunMatcher.analyze(parsed.regexp(), program);
    }
}
