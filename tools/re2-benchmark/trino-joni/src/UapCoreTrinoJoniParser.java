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

import io.airlift.joni.Matcher;
import io.airlift.joni.Region;
import io.airlift.regulator.TestingUapCoreParser.Rule;
import io.airlift.regulator.TestingUapCoreResult;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import io.trino.type.JoniRegexp;

import java.util.List;

import static io.trino.operator.scalar.JoniRegexpCasts.joniRegexp;
import static io.trino.operator.scalar.JoniRegexpFunctions.matcher;
import static io.trino.operator.scalar.JoniRegexpFunctions.search;

/// One uap-core section's rules as a Joni first-match loop, parsing as Regulator's
/// `TestingUapCoreParsers` describes. Each rule is compiled by pinned Trino's
/// `JoniRegexpCasts.joniRegexp`. The rules are tried in rule order, each with a new matcher and an
/// unanchored search from the start of the text, as pinned Trino's `regexp_extract` searches, and
/// the first that matches wins. Its captures come from the matcher's region and fill the result
/// fields in Regulator's [TestingUapCoreResult] storage, copied from the text's bytes. Joni has no
/// prefilter, so every rule before the winner is searched.
public final class UapCoreTrinoJoniParser
{
    private final TestingUapCoreResult.Fields fields;
    private final JoniRegexp[] patterns;

    public UapCoreTrinoJoniParser(List<Rule> rules)
    {
        fields = TestingUapCoreResult.Fields.utf8(rules.stream().map(Rule::replacements).toList());
        patterns = new JoniRegexp[rules.size()];
        for (int ruleId = 0; ruleId < patterns.length; ruleId++) {
            patterns[ruleId] = joniRegexp(Slices.utf8Slice(rules.get(ruleId).regex()));
        }
    }

    /// Returns new storage for this parser's results.
    public TestingUapCoreResult<Slice> newResult()
    {
        return new TestingUapCoreResult.Utf8(fields);
    }

    /// Writes the parse of `text` into `result`, storage [#newResult()] created.
    public void parse(Slice text, TestingUapCoreResult<Slice> result)
    {
        for (int ruleId = 0; ruleId < patterns.length; ruleId++) {
            JoniRegexp pattern = patterns[ruleId];
            Matcher matcher = matcher(text, pattern);
            if (search(matcher, text, 0) != -1) {
                int groupCount = pattern.regex().numberOfCaptures();
                Region region = matcher.getEagerRegion();
                for (int group = 1; group <= Math.min(groupCount, TestingUapCoreResult.MAX_GROUP); group++) {
                    result.group(group, region.beg[group], region.end[group]);
                }
                result.match(ruleId, groupCount, text);
                return;
            }
        }
        result.noMatch();
    }

    /// One pass of a parse row: parses each text in order into `result` and returns the fold of
    /// every parse, as Regulator's uap-core rows fold theirs.
    public long parseAll(Slice[] texts, TestingUapCoreResult<Slice> result)
    {
        long checksum = 0;
        for (Slice text : texts) {
            parse(text, result);
            checksum = result.fold(checksum);
        }
        return checksum;
    }
}
