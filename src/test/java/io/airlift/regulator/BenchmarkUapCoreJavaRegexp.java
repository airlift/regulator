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

import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.regulator.TestingUapCoreParsers.Corpus;
import io.airlift.regulator.TestingUapCoreParsers.FilteredJavaRegexpParser;
import io.airlift.regulator.TestingUapCoreParsers.JavaRegexpLoopParser;
import io.airlift.regulator.TestingUapCoreParsers.JdkLoopParser;
import io.airlift.regulator.TestingUapCoreParsers.ParseSystem;
import io.airlift.regulator.TestingUapCoreParsers.ParserData;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;
import io.airlift.slice.Slice;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.airlift.regulator.Re2BenchmarkRunner.buildOptions;
import static io.airlift.regulator.TestingUapCoreParsers.parseAll;

/// The uap-core rules parsed through the Java regex language, as [TestingUapCoreParsers]
/// describes, in three systems: a [FilteredJavaRegexp] of each section; a first-match loop over
/// each rule compiled as a [JavaRegexp], a direct-capture baseline that shows what the filtered
/// collection saves; and the same loop over JDK [java.util.regex.Pattern]s, the way uap-java runs
/// the rules. The JDK has no prefilter. Every system reads `ruleSet`, the rules as written or
/// simplified.
///
/// Each system has five rows. `browserParse`, `osParse`, and `osParseUa` make one pass over
/// uap-core's browser test user agents with the browser rules, its OS test user agents with the
/// OS rules, and the browser test user agents with the OS rules, and return the
/// [fold][TestingUapCoreResult#fold(long)] of every parse. `browserBuild` and `osBuild` build the
/// section's parser from its rules in the rule set's form. The loop rows end in `Loop` and the
/// JDK rows in `Jdk`. The JVM's native-access setting, not this class, decides whether Regulator
/// keeps its DFA tables in native memory.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 7, time = 1)
public class BenchmarkUapCoreJavaRegexp
{
    @State(Scope.Thread)
    public static class FilteredData
            extends ParserData<Slice, FilteredJavaRegexpParser>
    {
        @Param
        RuleSet ruleSet;

        @Setup
        public void setup()
        {
            load(ruleSet, FilteredJavaRegexpParser::new, Corpus::utf8Texts);
        }
    }

    @State(Scope.Thread)
    public static class LoopData
            extends ParserData<Slice, JavaRegexpLoopParser>
    {
        @Param
        RuleSet ruleSet;

        @Setup
        public void setup()
        {
            load(ruleSet, JavaRegexpLoopParser::new, Corpus::utf8Texts);
        }
    }

    @State(Scope.Thread)
    public static class JdkData
            extends ParserData<String, JdkLoopParser>
    {
        @Param
        RuleSet ruleSet;

        @Setup
        public void setup()
        {
            load(ruleSet, JdkLoopParser::new, Corpus::stringTexts);
        }
    }

    @Benchmark
    public long browserParse(FilteredData data)
    {
        return parseAll(data.browserParser, data.browserResult, data.uaTexts);
    }

    @Benchmark
    public long osParse(FilteredData data)
    {
        return parseAll(data.osParser, data.osResult, data.osTexts);
    }

    @Benchmark
    public long osParseUa(FilteredData data)
    {
        return parseAll(data.osParser, data.osResult, data.uaTexts);
    }

    @Benchmark
    public FilteredJavaRegexpParser browserBuild(FilteredData data)
    {
        return new FilteredJavaRegexpParser(Section.USER_AGENT, data.browserRules);
    }

    @Benchmark
    public FilteredJavaRegexpParser osBuild(FilteredData data)
    {
        return new FilteredJavaRegexpParser(Section.OS, data.osRules);
    }

    @Benchmark
    public long browserParseLoop(LoopData data)
    {
        return parseAll(data.browserParser, data.browserResult, data.uaTexts);
    }

    @Benchmark
    public long osParseLoop(LoopData data)
    {
        return parseAll(data.osParser, data.osResult, data.osTexts);
    }

    @Benchmark
    public long osParseUaLoop(LoopData data)
    {
        return parseAll(data.osParser, data.osResult, data.uaTexts);
    }

    @Benchmark
    public JavaRegexpLoopParser browserBuildLoop(LoopData data)
    {
        return new JavaRegexpLoopParser(Section.USER_AGENT, data.browserRules);
    }

    @Benchmark
    public JavaRegexpLoopParser osBuildLoop(LoopData data)
    {
        return new JavaRegexpLoopParser(Section.OS, data.osRules);
    }

    @Benchmark
    public long browserParseJdk(JdkData data)
    {
        return parseAll(data.browserParser, data.browserResult, data.uaTexts);
    }

    @Benchmark
    public long osParseJdk(JdkData data)
    {
        return parseAll(data.osParser, data.osResult, data.osTexts);
    }

    @Benchmark
    public long osParseUaJdk(JdkData data)
    {
        return parseAll(data.osParser, data.osResult, data.uaTexts);
    }

    @Benchmark
    public JdkLoopParser browserBuildJdk(JdkData data)
    {
        return new JdkLoopParser(Section.USER_AGENT, data.browserRules);
    }

    @Benchmark
    public JdkLoopParser osBuildJdk(JdkData data)
    {
        return new JdkLoopParser(Section.OS, data.osRules);
    }

    /// Sets up each system's state for `ruleSet` as JMH does and returns the systems in the order
    /// filtered, loop, JDK, for tests and the native inputs.
    static List<ParseSystem<?, ?>> systemsForTesting(RuleSet ruleSet)
    {
        BenchmarkUapCoreJavaRegexp benchmark = new BenchmarkUapCoreJavaRegexp();
        FilteredData filtered = new FilteredData();
        filtered.ruleSet = ruleSet;
        filtered.setup();
        LoopData loop = new LoopData();
        loop.ruleSet = ruleSet;
        loop.setup();
        JdkData jdk = new JdkData();
        jdk.ruleSet = ruleSet;
        jdk.setup();
        return List.of(
                new ParseSystem<>("FilteredJavaRegexp", filtered, operation -> switch (operation) {
                    case BROWSER_PARSE -> benchmark.browserParse(filtered);
                    case OS_PARSE -> benchmark.osParse(filtered);
                    case OS_PARSE_UA -> benchmark.osParseUa(filtered);
                    case BROWSER_BUILD, OS_BUILD -> throw new IllegalArgumentException("not a parse: " + operation);
                }, section -> switch (section) {
                    case USER_AGENT -> benchmark.browserBuild(filtered);
                    case OS -> benchmark.osBuild(filtered);
                }),
                new ParseSystem<>("JavaRegexp loop", loop, operation -> switch (operation) {
                    case BROWSER_PARSE -> benchmark.browserParseLoop(loop);
                    case OS_PARSE -> benchmark.osParseLoop(loop);
                    case OS_PARSE_UA -> benchmark.osParseUaLoop(loop);
                    case BROWSER_BUILD, OS_BUILD -> throw new IllegalArgumentException("not a parse: " + operation);
                }, section -> switch (section) {
                    case USER_AGENT -> benchmark.browserBuildLoop(loop);
                    case OS -> benchmark.osBuildLoop(loop);
                }),
                new ParseSystem<>("JDK Pattern loop", jdk, operation -> switch (operation) {
                    case BROWSER_PARSE -> benchmark.browserParseJdk(jdk);
                    case OS_PARSE -> benchmark.osParseJdk(jdk);
                    case OS_PARSE_UA -> benchmark.osParseUaJdk(jdk);
                    case BROWSER_BUILD, OS_BUILD -> throw new IllegalArgumentException("not a parse: " + operation);
                }, section -> switch (section) {
                    case USER_AGENT -> benchmark.browserBuildJdk(jdk);
                    case OS -> benchmark.osBuildJdk(jdk);
                }));
    }

    public static void main(String[] args)
            throws Exception
    {
        Options options = buildOptions(BenchmarkUapCoreJavaRegexp.class, args);
        new Runner(options).run();
    }
}
