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
import io.airlift.regulator.TestingUapCoreParsers.Corpus;
import io.airlift.regulator.TestingUapCoreParsers.Operation;
import io.airlift.regulator.TestingUapCoreParsers.Page;
import io.airlift.regulator.TestingUapCoreParsers.ParseSystem;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/// Writes what the native runners of the uap-core application rows read: each section's rules in
/// each rule set, each corpus's texts, and the canonical output every engine must print for each
/// parse operation, as [TestingUapCoreParsers] defines the parse. Every file is UTF-8 text, one
/// record per `\n`-terminated line, and every byte string in it is lowercase hex, so any byte
/// survives:
///
/// - `<rule-set>-<section>.rules`, where `<rule-set>` is `as-written` or `simplified` and
///   `<section>` is `browser` or `os`: one line per rule, in rule order, and its zero-based line
///   number is its rule ID. The line is the hex of the rule's regular expression, then,
///   tab-separated, the rule's replacement for each result field in result order, the hex of the
///   replacement or `-` when the rule has none. An empty replacement has an empty column. The
///   browser fields are family, major, minor, and patch; the OS fields are family, major, minor,
///   patch, and patch minor.
/// - `<corpus>.texts`, where `<corpus>` is `test-ua` or `test-os`: one line per text, in corpus
///   order, the hex of its UTF-8 bytes.
/// - `<rule-set>-<operation>.expected`, for each parse operation `browser-parse`, `os-parse`, and
///   `os-parse-ua`: one canonical line per text of the operation's corpus, in corpus order: the
///   winning rule ID, or `-1`, then, tab-separated, each result field, the hex of its UTF-8 bytes
///   or `-` when absent. A runner's verify mode prints these lines and must match the file byte
///   for byte.
/// - `workloads.tsv`: one line per rule set and operation, with five tab-separated columns: the
///   rule set, the operation, its rules file, its texts file, and its expected file; a build
///   operation has `-` for its texts and expected files.
///
/// A runner parses a text as the contract does: the rules in order, the first whose expression
/// finds a match anywhere in the whole text wins. Result field `i` is the rule's replacement for
/// it, with each `$1` to `$9` replaced by that group's text, empty when the group did not
/// participate or the expression has no such group, and every other character kept, or, with no
/// replacement, the text of group `i + 1`, absent when the group did not participate or does not
/// exist. A field whose text is empty is absent. With no winner, the rule ID is `-1`, the family is
/// `Other`, and every other field is absent.
///
/// Before writing each expected file, every Java-side system of every language page must produce
/// the same parses as [FilteredRe2], the first system, for every text of the operation.
public final class UapCoreNativeInputs
{
    private static final HexFormat HEX = HexFormat.of();

    private UapCoreNativeInputs() {}

    public static void main(String[] args)
            throws Exception
    {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: UapCoreNativeInputs <output-directory>");
        }
        Path output = Files.createDirectories(Path.of(args[0]));
        for (Corpus corpus : Corpus.values()) {
            Files.writeString(output.resolve(textsFile(corpus)), textsText(corpus));
        }
        StringBuilder workloads = new StringBuilder();
        for (RuleSet ruleSet : RuleSet.values()) {
            for (Section section : Section.values()) {
                Files.writeString(output.resolve(rulesFile(ruleSet, section)), rulesText(ruleSet.rules(section)));
            }
            List<ParseSystem<?, ?>> systems = systemsForTesting(ruleSet);
            for (Operation operation : Operation.values()) {
                workloads.append(ruleSet.id()).append('\t').append(operation.id()).append('\t').append(rulesFile(ruleSet, operation.section()));
                if (operation.corpus() == null) {
                    workloads.append("\t-\t-\n");
                    continue;
                }
                String expected = expectedFile(ruleSet, operation);
                Files.writeString(output.resolve(expected), canonicalOutput(systems, operation));
                workloads.append('\t').append(textsFile(operation.corpus())).append('\t').append(expected).append('\n');
            }
        }
        Files.writeString(output.resolve("workloads.tsv"), workloads);
        System.out.printf("Wrote the uap-core native inputs of %d rule sets to %s%n", RuleSet.values().length, output);
    }

    /// Returns every Java-side system of every language page for `ruleSet`, [FilteredRe2] first.
    static List<ParseSystem<?, ?>> systemsForTesting(RuleSet ruleSet)
    {
        return Stream.of(Page.values()).flatMap(page -> page.systems(ruleSet).stream()).toList();
    }

    /// Returns the canonical lines of a parse operation, each `\n`-terminated, after checking that
    /// every system produces the first system's lines.
    static String canonicalOutput(List<ParseSystem<?, ?>> systems, Operation operation)
    {
        List<String> expected = canonicalLines(systems.getFirst(), operation);
        for (ParseSystem<?, ?> system : systems.subList(1, systems.size())) {
            List<String> actual = canonicalLines(system, operation);
            if (actual.size() != expected.size()) {
                throw new IllegalStateException("%s %s parses %s texts, not %s".formatted(system.name(), operation.id(), actual.size(), expected.size()));
            }
            for (int index = 0; index < expected.size(); index++) {
                if (!actual.get(index).equals(expected.get(index))) {
                    throw new IllegalStateException("%s %s text %s parses as %s, not %s".formatted(system.name(), operation.id(), index, actual.get(index), expected.get(index)));
                }
            }
        }
        StringBuilder output = new StringBuilder();
        for (String line : expected) {
            output.append(line).append('\n');
        }
        return output.toString();
    }

    static List<String> canonicalLines(ParseSystem<?, ?> system, Operation operation)
    {
        return system.readPass(operation).lines();
    }

    static String rulesFile(RuleSet ruleSet, Section section)
    {
        return ruleSet.id() + "-" + (section == Section.USER_AGENT ? "browser" : "os") + ".rules";
    }

    static String textsFile(Corpus corpus)
    {
        return corpus.id() + ".texts";
    }

    static String expectedFile(RuleSet ruleSet, Operation operation)
    {
        return ruleSet.id() + "-" + operation.id() + ".expected";
    }

    /// Returns the texts file's text for `corpus`, as the class describes.
    static String textsText(Corpus corpus)
    {
        StringBuilder texts = new StringBuilder();
        for (String text : corpus.texts()) {
            texts.append(hex(text)).append('\n');
        }
        return texts.toString();
    }

    /// Returns the rules file's text for `rules`, as the class describes.
    static String rulesText(List<Rule> rules)
    {
        StringBuilder text = new StringBuilder();
        for (Rule rule : rules) {
            text.append(hex(rule.regex()));
            for (String replacement : rule.replacements()) {
                text.append('\t').append(replacement == null ? "-" : hex(replacement));
            }
            text.append('\n');
        }
        return text.toString();
    }

    private static String hex(String value)
    {
        return HEX.formatHex(value.getBytes(UTF_8));
    }
}
