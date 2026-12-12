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

import java.util.List;

/// The two forms in which the uap-core application rows run a section's rules: as uap-core writes
/// them, with `\d` and `\w` spelled as the ASCII classes uap-core means, and simplified the way
/// uap-rust rewrites them before compiling.
public final class TestingUapCoreRuleSets
{
    private TestingUapCoreRuleSets() {}

    public enum RuleSet
    {
        /// uap-core's rules with `\d`, `\w`, `\D` and `\W` spelled as ASCII classes. uap-core
        /// means them as ASCII, as RE2, Java and Trino syntax read them, and Rust syntax would
        /// otherwise read them as Unicode.
        AS_WRITTEN("as-written", false),
        /// The rules as written with long bounded repetitions also made unbounded: uap-rust's
        /// whole rewrite.
        SIMPLIFIED("simplified", true);

        private final String id;
        private final boolean unboundRepetitions;

        RuleSet(String id, boolean unboundRepetitions)
        {
            this.id = id;
            this.unboundRepetitions = unboundRepetitions;
        }

        /// The rule set's name in file names and row identities.
        String id()
        {
            return id;
        }

        /// Returns the section's rules in rule order, each in this rule set's form, with its
        /// replacements unchanged.
        public List<Rule> rules(Section section)
        {
            return section.rules().stream()
                    .map(rule -> new Rule(rewrite(rule.regex()), rule.replacements()))
                    .toList();
        }

        /// Returns `regex` in this rule set's form, rewritten as uap-rust's `rewrite_regex`
        /// rewrites it, in a form every regex language of the rows accepts:
        ///
        /// - outside a character class, `\d` and `\w` become `[0-9]` and `[A-Za-z0-9_]`, and
        ///   `\D` and `\W` become `[^0-9]` and `[^A-Za-z0-9_]`
        /// - inside a character class, `\d` and `\w` become the bare ranges `0-9` and
        ///   `A-Za-z0-9_`, where uap-rust nests a class, which RE2 reads as the end of the outer
        ///   class; `\D` and `\W` there have no such form and are rejected
        /// - in the simplified rules only, outside a character class, a repetition `{0,N}` or
        ///   `{1,N}` whose bound `N` has three or more digits becomes `*` or `+`
        ///
        /// Everything else, `\s`, `\S`, `\b`, and `$` included, is unchanged. The scan is
        /// uap-rust's: it tracks escapes and class nesting by single characters only, with no
        /// other knowledge of the syntax, and a rule that begins with `{` is returned unchanged.
        ///
        /// @throws IllegalArgumentException if `\D` or `\W` appears inside a character class
        String rewrite(String regex)
        {
            return TestingUapCoreRuleSets.rewrite(regex, unboundRepetitions);
        }
    }

    private static String rewrite(String regex, boolean unboundRepetitions)
    {
        // Ported from ua-parser/uap-rust at commit d6177e1ca6c5b320f4fb49ebc3bea94c5643d0fc,
        // ua-parser/src/lib.rs, rewrite_regex, used under the Apache License 2.0; changed to splice
        // bare ranges inside a class, to reject \D and \W there, and to keep repetitions in the
        // rules as written. uap-rust has no NOTICE file at that commit. The Rust scans characters
        // and this scans UTF-16 units, which differ only in characters outside the Basic
        // Multilingual Plane, and no case treats one of those or either of its surrogates
        // specially.
        StringBuilder rewritten = new StringBuilder();
        int from = 0;
        boolean escape = false;
        int classDepth = 0;
        int index = 0;
        scan:
        while (index < regex.length()) {
            int position = index;
            char character = regex.charAt(index++);
            if (character == '\\' && !escape) {
                escape = true;
                continue;
            }
            if (character == '{' && !escape && classDepth == 0) {
                if (position == 0) {
                    // The rule repeats nothing; uap-rust leaves it alone.
                    return regex;
                }
                // Only {0,N} and {1,N} are rewritten. Each character read here is consumed, as the
                // Rust iterator consumes it, whether or not it continues the repetition or is
                // rewritten, so both rule sets read the rest of the rule alike.
                if (index == regex.length()) {
                    continue;
                }
                char lowerBound = regex.charAt(index++);
                if (lowerBound != '0' && lowerBound != '1') {
                    continue;
                }
                if (index == regex.length() || regex.charAt(index++) != ',') {
                    continue;
                }
                int digits = 0;
                while (index < regex.length()) {
                    int boundPosition = index;
                    char boundCharacter = regex.charAt(index++);
                    if (boundCharacter == '}' && digits > 2) {
                        if (unboundRepetitions) {
                            rewritten.append(regex, from, position);
                            from = boundPosition + 1;
                            rewritten.append(lowerBound == '0' ? '*' : '+');
                        }
                        break;
                    }
                    if (boundCharacter < '0' || boundCharacter > '9') {
                        continue scan;
                    }
                    digits++;
                }
            }
            else if (character == '[' && !escape) {
                classDepth++;
            }
            else if (character == ']' && !escape) {
                classDepth--;
            }
            else if (escape && (character == 'd' || character == 'D' || character == 'w' || character == 'W')) {
                boolean inClass = classDepth > 0;
                String replacement = switch (character) {
                    case 'd' -> inClass ? "0-9" : "[0-9]";
                    case 'w' -> inClass ? "A-Za-z0-9_" : "[A-Za-z0-9_]";
                    case 'D' -> inClass ? null : "[^0-9]";
                    default -> inClass ? null : "[^A-Za-z0-9_]";
                };
                if (replacement == null) {
                    throw new IllegalArgumentException("\\%s inside a character class has no portable form: %s".formatted(character, regex));
                }
                // Drop the backslash before the class letter.
                rewritten.append(regex, from, position - 1);
                from = position + 1;
                rewritten.append(replacement);
            }
            escape = false;
        }
        if (from == 0) {
            return regex;
        }
        return rewritten.append(regex, from, regex.length()).toString();
    }
}
