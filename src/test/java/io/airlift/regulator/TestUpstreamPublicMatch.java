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
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.function.Function;

import static io.airlift.regulator.GoldenJsonl.decodeHex;
import static io.airlift.regulator.GoldenJsonl.parseGroups;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Runs the public-API goldens of pinned upstream RE2: matches with default options, nested
/// nullable loops, and matches under each combination of options.
// Generated from pinned upstream RE2 by tools/re2-golden.
public class TestUpstreamPublicMatch
{
    @TestFactory
    public List<DynamicTest> testPublicMatchCases()
    {
        return cases("io/airlift/regulator/upstream_public_match.jsonl", TestUpstreamPublicMatch::matchOptions);
    }

    // Empty-iteration priority in nested nullable loops depends on how the compiler splits instruction lists.
    @TestFactory
    public List<DynamicTest> testNestedNullableLoopCases()
    {
        return cases("io/airlift/regulator/upstream_nested_nullable_match.jsonl", TestUpstreamPublicMatch::matchOptions);
    }

    @TestFactory
    public List<DynamicTest> testPublicOptionCases()
    {
        return cases("io/airlift/regulator/upstream_public_options.jsonl", TestUpstreamPublicMatch::optionCaseOptions);
    }

    private static List<DynamicTest> cases(String resourcePath, Function<GoldenJsonl.JsonObject, Re2.Options> options)
    {
        return GoldenJsonl.readObjects(resourcePath).stream()
                .map(testCase -> DynamicTest.dynamicTest(testCase.getString("id"), () -> assertMatch(testCase, options.apply(testCase))))
                .toList();
    }

    private static Re2.Options matchOptions(GoldenJsonl.JsonObject testCase)
    {
        assertThat(testCase.getBoolean("ok")).as("upstream compiled case").isTrue();
        Re2.Options options = switch (testCase.getString("encoding")) {
            case "utf8" -> Re2.Options.defaults();
            case "latin1" -> Re2.Options.latin1();
            default -> throw new IllegalArgumentException("unknown encoding: " + testCase.getString("encoding"));
        };
        return options.setLongestMatch(testCase.getBoolean("longest"));
    }

    private static Re2.Options optionCaseOptions(GoldenJsonl.JsonObject testCase)
    {
        return Re2.Options.defaults()
                .setEncoding(switch (testCase.getString("encoding")) {
                    case "utf8" -> Re2.Options.Encoding.UTF8;
                    case "latin1" -> Re2.Options.Encoding.LATIN1;
                    default -> throw new IllegalArgumentException("unknown encoding: " + testCase.getString("encoding"));
                })
                .setPosixSyntax(testCase.getBoolean("posix"))
                .setLongestMatch(testCase.getBoolean("longest"))
                .setLiteral(testCase.getBoolean("literal"))
                .setNeverNewline(testCase.getBoolean("neverNewline"))
                .setDotMatchesNewline(testCase.getBoolean("dotMatchesNewline"))
                .setNeverCapture(testCase.getBoolean("neverCapture"))
                .setCaseSensitive(testCase.getBoolean("caseSensitive"))
                .setPerlClasses(testCase.getBoolean("perlClasses"))
                .setWordBoundary(testCase.getBoolean("wordBoundary"))
                .setOneLine(testCase.getBoolean("oneLine"));
    }

    private static void assertMatch(GoldenJsonl.JsonObject testCase, Re2.Options options)
    {
        Slice pattern = decodeHex(testCase.getString("patternHex"));
        if (!testCase.getBoolean("ok")) {
            assertThatThrownBy(() -> Re2.compile(pattern, options))
                    .isInstanceOf(RegexpParseException.class);
            return;
        }

        Re2 regexp = Re2.compile(pattern, options);
        Slice text = decodeHex(testCase.getString("textHex"));
        CompiledPattern.Anchor anchor = switch (testCase.getString("anchor")) {
            case "unanchored" -> CompiledPattern.Anchor.UNANCHORED;
            case "start" -> CompiledPattern.Anchor.ANCHOR_START;
            case "both" -> CompiledPattern.Anchor.ANCHOR_BOTH;
            default -> throw new IllegalArgumentException("unknown anchor: " + testCase.getString("anchor"));
        };
        int groupCount = Integer.parseInt(testCase.getString("groupCount"));
        int[] groups = groupCount == 0 ? null : new int[groupCount * 2];
        boolean matched = regexp.matchInto(
                text,
                Integer.parseInt(testCase.getString("start")),
                Integer.parseInt(testCase.getString("end")),
                anchor,
                groups);

        assertThat(matched).as("matched").isEqualTo(testCase.getBoolean("matched"));
        if (matched && groups != null) {
            assertThat(groups).as("groups").containsExactly(parseGroups(testCase.getString("groups")));
        }
    }
}
