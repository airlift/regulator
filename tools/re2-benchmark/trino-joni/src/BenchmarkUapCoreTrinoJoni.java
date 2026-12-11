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
package io.trino.operator.scalar;

import io.airlift.regulator.TestingUapCoreParser.Rule;
import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.regulator.TestingUapCoreParsers.Corpus;
import io.airlift.regulator.TestingUapCoreResult;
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

import java.util.List;
import java.util.concurrent.TimeUnit;

/// The Joni comparator of Regulator's `BenchmarkUapCoreTrinoRegexp`: the uap-core rules parsed by
/// a [UapCoreTrinoJoniParser], a Joni first-match loop, with the same `ruleSet` parameter and
/// rows. Joni has no prefilter; this is how a Trino-style application runs the rules on Joni.
///
/// `browserParse`, `osParse`, and `osParseUa` make one pass over uap-core's browser test user
/// agents with the browser rules, its OS test user agents with the OS rules, and the browser test
/// user agents with the OS rules, each parse written into the thread's reused result storage, and
/// return the fold of every parse, as the Regulator rows do. `browserBuild` and `osBuild` build
/// the section's parser from its rules. The rules and texts come from Regulator's uap-core test
/// helpers, as the Regulator rows read them.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 7, time = 1)
public class BenchmarkUapCoreTrinoJoni
{
    @State(Scope.Thread)
    public static class BenchmarkData
    {
        @Param
        RuleSet ruleSet;

        List<Rule> browserRules;
        List<Rule> osRules;
        UapCoreTrinoJoniParser browserParser;
        UapCoreTrinoJoniParser osParser;
        TestingUapCoreResult<Slice> browserResult;
        TestingUapCoreResult<Slice> osResult;
        Slice[] uaTexts;
        Slice[] osTexts;

        @Setup
        public void setup()
        {
            browserRules = ruleSet.rules(Section.USER_AGENT);
            osRules = ruleSet.rules(Section.OS);
            browserParser = new UapCoreTrinoJoniParser(browserRules);
            osParser = new UapCoreTrinoJoniParser(osRules);
            browserResult = browserParser.newResult();
            osResult = osParser.newResult();
            uaTexts = Corpus.TEST_UA.utf8Texts();
            osTexts = Corpus.TEST_OS.utf8Texts();
        }

        public void setRuleSet(RuleSet ruleSet)
        {
            this.ruleSet = ruleSet;
        }
    }

    @Benchmark
    public long browserParse(BenchmarkData data)
    {
        return data.browserParser.parseAll(data.uaTexts, data.browserResult);
    }

    @Benchmark
    public long osParse(BenchmarkData data)
    {
        return data.osParser.parseAll(data.osTexts, data.osResult);
    }

    @Benchmark
    public long osParseUa(BenchmarkData data)
    {
        return data.osParser.parseAll(data.uaTexts, data.osResult);
    }

    @Benchmark
    public UapCoreTrinoJoniParser browserBuild(BenchmarkData data)
    {
        return new UapCoreTrinoJoniParser(data.browserRules);
    }

    @Benchmark
    public UapCoreTrinoJoniParser osBuild(BenchmarkData data)
    {
        return new UapCoreTrinoJoniParser(data.osRules);
    }
}
