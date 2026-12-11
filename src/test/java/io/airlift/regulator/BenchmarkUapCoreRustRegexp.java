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
import io.airlift.regulator.TestingUapCoreParsers.FilteredRustRegexpParser;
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

/// The uap-core rules parsed through the Rust regex language, as [TestingUapCoreParsers]
/// describes, with a [FilteredRustRegexp] of each section. Its comparator is the `regex-filtered`
/// crate, run outside Maven from the native inputs [UapCoreNativeInputs] writes. The system reads
/// `ruleSet`, the rules as written or simplified.
///
/// `browserParse`, `osParse`, and `osParseUa` make one pass over uap-core's browser test user
/// agents with the browser rules, its OS test user agents with the OS rules, and the browser test
/// user agents with the OS rules, and return the [fold][TestingUapCoreResult#fold(long)] of every
/// parse. `browserBuild` and `osBuild` build the section's parser from its rules in the rule set's
/// form. The JVM's native-access setting, not this class, decides whether Regulator keeps its DFA
/// tables in native memory.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 7, time = 1)
public class BenchmarkUapCoreRustRegexp
{
    @State(Scope.Thread)
    public static class FilteredData
            extends ParserData<Slice, FilteredRustRegexpParser>
    {
        @Param
        RuleSet ruleSet;

        @Setup
        public void setup()
        {
            load(ruleSet, FilteredRustRegexpParser::new, Corpus::utf8Texts);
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
    public FilteredRustRegexpParser browserBuild(FilteredData data)
    {
        return new FilteredRustRegexpParser(Section.USER_AGENT, data.browserRules);
    }

    @Benchmark
    public FilteredRustRegexpParser osBuild(FilteredData data)
    {
        return new FilteredRustRegexpParser(Section.OS, data.osRules);
    }

    /// Sets up the system's state for `ruleSet` as JMH does and returns the system, for tests and
    /// the native inputs.
    static List<ParseSystem<?, ?>> systemsForTesting(RuleSet ruleSet)
    {
        BenchmarkUapCoreRustRegexp benchmark = new BenchmarkUapCoreRustRegexp();
        FilteredData filtered = new FilteredData();
        filtered.ruleSet = ruleSet;
        filtered.setup();
        return List.of(
                new ParseSystem<>("FilteredRustRegexp", filtered, operation -> switch (operation) {
                    case BROWSER_PARSE -> benchmark.browserParse(filtered);
                    case OS_PARSE -> benchmark.osParse(filtered);
                    case OS_PARSE_UA -> benchmark.osParseUa(filtered);
                    case BROWSER_BUILD, OS_BUILD -> throw new IllegalArgumentException("not a parse: " + operation);
                }, section -> switch (section) {
                    case USER_AGENT -> benchmark.browserBuild(filtered);
                    case OS -> benchmark.osBuild(filtered);
                }));
    }

    public static void main(String[] args)
            throws Exception
    {
        Options options = buildOptions(BenchmarkUapCoreRustRegexp.class, args);
        new Runner(options).run();
    }
}
