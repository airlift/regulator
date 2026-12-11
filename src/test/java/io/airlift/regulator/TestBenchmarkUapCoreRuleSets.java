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

import io.airlift.regulator.TestingUapCoreParser.Rule;
import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBenchmarkUapCoreRuleSets
{
    // How many of each section's rules each rule set changes. TestBenchmarkUapCoreLanguages pins the
    // rules files.
    private static final Map<RuleSet, Map<Section, Integer>> CHANGED_RULES = Map.of(
            RuleSet.AS_WRITTEN, Map.of(Section.USER_AGENT, 357, Section.OS, 135),
            RuleSet.SIMPLIFIED, Map.of(Section.USER_AGENT, 361, Section.OS, 143));

    @ParameterizedTest
    @EnumSource(RuleSet.class)
    void testRuleSetSections(RuleSet ruleSet)
    {
        for (Section section : Section.values()) {
            List<Rule> original = section.rules();
            List<Rule> rules = ruleSet.rules(section);
            assertThat(rules).hasSameSizeAs(original);
            int changed = 0;
            for (int ruleId = 0; ruleId < original.size(); ruleId++) {
                assertThat(rules.get(ruleId).replacements()).as("%s %s rule %s replacements", ruleSet, section, ruleId).isEqualTo(original.get(ruleId).replacements());
                if (!rules.get(ruleId).regex().equals(original.get(ruleId).regex())) {
                    changed++;
                }
            }
            assertThat(changed).as("%s %s", ruleSet, section).isEqualTo(CHANGED_RULES.get(ruleSet).get(section));
        }
    }

    @ParameterizedTest
    @EnumSource(RuleSet.class)
    void testRewrite(RuleSet ruleSet)
    {
        // Class escapes become ASCII classes outside a class and bare ranges inside one.
        assertThat(ruleSet.rewrite("(GeoEvent Server) (\\d+)(?:\\.(\\d+)|)")).isEqualTo("(GeoEvent Server) ([0-9]+)(?:\\.([0-9]+)|)");
        assertThat(ruleSet.rewrite("([\\w.-]+)/\\W")).isEqualTo("([A-Za-z0-9_.-]+)/[^A-Za-z0-9_]");
        assertThat(ruleSet.rewrite("x\\D[^\\d]")).isEqualTo("x[^0-9][^0-9]");
        // Other escapes, and an escaped backslash before a class letter, stay.
        assertThat(ruleSet.rewrite("\\s\\S\\b$\\\\d")).isEqualTo("\\s\\S\\b$\\\\d");
        // Only the simplified rules make {0,N} and {1,N} with a bound of three or more digits * and
        // +; other repetitions stay in both.
        assertThat(ruleSet.rewrite("a{0,100}b{1,1000}\\w{0,300}")).isEqualTo(switch (ruleSet) {
            case AS_WRITTEN -> "a{0,100}b{1,1000}[A-Za-z0-9_]{0,300}";
            case SIMPLIFIED -> "a*b+[A-Za-z0-9_]*";
        });
        assertThat(ruleSet.rewrite("a{0,99}b{2,100}c{1,}d{100}")).isEqualTo("a{0,99}b{2,100}c{1,}d{100}");
        assertThat(ruleSet.rewrite("[a{0,100}]\\{0,100}")).isEqualTo("[a{0,100}]\\{0,100}");
        // A rule that begins with a repetition is left alone, as uap-rust leaves it.
        assertThat(ruleSet.rewrite("{0,100}\\d")).isEqualTo("{0,100}\\d");
        // A complement inside a class has no portable form.
        assertThatThrownBy(() -> ruleSet.rewrite("[\\D]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ruleSet.rewrite("[a\\W]")).isInstanceOf(IllegalArgumentException.class);
    }
}
