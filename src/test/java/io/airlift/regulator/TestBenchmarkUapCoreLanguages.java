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

import io.airlift.regulator.GoldenJsonl.JsonObject;
import io.airlift.regulator.TestingUapCoreParser.Parse;
import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.regulator.TestingUapCoreParsers.Corpus;
import io.airlift.regulator.TestingUapCoreParsers.Operation;
import io.airlift.regulator.TestingUapCoreParsers.Page;
import io.airlift.regulator.TestingUapCoreParsers.ParseSystem;
import io.airlift.regulator.TestingUapCoreParsers.ParsedPass;
import io.airlift.regulator.TestingUapCoreResult.Fields;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class TestBenchmarkUapCoreLanguages
{
    // The SHA-256 of each parse operation's expected file, as UapCoreNativeInputs writes it. The
    // simplified rules parse every text as the rules as written do, so both rule sets share them.
    private static final Map<Operation, String> EXPECTED_SHA256 = Map.of(
            Operation.BROWSER_PARSE, "18ed68b271039d2bed96ef1f76b6a204ea96cf699a6d00c7f91936a9de74dadd",
            Operation.OS_PARSE, "8abcb1907022f401da3fd6b6dbef67c7ac0c9fd83cf2e676e09989e49cdf4b73",
            Operation.OS_PARSE_UA, "e39c74f09b3d86397692a05d902db11c31ea898f18d1cdb68c580d7e6a7fd490");

    // The SHA-256 of each rules and texts file UapCoreNativeInputs writes.
    private static final Map<String, String> INPUT_SHA256 = Map.of(
            "as-written-browser.rules", "5c02f4114e34abef83319219a3f67353446567251d1a14d3b257c680352aefb0",
            "as-written-os.rules", "0c433e3bd28a8cb55d78ec3fbdb19c1a3632dee32b9c699b63f9b5a753a7d771",
            "simplified-browser.rules", "7d3792fd13dcd6f5f202074adb2dca2201217f3cec79d87c350f23f3c0984d5e",
            "simplified-os.rules", "dd2df72ef3b53538d88197f4d928992b60542d17c19726909cb38d8e6bf35dc7",
            "test-ua.texts", "224a2156cbe7c84ad42346cda303c25676b1eb98a89c7302dc15725001d2097c",
            "test-os.texts", "74f085092fc0436391494f52a7b041adc364ebad8b24dc87f2aed251d8e72a6f");

    private static final Map<RuleSet, Map<Operation, ParsedPass>> REFERENCE_PARSES = new EnumMap<>(RuleSet.class);

    /// The reference parses, [FilteredRe2]'s, give uap-core's expected fields on both test files and
    /// the pinned canonical output on every parse operation, over the pinned rules and texts.
    @ParameterizedTest
    @EnumSource(RuleSet.class)
    void testReferenceParses(RuleSet ruleSet)
            throws Exception
    {
        for (Section section : Section.values()) {
            String rulesFile = UapCoreNativeInputs.rulesFile(ruleSet, section);
            assertThat(sha256(UapCoreNativeInputs.rulesText(ruleSet.rules(section)))).as(rulesFile).isEqualTo(INPUT_SHA256.get(rulesFile));
        }
        for (Corpus corpus : Corpus.values()) {
            String textsFile = UapCoreNativeInputs.textsFile(corpus);
            assertThat(sha256(UapCoreNativeInputs.textsText(corpus))).as(textsFile).isEqualTo(INPUT_SHA256.get(textsFile));
        }
        assertExpectedFields(Section.USER_AGENT, referenceParses(ruleSet).get(Operation.BROWSER_PARSE).parses());
        assertExpectedFields(Section.OS, referenceParses(ruleSet).get(Operation.OS_PARSE).parses());
        List<ParseSystem<?, ?>> reference = List.of(BenchmarkUapCoreRe2.systemsForTesting(ruleSet).getFirst());
        for (Operation operation : Operation.parseOperations()) {
            String output = UapCoreNativeInputs.canonicalOutput(reference, operation);
            assertThat(sha256(output)).as("%s %s", ruleSet, operation).isEqualTo(EXPECTED_SHA256.get(operation));
        }
    }

    /// Each language page sets up exactly its systems, and every one parses every text of every
    /// parse operation as the reference does: on a first pass, again on a pass after its benchmark
    /// method's, all three writing to the state's storage, and with a parser its build method
    /// builds. Its benchmark method returns the fold of those parses.
    @ParameterizedTest
    @MethodSource("pages")
    void testEverySystemParsesAsTheReference(Page page, RuleSet ruleSet)
    {
        List<ParseSystem<?, ?>> systems = page.systems(ruleSet);
        assertThat(systems).extracting(ParseSystem::name).as("%s %s systems", page, ruleSet).containsExactly(switch (page) {
            case RE2 -> new String[] {"FilteredRe2"};
            case JAVA_REGEXP -> new String[] {"FilteredJavaRegexp", "JavaRegexp loop", "JDK Pattern loop"};
            case RUST_REGEXP -> new String[] {"FilteredRustRegexp"};
            case TRINO_REGEXP -> new String[] {"FilteredTrinoRegexp", "TrinoRegexp loop"};
        });
        for (ParseSystem<?, ?> system : systems) {
            for (Operation operation : Operation.parseOperations()) {
                List<String> expected = referenceParses(ruleSet).get(operation).lines();
                ParsedPass first = system.readPass(operation);
                assertThat(first.lines()).as("%s %s %s", system.name(), ruleSet, operation).containsExactlyElementsOf(expected);
                // The benchmark method leaves its last parse in the state's storage.
                TestingUapCoreResult<?> storage = system.data().result(operation);
                storage.noMatch();
                assertThat(system.runPass(operation)).as("%s %s %s pass", system.name(), ruleSet, operation).isEqualTo(first.checksum());
                assertThat(storage.canonicalLine()).as("%s %s %s pass storage", system.name(), ruleSet, operation).isEqualTo(expected.getLast());
                assertThat(system.readPass(operation).lines()).as("%s %s %s third pass", system.name(), ruleSet, operation).containsExactlyElementsOf(expected);
                assertThat(system.readBuild(operation).lines()).as("%s %s %s build", system.name(), ruleSet, operation).containsExactlyElementsOf(expected);
            }
        }
    }

    static Stream<Arguments> pages()
    {
        return Stream.of(Page.values()).flatMap(page -> Stream.of(RuleSet.values()).map(ruleSet -> Arguments.of(page, ruleSet)));
    }

    /// A rule's fields fill as its replacements say, alike in both encodings: a template copies
    /// the text of each group it names, nothing for a group that did not participate or that the
    /// rule lacks, and keeps a `$` before anything but `1` to `9`; a replacement that names no
    /// group is a constant; an empty replacement is absent; and a field without one copies its own
    /// group. A parse folds the rule ID and then each field's hash over its code units, `0` when
    /// absent.
    @Test
    void testResultFields()
    {
        String text = "Seznam prohlížeč/5.2";
        // Groups 1 to 3 cover "Seznam prohlížeč", "5", and "2"; groups 4 to 8 did not participate;
        // and group 9 covers "2" again. The offsets are UTF-16 indexes.
        int[][] groups = {{0, 16}, {17, 18}, {19, 20}, {-1, -1}, {-1, -1}, {-1, -1}, {-1, -1}, {-1, -1}, {19, 20}};
        List<List<String>> replacements = List.of(
                Arrays.asList("$1/$9", "$2.$4$x", "", null),
                Arrays.asList("$0 Browser", null, "$3$3", "$4"));
        // Rule 0 matches with nine groups and rule 1 with three, so rule 1 has no group 4.
        int[] groupCounts = {9, 3};
        List<List<String>> expected = List.of(
                Arrays.asList("Seznam prohlížeč/2", "5.$x", null, null),
                Arrays.asList("$0 Browser", "5", "22", null));

        TestingUapCoreResult<Slice> utf8 = new TestingUapCoreResult.Utf8(Fields.utf8(replacements));
        TestingUapCoreResult<String> utf16 = new TestingUapCoreResult.Utf16(Fields.utf16(replacements));
        for (int ruleId = 0; ruleId < replacements.size(); ruleId++) {
            for (int group = 1; group <= groups.length; group++) {
                int start = groups[group - 1][0];
                int end = groups[group - 1][1];
                utf8.group(group, utf8Index(text, start), utf8Index(text, end));
                utf16.group(group, start, end);
            }
            utf8.match(ruleId, groupCounts[ruleId], Slices.utf8Slice(text));
            utf16.match(ruleId, groupCounts[ruleId], text);
            assertParse(utf8, ruleId, expected.get(ruleId), field -> new String(field.getBytes(UTF_8), ISO_8859_1).chars().toArray());
            assertParse(utf16, ruleId, expected.get(ruleId), field -> field.chars().toArray());
        }
    }

    private static int utf8Index(String text, int index)
    {
        return index < 0 ? index : text.substring(0, index).getBytes(UTF_8).length;
    }

    /// Checks the parse `result` holds, its canonical line, and its fold from `0`, each field
    /// hashed over the code units `codeUnits` returns for it.
    private static void assertParse(TestingUapCoreResult<?> result, int ruleId, List<String> fields, Function<String, int[]> codeUnits)
    {
        String encoding = result.getClass().getSimpleName();
        assertThat(TestingUapCoreParser.parse(result)).as("%s rule %s", encoding, ruleId).isEqualTo(new Parse(ruleId, fields));
        StringBuilder line = new StringBuilder().append(ruleId);
        long checksum = ruleId;
        for (String field : fields) {
            line.append('\t').append(field == null ? "-" : HexFormat.of().formatHex(field.getBytes(UTF_8)));
            int hash = 0;
            if (field != null) {
                for (int unit : codeUnits.apply(field)) {
                    hash = hash * 31 + unit;
                }
            }
            checksum = checksum * 31 + hash;
        }
        assertThat(result.canonicalLine()).as("%s rule %s line", encoding, ruleId).isEqualTo(line.toString());
        assertThat(result.fold(0)).as("%s rule %s fold", encoding, ruleId).isEqualTo(checksum);
    }

    private static void assertExpectedFields(Section section, List<Parse> parses)
    {
        List<JsonObject> testCases = section.testCases();
        assertThat(parses).hasSameSizeAs(testCases);
        for (int index = 0; index < testCases.size(); index++) {
            JsonObject testCase = testCases.get(index);
            List<String> expectedFields = new ArrayList<>();
            for (String field : section.resultFields()) {
                expectedFields.add(testCase.getString(field));
            }
            assertThat(parses.get(index).fields()).as(testCase.getString("user_agent_string")).isEqualTo(expectedFields);
        }
    }

    private static String sha256(String text)
            throws NoSuchAlgorithmException
    {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
    }

    private static synchronized Map<Operation, ParsedPass> referenceParses(RuleSet ruleSet)
    {
        return REFERENCE_PARSES.computeIfAbsent(ruleSet, _ -> {
            ParseSystem<?, ?> reference = BenchmarkUapCoreRe2.systemsForTesting(ruleSet).getFirst();
            Map<Operation, ParsedPass> parses = new EnumMap<>(Operation.class);
            for (Operation operation : Operation.parseOperations()) {
                parses.put(operation, reference.readPass(operation));
            }
            return parses;
        });
    }
}
