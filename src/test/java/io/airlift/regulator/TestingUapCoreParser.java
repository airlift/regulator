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
import io.airlift.regulator.TestingUapCoreResult.Fields;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static io.airlift.regulator.Re2Set.MatchMode.FIND;
import static io.airlift.regulator.TestingUapCoreResult.MAX_GROUP;
import static java.util.Objects.requireNonNull;

/// One section of the uap-core user-agent rules, `regexes.yaml` at the revision
/// `tools/re2-benchmark/manifests/uap-core-corpus.tsv` pins, parsed the way uap-core's
/// `docs/specification.md` describes and the way an application runs the rules on Regulator:
///
/// - every rule of the section is a pattern of one [FilteredRe2], in rule order
/// - one [Re2Set] finds the `FilteredRe2`'s atoms, each quoted, in the canonicalized user agent, and
///   the atoms it finds select the candidate rules
/// - the candidates run in ascending rule order, and the first that matches wins
///
/// A user agent is cut at [#MAX_USER_AGENT_BYTES] before parsing. The bound models a calling
/// application's input limit, not uap-core's specification.
public final class TestingUapCoreParser
{
    static final int MAX_USER_AGENT_BYTES = 1024;

    private static final String RESOURCE_DIRECTORY = "io/airlift/regulator/uap-core/";

    /// A section of `regexes.yaml`. A rule's replacement for result field `i` is named by
    /// replacement field `i`, and the field defaults to capturing group `i + 1`.
    public enum Section
    {
        USER_AGENT(List.of("family", "major", "minor", "patch"), List.of("family_replacement", "v1_replacement", "v2_replacement", "v3_replacement"), "user-agent-parsers.jsonl.gzip", "test-ua.jsonl.gzip"),
        OS(List.of("family", "major", "minor", "patch", "patch_minor"), List.of("os_replacement", "os_v1_replacement", "os_v2_replacement", "os_v3_replacement", "os_v4_replacement"), "os-parsers.jsonl.gzip", "test-os.jsonl.gzip");

        @SuppressWarnings("ImmutableEnumChecker")
        private final List<String> resultFields;
        @SuppressWarnings("ImmutableEnumChecker")
        private final List<String> replacementFields;
        private final String rulesResource;
        private final String testCasesResource;

        Section(List<String> resultFields, List<String> replacementFields, String rulesResource, String testCasesResource)
        {
            this.resultFields = resultFields;
            this.replacementFields = replacementFields;
            this.rulesResource = rulesResource;
            this.testCasesResource = testCasesResource;
        }

        /// The names uap-core's tests give the result fields, in result order.
        List<String> resultFields()
        {
            return resultFields;
        }

        /// Returns uap-core's test cases for this section, in file order.
        List<JsonObject> testCases()
        {
            return readResource(testCasesResource);
        }

        List<Rule> rules()
        {
            List<Rule> rules = new ArrayList<>();
            for (JsonObject rule : readResource(rulesResource)) {
                String[] replacements = new String[replacementFields.size()];
                for (int field = 0; field < replacements.length; field++) {
                    replacements[field] = rule.getString(replacementFields.get(field));
                }
                rules.add(new Rule(rule.getString("regex"), Arrays.asList(replacements)));
            }
            return rules;
        }
    }

    /// A rule's regular expression and its replacement for each result field, `null` where the
    /// rule has none.
    public record Rule(String regex, List<String> replacements)
    {
        public Rule
        {
            requireNonNull(regex, "regex is null");
            requireNonNull(replacements, "replacements is null");
        }
    }

    /// The winning rule's ID, or `-1`, and the result fields in result order, `null` where a field
    /// is absent.
    record Parse(int ruleId, List<String> fields) {}

    private final int ruleCount;
    private final Fields fields;
    private final FilteredRe2 filteredRe2;
    private final Re2Set atomSet;

    TestingUapCoreParser(Section section, long ruleMemory, long atomSetMemory)
    {
        List<Rule> rules = section.rules();
        ruleCount = rules.size();
        fields = Fields.utf8(replacements(rules));
        Re2.Options ruleOptions = Re2.Options.defaults().setMaxMemory(ruleMemory);
        FilteredRe2.Builder filteredBuilder = FilteredRe2.builder();
        for (Rule rule : rules) {
            filteredBuilder.add(Slices.utf8Slice(rule.regex()), ruleOptions);
        }
        filteredRe2 = filteredBuilder.build();

        Re2Set.Builder atomSetBuilder = Re2Set.builder(Re2.Options.defaults().setMaxMemory(atomSetMemory), FIND);
        for (Slice atom : filteredRe2.atoms()) {
            atomSetBuilder.add(Re2.quote(atom));
        }
        atomSet = atomSetBuilder.build();
    }

    int ruleCount()
    {
        return ruleCount;
    }

    int atomCount()
    {
        return atomSet.size();
    }

    /// Returns the section's atoms in the order this parser's atom set holds them. The atoms come
    /// from the rules alone; atoms don't depend on the memory budget.
    List<Slice> atoms()
    {
        return filteredRe2.atoms();
    }

    /// Returns `userAgent` cut to its first [#MAX_USER_AGENT_BYTES] bytes, a calling application's
    /// input limit rather than anything uap-core specifies.
    static Slice cut(Slice userAgent)
    {
        return userAgent.length() > MAX_USER_AGENT_BYTES ? userAgent.slice(0, MAX_USER_AGENT_BYTES) : userAgent;
    }

    /// Returns the text the atom set searches for a user agent already [cut][#cut(Slice)].
    Slice canonicalizeText(Slice userAgent)
    {
        return filteredRe2.canonicalizeText(userAgent);
    }

    /// Returns the IDs of the atoms found in `canonicalText`, in no particular order.
    int[] matchingAtomIds(Slice canonicalText)
    {
        return atomSet.matchingPatternIds(canonicalText);
    }

    /// Returns the IDs of the candidate rules for the atoms found, in ascending order: the prefilter
    /// step of [#parse(Slice,TestingUapCoreResult)].
    int[] potentialRuleIds(int[] atomIds)
    {
        return filteredRe2.potentialPatternIds(atomIds);
    }

    /// Returns new storage for this parser's results.
    TestingUapCoreResult<Slice> newResult()
    {
        return new TestingUapCoreResult.Utf8(fields);
    }

    /// Returns the parse of `userAgent`, written into new storage.
    Parse parse(Slice userAgent)
    {
        TestingUapCoreResult<Slice> result = newResult();
        parse(userAgent, result);
        return parse(result);
    }

    /// Writes the parse of `userAgent` into `result`, storage [#newResult()] created for this
    /// parser's section.
    void parse(Slice userAgent, TestingUapCoreResult<Slice> result)
    {
        Slice text = cut(userAgent);
        int[] atomIds = atomSet.matchingPatternIds(filteredRe2.canonicalizeText(text));
        for (int ruleId : filteredRe2.potentialPatternIds(atomIds)) {
            MatchResult match = filteredRe2.pattern(ruleId).findResult(text);
            if (match != null) {
                match(result, ruleId, match, text);
                return;
            }
        }
        result.noMatch();
    }

    /// Writes the parse of `match`, a match of rule `ruleId` over `text`, into `result`.
    static void match(TestingUapCoreResult<Slice> result, int ruleId, MatchResult match, Slice text)
    {
        int groupCount = match.groupCount();
        for (int group = 1; group <= Math.min(groupCount, MAX_GROUP); group++) {
            result.group(group, match.start(group), match.end(group));
        }
        result.match(ruleId, groupCount, text);
    }

    /// Returns the parse `result` holds.
    static Parse parse(TestingUapCoreResult<?> result)
    {
        String[] fields = new String[result.fieldCount()];
        for (int field = 0; field < fields.length; field++) {
            fields[field] = result.field(field);
        }
        return new Parse(result.ruleId(), Arrays.asList(fields));
    }

    /// Returns each rule's replacements, in rule order.
    static List<List<String>> replacements(List<Rule> rules)
    {
        return rules.stream().map(Rule::replacements).toList();
    }

    /// Reads a uap-core resource `tools/re2-benchmark/manifests/provision-uap-core.py` wrote, one
    /// JSON object per line.
    private static List<JsonObject> readResource(String resourceName)
    {
        String resource = RESOURCE_DIRECTORY + resourceName;
        InputStream input = TestingUapCoreParser.class.getClassLoader().getResourceAsStream(resource);
        if (input == null) {
            throw new IllegalArgumentException("uap-core resource does not exist: " + resource);
        }
        try (input; GZIPInputStream gzipInput = new GZIPInputStream(input)) {
            return GoldenJsonl.readObjects(resource, gzipInput);
        }
        catch (IOException e) {
            throw new UncheckedIOException("failed to read uap-core resource: " + resource, e);
        }
    }
}
