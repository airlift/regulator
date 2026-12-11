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

import io.airlift.regulator.BenchmarkUapCoreTrinoRegexp;
import io.airlift.regulator.TestingUapCoreParsers.Operation;
import io.airlift.regulator.TestingUapCoreParsers.ParseSystem;
import io.airlift.regulator.TestingUapCoreResult;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;
import io.airlift.slice.Slice;

import java.util.ArrayList;
import java.util.List;

/// Checks that [BenchmarkUapCoreTrinoJoni] parses as Regulator's `BenchmarkUapCoreTrinoRegexp`
/// systems do: for each rule set and parse operation, the canonical line of every text equals each
/// Regulator system's, and the timed pass returns the fold of those parses. After each timed pass,
/// the verifier parses every text again into the same storage, so storage that goes wrong on a
/// second pass is rejected. The parser each build operation builds must parse its section's own
/// test file as Regulator does too.
public final class UapCoreTrinoJoniVerifier
{
    // Joni must parse as each of the Trino page's systems; an empty or shrunken list would verify
    // nothing.
    private static final List<String> REGULATOR_SYSTEMS = List.of("FilteredTrinoRegexp", "TrinoRegexp loop");

    private UapCoreTrinoJoniVerifier() {}

    public static void main(String[] args)
    {
        BenchmarkUapCoreTrinoJoni benchmark = new BenchmarkUapCoreTrinoJoni();
        int parseCount = 0;
        for (RuleSet ruleSet : RuleSet.values()) {
            BenchmarkUapCoreTrinoJoni.BenchmarkData data = new BenchmarkUapCoreTrinoJoni.BenchmarkData();
            data.setRuleSet(ruleSet);
            data.setup();
            List<ParseSystem<?, ?>> regulator = BenchmarkUapCoreTrinoRegexp.systemsForTesting(ruleSet);
            List<String> names = regulator.stream().map(ParseSystem::name).toList();
            if (!names.equals(REGULATOR_SYSTEMS)) {
                throw new AssertionError("%s Regulator systems are %s, not %s".formatted(ruleSet, names, REGULATOR_SYSTEMS));
            }

            parseCount += verifyParse(ruleSet, Operation.BROWSER_PARSE, regulator, data.browserParser, data.browserResult, data.uaTexts, benchmark.browserParse(data));
            parseCount += verifyParse(ruleSet, Operation.OS_PARSE, regulator, data.osParser, data.osResult, data.osTexts, benchmark.osParse(data));
            parseCount += verifyParse(ruleSet, Operation.OS_PARSE_UA, regulator, data.osParser, data.osResult, data.uaTexts, benchmark.osParseUa(data));
            UapCoreTrinoJoniParser browserBuild = benchmark.browserBuild(data);
            verifyLines(ruleSet, Operation.BROWSER_PARSE, "build", regulator, parse(browserBuild, browserBuild.newResult(), data.uaTexts));
            UapCoreTrinoJoniParser osBuild = benchmark.osBuild(data);
            verifyLines(ruleSet, Operation.OS_PARSE, "build", regulator, parse(osBuild, osBuild.newResult(), data.osTexts));
        }
        System.out.println("Verified %s uap-core Joni parses over %s rule sets against Regulator".formatted(parseCount, RuleSet.values().length));
    }

    private static int verifyParse(RuleSet ruleSet, Operation operation, List<ParseSystem<?, ?>> regulator, UapCoreTrinoJoniParser parser, TestingUapCoreResult<Slice> result, Slice[] texts, long passChecksum)
    {
        Pass pass = parse(parser, result, texts);
        verifyLines(ruleSet, operation, "pass", regulator, pass);
        if (passChecksum != pass.checksum()) {
            throw new AssertionError("%s %s pass returned %s, not the fold %s of the parses it verified".formatted(ruleSet, operation, passChecksum, pass.checksum()));
        }
        return texts.length;
    }

    private static void verifyLines(RuleSet ruleSet, Operation operation, String kind, List<ParseSystem<?, ?>> regulator, Pass pass)
    {
        for (ParseSystem<?, ?> system : regulator) {
            List<String> expected = system.readPass(operation).lines();
            if (pass.lines().size() != expected.size()) {
                throw new AssertionError("%s %s %s: Joni parsed %s texts, %s %s".formatted(ruleSet, operation, kind, pass.lines().size(), system.name(), expected.size()));
            }
            for (int index = 0; index < expected.size(); index++) {
                if (!pass.lines().get(index).equals(expected.get(index))) {
                    throw new AssertionError("%s %s %s text %s: Joni %s, %s %s".formatted(ruleSet, operation, kind, index, pass.lines().get(index), system.name(), expected.get(index)));
                }
            }
        }
    }

    /// Parses every text into `result` and returns each parse's canonical line and the fold of
    /// every parse.
    private static Pass parse(UapCoreTrinoJoniParser parser, TestingUapCoreResult<Slice> result, Slice[] texts)
    {
        List<String> lines = new ArrayList<>(texts.length);
        long checksum = 0;
        for (Slice text : texts) {
            parser.parse(text, result);
            lines.add(result.canonicalLine());
            checksum = result.fold(checksum);
        }
        return new Pass(lines, checksum);
    }

    private record Pass(List<String> lines, long checksum) {}
}
