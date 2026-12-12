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

import io.airlift.regulator.TestingUapCoreParser.Parse;
import io.airlift.regulator.TestingUapCoreParser.Rule;
import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.regulator.TestingUapCoreResult.Fields;
import io.airlift.regulator.TestingUapCoreRuleSets.RuleSet;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.regulator.TestingUapCoreParser.replacements;
import static io.airlift.regulator.TestingUapCoreResult.MAX_GROUP;

/// The parse contract of the uap-core application rows, and a parser of one section for each engine
/// a language page times. Every engine parses a text the same way:
///
/// - the section's rules are tried in rule order, and the first whose regular expression finds a
///   match anywhere in the text wins; the text is never cut
/// - the winner's captures fill the result fields through the section's replacements, as
///   [TestingUapCoreResult#match(int,int,Object)] describes
/// - a text no rule matches gets rule ID `-1`, the family `Other`, and no other field
///
/// A parse writes its result into [TestingUapCoreResult] storage that one thread reuses for every
/// parse, as the native and Joni comparators do, and a pass folds each result from there. A
/// filtered collection finds the winner with one `firstMatchResult` call, its atom search
/// selecting the candidate rules; a loop is a direct-capture baseline, running every rule's
/// capture search in turn without the prefilter or the collection's find before capturing a
/// start-anchored candidate.
public final class TestingUapCoreParsers
{
    private TestingUapCoreParsers() {}

    /// The texts a parse operation reads: the user agents of one of uap-core's test files, in file
    /// order.
    public enum Corpus
    {
        TEST_UA("test-ua", Section.USER_AGENT),
        TEST_OS("test-os", Section.OS);

        private final String id;
        private final Section testSection;

        Corpus(String id, Section testSection)
        {
            this.id = id;
            this.testSection = testSection;
        }

        /// The corpus's name in file names.
        String id()
        {
            return id;
        }

        List<String> texts()
        {
            return testSection.testCases().stream()
                    .map(testCase -> testCase.getString("user_agent_string"))
                    .toList();
        }

        public Slice[] utf8Texts()
        {
            return texts().stream().map(Slices::utf8Slice).toArray(Slice[]::new);
        }

        String[] stringTexts()
        {
            return texts().toArray(String[]::new);
        }
    }

    /// The operations of a language page: a parse operation parses every text of its corpus with
    /// one section, and a build operation builds a section's parser from its rules.
    public enum Operation
    {
        BROWSER_PARSE("browser-parse", Section.USER_AGENT, Corpus.TEST_UA),
        OS_PARSE("os-parse", Section.OS, Corpus.TEST_OS),
        OS_PARSE_UA("os-parse-ua", Section.OS, Corpus.TEST_UA),
        BROWSER_BUILD("browser-build", Section.USER_AGENT, null),
        OS_BUILD("os-build", Section.OS, null);

        private final String id;
        private final Section section;
        private final Corpus corpus;

        Operation(String id, Section section, Corpus corpus)
        {
            this.id = id;
            this.section = section;
            this.corpus = corpus;
        }

        /// The operation's name in file names and row identities.
        String id()
        {
            return id;
        }

        Section section()
        {
            return section;
        }

        /// The texts a parse operation reads, or `null` for a build.
        Corpus corpus()
        {
            return corpus;
        }

        public static List<Operation> parseOperations()
        {
            return List.of(BROWSER_PARSE, OS_PARSE, OS_PARSE_UA);
        }
    }

    /// The language pages of the uap-core application rows, each with the Regulator systems and JDK
    /// comparator its benchmark class times in Java.
    enum Page
    {
        RE2, JAVA_REGEXP, RUST_REGEXP, TRINO_REGEXP;

        /// Sets up the page's systems for `ruleSet` as JMH does, in their benchmark class's order.
        List<ParseSystem<?, ?>> systems(RuleSet ruleSet)
        {
            return switch (this) {
                case RE2 -> BenchmarkUapCoreRe2.systemsForTesting(ruleSet);
                case JAVA_REGEXP -> BenchmarkUapCoreJavaRegexp.systemsForTesting(ruleSet);
                case RUST_REGEXP -> BenchmarkUapCoreRustRegexp.systemsForTesting(ruleSet);
                case TRINO_REGEXP -> BenchmarkUapCoreTrinoRegexp.systemsForTesting(ruleSet);
            };
        }
    }

    /// One section's parser on one engine, over the text type the engine reads.
    interface SectionParser<T>
    {
        /// Writes the parse of `text` into `result`, storage [#newResult()] created.
        void parse(T text, TestingUapCoreResult<T> result);

        /// Returns new storage for this parser's results.
        TestingUapCoreResult<T> newResult();
    }

    /// The rules of both sections in one rule set, their parsers on one engine, the storage each
    /// parser writes its results to, and the texts of both corpora in the engine's text type: what
    /// one JMH thread of a language page's system reads and writes.
    abstract static class ParserData<T, P extends SectionParser<T>>
    {
        List<Rule> browserRules;
        List<Rule> osRules;
        P browserParser;
        P osParser;
        TestingUapCoreResult<T> browserResult;
        TestingUapCoreResult<T> osResult;
        T[] uaTexts;
        T[] osTexts;

        void load(RuleSet ruleSet, BiFunction<Section, List<Rule>, P> parser, Function<Corpus, T[]> texts)
        {
            browserRules = ruleSet.rules(Section.USER_AGENT);
            osRules = ruleSet.rules(Section.OS);
            browserParser = parser.apply(Section.USER_AGENT, browserRules);
            osParser = parser.apply(Section.OS, osRules);
            browserResult = browserParser.newResult();
            osResult = osParser.newResult();
            uaTexts = texts.apply(Corpus.TEST_UA);
            osTexts = texts.apply(Corpus.TEST_OS);
        }

        /// The storage the parses of `operation`'s section write to.
        TestingUapCoreResult<T> result(Operation operation)
        {
            return operation.section() == Section.USER_AGENT ? browserResult : osResult;
        }

        /// Runs one pass of a parse operation, as its benchmark method does, with the same storage,
        /// and returns each text's parse and canonical line, read from the storage after the text's
        /// parse, and the pass's fold.
        ParsedPass readPass(Operation operation)
        {
            return readPass(operation, operation.section() == Section.USER_AGENT ? browserParser : osParser, result(operation));
        }

        /// Runs one pass of a parse operation with `parser`, a parser of the operation's section,
        /// writing to `result`, as [#readPass(Operation)] does.
        ParsedPass readPass(Operation operation, P parser, TestingUapCoreResult<T> result)
        {
            if (operation.corpus() == null) {
                throw new IllegalArgumentException("not a parse: " + operation);
            }
            T[] texts = operation.corpus() == Corpus.TEST_UA ? uaTexts : osTexts;
            List<Parse> parses = new ArrayList<>(texts.length);
            List<String> lines = new ArrayList<>(texts.length);
            long checksum = 0;
            for (T text : texts) {
                parser.parse(text, result);
                parses.add(TestingUapCoreParser.parse(result));
                lines.add(result.canonicalLine());
                checksum = result.fold(checksum);
            }
            return new ParsedPass(parses, lines, checksum);
        }
    }

    /// The parses of one pass over a parse operation's texts, in corpus order, their canonical
    /// lines, and the pass's fold.
    public record ParsedPass(List<Parse> parses, List<String> lines, long checksum) {}

    /// One system of a language page set up as JMH sets it up: its name, the thread state its
    /// benchmark methods read and write, each parse operation's benchmark method, which returns the
    /// pass's fold, and each section's build method, which returns the parser it built.
    public record ParseSystem<T, P extends SectionParser<T>>(String name, ParserData<T, P> data, ToLongFunction<Operation> pass, Function<Section, P> build)
    {
        /// Runs one pass of a parse operation, as [ParserData#readPass(Operation)] does.
        public ParsedPass readPass(Operation operation)
        {
            return data.readPass(operation);
        }

        /// Runs the parse operation's benchmark method and returns the fold it returns.
        long runPass(Operation operation)
        {
            return pass.applyAsLong(operation);
        }

        /// Builds a parser of the parse operation's section with the section's build method, and
        /// runs one pass of the operation with that parser, into new storage.
        ParsedPass readBuild(Operation operation)
        {
            P parser = build.apply(operation.section());
            return data.readPass(operation, parser, parser.newResult());
        }
    }

    /// One pass of a parse row: parses each text in order into `result` and returns the
    /// [fold][TestingUapCoreResult#fold(long)] of every parse.
    static <T> long parseAll(SectionParser<T> parser, TestingUapCoreResult<T> result, T[] texts)
    {
        long checksum = 0;
        for (T text : texts) {
            parser.parse(text, result);
            checksum = result.fold(checksum);
        }
        return checksum;
    }

    /// A section's rules as one [FilteredRe2] with default settings, each found with
    /// [FilteredRe2#firstMatchResult(Slice)].
    static final class FilteredRe2Parser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final FilteredRe2 filtered;

        FilteredRe2Parser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            FilteredRe2.Builder builder = FilteredRe2.builder();
            for (Rule rule : rules) {
                builder.add(Slices.utf8Slice(rule.regex()), Re2.Options.defaults());
            }
            filtered = builder.build();
            requireAtomSearchDfa("FilteredRe2", section, filtered.atomSearchRequiredMaxMemoryBytes());
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            FilteredRe2.PatternMatch match = filtered.firstMatchResult(text);
            if (match == null) {
                result.noMatch();
                return;
            }
            TestingUapCoreParser.match(result, match.patternId(), match.result(), text);
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules as one [FilteredJavaRegexp] with default settings, each found with
    /// [FilteredJavaRegexp#firstMatchResult(Slice)].
    static final class FilteredJavaRegexpParser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final FilteredJavaRegexp filtered;

        FilteredJavaRegexpParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
            for (Rule rule : rules) {
                builder.add(Slices.utf8Slice(rule.regex()), JavaRegexp.Options.defaults());
            }
            filtered = builder.build();
            requireAtomSearchDfa("FilteredJavaRegexp", section, filtered.atomSearchRequiredMaxMemoryBytes());
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            FilteredJavaRegexp.PatternMatch match = filtered.firstMatchResult(text);
            if (match == null) {
                result.noMatch();
                return;
            }
            TestingUapCoreParser.match(result, match.patternId(), match.result(), text);
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules as one [FilteredRustRegexp] with default settings, each found with
    /// [FilteredRustRegexp#firstMatchResult(Slice)].
    static final class FilteredRustRegexpParser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final FilteredRustRegexp filtered;

        FilteredRustRegexpParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
            for (Rule rule : rules) {
                builder.add(Slices.utf8Slice(rule.regex()), RustRegexp.Options.defaults());
            }
            filtered = builder.build();
            requireAtomSearchDfa("FilteredRustRegexp", section, filtered.atomSearchRequiredMaxMemoryBytes());
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            FilteredRustRegexp.PatternMatch match = filtered.firstMatchResult(text);
            if (match == null) {
                result.noMatch();
                return;
            }
            TestingUapCoreParser.match(result, match.patternId(), match.result(), text);
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules as one [FilteredTrinoRegexp] with default settings, each found with
    /// [FilteredTrinoRegexp#firstMatchResult(Slice)].
    static final class FilteredTrinoRegexpParser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final FilteredTrinoRegexp filtered;

        FilteredTrinoRegexpParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
            for (Rule rule : rules) {
                builder.add(Slices.utf8Slice(rule.regex()), TrinoRegexp.Options.defaults());
            }
            filtered = builder.build();
            requireAtomSearchDfa("FilteredTrinoRegexp", section, filtered.atomSearchRequiredMaxMemoryBytes());
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            FilteredTrinoRegexp.PatternMatch match = filtered.firstMatchResult(text);
            if (match == null) {
                result.noMatch();
                return;
            }
            TestingUapCoreParser.match(result, match.patternId(), match.result(), text);
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules each compiled as a [JavaRegexp] with default options and tried in turn
    /// with [JavaRegexp#findResult(Slice)], the capture search [FilteredJavaRegexp] runs on a
    /// candidate.
    static final class JavaRegexpLoopParser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final JavaRegexp[] patterns;

        JavaRegexpLoopParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            patterns = rules.stream()
                    .map(rule -> JavaRegexp.compile(Slices.utf8Slice(rule.regex())))
                    .toArray(JavaRegexp[]::new);
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            for (int ruleId = 0; ruleId < patterns.length; ruleId++) {
                MatchResult match = patterns[ruleId].findResult(text);
                if (match != null) {
                    TestingUapCoreParser.match(result, ruleId, match, text);
                    return;
                }
            }
            result.noMatch();
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules each compiled as a [TrinoRegexp] with default options and tried in turn
    /// with the first find of a new matcher retaining every group, the capture search
    /// [FilteredTrinoRegexp] runs on a candidate.
    static final class TrinoRegexpLoopParser
            implements SectionParser<Slice>
    {
        private final Fields fields;
        private final TrinoRegexp[] patterns;

        TrinoRegexpLoopParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf8(replacements(rules));
            patterns = rules.stream()
                    .map(rule -> TrinoRegexp.compile(Slices.utf8Slice(rule.regex())))
                    .toArray(TrinoRegexp[]::new);
        }

        @Override
        public void parse(Slice text, TestingUapCoreResult<Slice> result)
        {
            for (int ruleId = 0; ruleId < patterns.length; ruleId++) {
                TrinoRegexpMatcher matcher = patterns[ruleId].matcher(text);
                if (matcher.find()) {
                    int groupCount = matcher.groupCount();
                    for (int group = 1; group <= Math.min(groupCount, MAX_GROUP); group++) {
                        result.group(group, matcher.start(group), matcher.end(group));
                    }
                    result.match(ruleId, groupCount, text);
                    return;
                }
            }
            result.noMatch();
        }

        @Override
        public TestingUapCoreResult<Slice> newResult()
        {
            return new TestingUapCoreResult.Utf8(fields);
        }
    }

    /// A section's rules each compiled as a JDK [Pattern] and tried in turn with `find` on a new
    /// [Matcher] over the text as a string, as uap-java runs them. The result's fields copy the
    /// string's chars.
    static final class JdkLoopParser
            implements SectionParser<String>
    {
        private final Fields fields;
        private final Pattern[] patterns;

        JdkLoopParser(Section section, List<Rule> rules)
        {
            fields = Fields.utf16(replacements(rules));
            patterns = rules.stream()
                    .map(rule -> Pattern.compile(rule.regex()))
                    .toArray(Pattern[]::new);
        }

        @Override
        public void parse(String text, TestingUapCoreResult<String> result)
        {
            for (int ruleId = 0; ruleId < patterns.length; ruleId++) {
                Matcher matcher = patterns[ruleId].matcher(text);
                if (matcher.find()) {
                    int groupCount = matcher.groupCount();
                    for (int group = 1; group <= Math.min(groupCount, MAX_GROUP); group++) {
                        result.group(group, matcher.start(group), matcher.end(group));
                    }
                    result.match(ruleId, groupCount, text);
                    return;
                }
            }
            result.noMatch();
        }

        @Override
        public TestingUapCoreResult<String> newResult()
        {
            return new TestingUapCoreResult.Utf16(fields);
        }
    }

    /// Rejects a collection that reports its atom search needs a larger budget than the default,
    /// which would time a slower collection than an application tuning the budget would build.
    private static void requireAtomSearchDfa(String collection, Section section, OptionalLong requiredMaxMemoryBytes)
    {
        if (requiredMaxMemoryBytes.isPresent()) {
            throw new IllegalStateException("%s atom search of the %s rules requires a budget of at least %s bytes".formatted(collection, section, requiredMaxMemoryBytes.orElseThrow()));
        }
    }
}
