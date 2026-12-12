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

import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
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
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static io.airlift.regulator.Re2BenchmarkRunner.buildOptions;
import static java.nio.charset.StandardCharsets.US_ASCII;

/// The public uap-core user-agent rules run the way an application runs them on Regulator, with
/// [TestingUapCoreParser]: each section's rules in one [FilteredRe2], its atoms in one [Re2Set], and
/// the candidate rules tried in order until one matches. The browser section holds 433 rules and the
/// OS section 204. The benchmark is diagnostic: no row joins the published report
/// (`BenchmarkUapCore` is not in `tools/re2-benchmark/baseline/rows.tsv`).
///
/// Every row makes one pass over the selected corpus, each text cut to
/// [TestingUapCoreParser#MAX_USER_AGENT_BYTES] bytes, a bound that models a calling application's
/// input limit, not uap-core's specification. Each row returns a checksum of the results, folding
/// each value as `checksum * 31 + value` from `0`:
///
/// - `rule51FindResult`: browser rule 51 (zero-based), the crawler alternation, run by itself as an
///   [Re2]; folds each match's start and end and group 1's start and end, or `-1` for no match
/// - `browserAtomSetMatchingPatternIds` and `osAtomSetMatchingPatternIds`: the section's atom set
///   over each text's canonicalized form, prepared at setup; folds the sum of the IDs of the atoms
///   found, which the set returns in no particular order, then their number
/// - `browserPotentialPatternIds` and `osPotentialPatternIds`: the section's prefilter step, the
///   [FilteredRe2]'s candidate rules for each text; setup searches each canonicalized text for
///   atoms with the section's atom set, and the row receives the resulting atom IDs; folds each
///   candidate rule ID, in the ascending order they come, then their number
/// - `parseBrowser` and `parseOs`: the full parse of each text, written into result storage each
///   thread reuses; folds the parse as [TestingUapCoreResult#fold(long)] does: the winning rule ID,
///   or `-1`, and the hash of each result field, `0` when absent
/// - `parseBrowserShared` and `parseOsShared`: the same parses with one compiled section that every
///   JMH thread shares; run them with `-t 16`, so that many threads contend on each shared section's
///   lazily built DFA caches. The other rows compile the sections for each thread, so with the same
///   `-t`, `parseBrowser` and `parseOs` are their per-thread controls.
///
/// Every thread reads one corpus, loaded and canonicalized once. Absolute numbers measured before
/// the corpus was shared, the atom-set rows stopped sorting their IDs, and the parse rows began
/// reusing each thread's result storage aren't comparable with later ones; compare legs within one
/// round.
///
/// `ruleMemoryMiB` is every rule's memory budget, and `atomSetMemoryMiB` the atom set's.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(3)
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 7, time = 1)
public class BenchmarkUapCore
{
    private static final int CRAWLER_RULE_ID = 51;
    static final int ATOM_FRAGMENT_TEXT_COUNT = 20_000;
    private static final long ATOM_FRAGMENT_SEED = 42;
    private static final byte[] ATOM_FRAGMENT_ALPHABET = " /;()._-0123456789abcdefghijklmnopqrstuvwxyz".getBytes(US_ASCII);

    public enum Corpus
    {
        /// The user agents of uap-core's browser tests.
        UA_TESTS,
        /// The user agents of uap-core's OS tests.
        OS_TESTS,
        /// The browser-test user agents in which browser rule 51 (zero-based), run by itself, finds a
        /// match: the crawlers.
        CRAWLERS,
        /// Synthetic texts that drive the atom sets' DFAs into many more states than the small test
        /// corpora reach. The {@value #ATOM_FRAGMENT_TEXT_COUNT} texts of
        /// [TestingUapCoreParser#MAX_USER_AGENT_BYTES] bytes each come from a `java.util.Random`
        /// seeded with {@value #ATOM_FRAGMENT_SEED} and the atoms of both sections, browser then OS,
        /// each section's in atom-set order. Each step picks a random atom, then one of four modes at
        /// random, and writes:
        ///
        /// 0. one random byte of `" /;()._-0123456789abcdefghijklmnopqrstuvwxyz"`
        /// 1. a random non-empty prefix of the atom
        /// 2. a random non-empty suffix of the atom
        /// 3. the whole atom
        ///
        /// A text ends when it is full, cutting the last write short. The atoms are canonical, so the
        /// texts are too.
        ATOM_FRAGMENTS,
    }

    /// One thread's compiled crawler rule and sections, over the corpus [SharedParsers] holds.
    @State(Scope.Thread)
    public static class BenchmarkData
    {
        private Re2 crawlerRule;
        private TestingUapCoreParser browserParser;
        private TestingUapCoreParser osParser;
        private Slice[] userAgents;
        private Slice[] canonicalTexts;
        private int[][] browserAtomIds;
        private int[][] osAtomIds;

        @Setup
        public void setup(SharedParsers shared)
        {
            crawlerRule = compileCrawlerRule(shared.ruleMemoryMiB);
            browserParser = new TestingUapCoreParser(Section.USER_AGENT, mebibytes(shared.ruleMemoryMiB), mebibytes(shared.atomSetMemoryMiB));
            osParser = new TestingUapCoreParser(Section.OS, mebibytes(shared.ruleMemoryMiB), mebibytes(shared.atomSetMemoryMiB));
            userAgents = shared.userAgents;
            canonicalTexts = shared.canonicalTexts;
            browserAtomIds = shared.browserAtomIds;
            osAtomIds = shared.osAtomIds;
        }
    }

    /// The storage each thread's parses of each section write their results to, whether the thread
    /// compiles its own sections or shares them.
    @State(Scope.Thread)
    public static class ParseResults
    {
        private TestingUapCoreResult<Slice> browserResult;
        private TestingUapCoreResult<Slice> osResult;

        @Setup
        public void setup(SharedParsers shared)
        {
            browserResult = shared.browserParser.newResult();
            osResult = shared.osParser.newResult();
        }
    }

    /// The compiled sections, the corpus, its canonicalized texts, and the atoms each section's atom
    /// set finds in them, shared by every JMH thread.
    @State(Scope.Benchmark)
    public static class SharedParsers
    {
        @Param
        Corpus corpus;

        @Param("24")
        int ruleMemoryMiB;

        @Param("24")
        int atomSetMemoryMiB;

        private TestingUapCoreParser browserParser;
        private TestingUapCoreParser osParser;
        private Slice[] userAgents;
        private Slice[] canonicalTexts;
        private int[][] browserAtomIds;
        private int[][] osAtomIds;

        @Setup
        public void setup()
        {
            browserParser = new TestingUapCoreParser(Section.USER_AGENT, mebibytes(ruleMemoryMiB), mebibytes(atomSetMemoryMiB));
            osParser = new TestingUapCoreParser(Section.OS, mebibytes(ruleMemoryMiB), mebibytes(atomSetMemoryMiB));
            userAgents = loadUserAgents(corpus, ruleMemoryMiB, browserParser, osParser);
            // Canonicalizing depends only on the encoding, which both sections share, so one array
            // serves both atom sets.
            canonicalTexts = new Slice[userAgents.length];
            for (int index = 0; index < userAgents.length; index++) {
                canonicalTexts[index] = browserParser.canonicalizeText(TestingUapCoreParser.cut(userAgents[index]));
            }
            // The atoms come from the rules alone, so every thread's sections number them alike.
            browserAtomIds = Arrays.stream(canonicalTexts).map(browserParser::matchingAtomIds).toArray(int[][]::new);
            osAtomIds = Arrays.stream(canonicalTexts).map(osParser::matchingAtomIds).toArray(int[][]::new);
        }

        int userAgentCount()
        {
            return userAgents.length;
        }
    }

    @Benchmark
    public long rule51FindResult(BenchmarkData data)
    {
        long checksum = 0;
        for (Slice userAgent : data.userAgents) {
            MatchResult match = data.crawlerRule.findResult(TestingUapCoreParser.cut(userAgent));
            if (match == null) {
                checksum = fold(checksum, -1);
            }
            else {
                checksum = fold(checksum, match.start());
                checksum = fold(checksum, match.end());
                checksum = fold(checksum, match.start(1));
                checksum = fold(checksum, match.end(1));
            }
        }
        return checksum;
    }

    @Benchmark
    public long browserAtomSetMatchingPatternIds(BenchmarkData data)
    {
        return matchingAtomIds(data.browserParser, data.canonicalTexts);
    }

    @Benchmark
    public long osAtomSetMatchingPatternIds(BenchmarkData data)
    {
        return matchingAtomIds(data.osParser, data.canonicalTexts);
    }

    @Benchmark
    public long browserPotentialPatternIds(BenchmarkData data)
    {
        return potentialRuleIds(data.browserParser, data.browserAtomIds);
    }

    @Benchmark
    public long osPotentialPatternIds(BenchmarkData data)
    {
        return potentialRuleIds(data.osParser, data.osAtomIds);
    }

    @Benchmark
    public long parseBrowser(BenchmarkData data, ParseResults results)
    {
        return parse(data.browserParser, results.browserResult, data.userAgents);
    }

    @Benchmark
    public long parseOs(BenchmarkData data, ParseResults results)
    {
        return parse(data.osParser, results.osResult, data.userAgents);
    }

    @Benchmark
    public long parseBrowserShared(SharedParsers parsers, ParseResults results)
    {
        return parse(parsers.browserParser, results.browserResult, parsers.userAgents);
    }

    @Benchmark
    public long parseOsShared(SharedParsers parsers, ParseResults results)
    {
        return parse(parsers.osParser, results.osResult, parsers.userAgents);
    }

    private static long matchingAtomIds(TestingUapCoreParser parser, Slice[] canonicalTexts)
    {
        long checksum = 0;
        for (Slice canonicalText : canonicalTexts) {
            int[] atomIds = parser.matchingAtomIds(canonicalText);
            // The set returns its IDs in no particular order, so their sum, not their sequence, is folded.
            long atomIdSum = 0;
            for (int atomId : atomIds) {
                atomIdSum += atomId;
            }
            checksum = fold(checksum, atomIdSum);
            checksum = fold(checksum, atomIds.length);
        }
        return checksum;
    }

    private static long potentialRuleIds(TestingUapCoreParser parser, int[][] textAtomIds)
    {
        long checksum = 0;
        for (int[] atomIds : textAtomIds) {
            int[] ruleIds = parser.potentialRuleIds(atomIds);
            for (int ruleId : ruleIds) {
                checksum = fold(checksum, ruleId);
            }
            checksum = fold(checksum, ruleIds.length);
        }
        return checksum;
    }

    private static long parse(TestingUapCoreParser parser, TestingUapCoreResult<Slice> result, Slice[] userAgents)
    {
        long checksum = 0;
        for (Slice userAgent : userAgents) {
            parser.parse(userAgent, result);
            checksum = result.fold(checksum);
        }
        return checksum;
    }

    private static long fold(long checksum, long value)
    {
        return checksum * 31 + value;
    }

    private static long mebibytes(int mebibytes)
    {
        return (long) mebibytes << 20;
    }

    private static Re2 compileCrawlerRule(int ruleMemoryMiB)
    {
        String regex = Section.USER_AGENT.rules().get(CRAWLER_RULE_ID).regex();
        return Re2.compile(Slices.utf8Slice(regex), Re2.Options.defaults().setMaxMemory(mebibytes(ruleMemoryMiB)));
    }

    /// Returns the corpus's texts: test user agents in file order, the crawlers among them, or the
    /// generated fragments.
    private static Slice[] loadUserAgents(Corpus corpus, int ruleMemoryMiB, TestingUapCoreParser browserParser, TestingUapCoreParser osParser)
    {
        return switch (corpus) {
            case UA_TESTS -> testUserAgents(Section.USER_AGENT);
            case OS_TESTS -> testUserAgents(Section.OS);
            case CRAWLERS -> {
                Re2 crawlerRule = compileCrawlerRule(ruleMemoryMiB);
                yield Arrays.stream(testUserAgents(Section.USER_AGENT)).filter(userAgent -> crawlerRule.find(TestingUapCoreParser.cut(userAgent))).toArray(Slice[]::new);
            }
            case ATOM_FRAGMENTS -> atomFragments(browserParser, osParser, ATOM_FRAGMENT_TEXT_COUNT);
        };
    }

    private static Slice[] testUserAgents(Section section)
    {
        return section.testCases().stream()
                .map(testCase -> Slices.utf8Slice(testCase.getString("user_agent_string")))
                .toArray(Slice[]::new);
    }

    /// Returns the first `textCount` texts of [Corpus#ATOM_FRAGMENTS], generated as it describes
    /// from the atoms of the two sections' parsers. Each text comes after the ones before it from
    /// the same random sequence, so a smaller count returns the same leading texts.
    static Slice[] atomFragments(TestingUapCoreParser browserParser, TestingUapCoreParser osParser, int textCount)
    {
        List<byte[]> atoms = new ArrayList<>();
        for (TestingUapCoreParser parser : List.of(browserParser, osParser)) {
            for (Slice atom : parser.atoms()) {
                atoms.add(atom.getBytes());
            }
        }
        Random random = new Random(ATOM_FRAGMENT_SEED);
        Slice[] texts = new Slice[textCount];
        for (int textIndex = 0; textIndex < texts.length; textIndex++) {
            byte[] text = new byte[TestingUapCoreParser.MAX_USER_AGENT_BYTES];
            int length = 0;
            while (length < text.length) {
                byte[] atom = atoms.get(random.nextInt(atoms.size()));
                int mode = random.nextInt(4);
                if (mode == 0) {
                    text[length++] = ATOM_FRAGMENT_ALPHABET[random.nextInt(ATOM_FRAGMENT_ALPHABET.length)];
                    continue;
                }
                int from = mode == 2 ? random.nextInt(atom.length) : 0;
                int to = mode == 1 ? 1 + random.nextInt(atom.length) : atom.length;
                int count = Math.min(to - from, text.length - length);
                System.arraycopy(atom, from, text, length, count);
                length += count;
            }
            texts[textIndex] = Slices.wrappedBuffer(text);
        }
        return texts;
    }

    public static void main(String[] args)
            throws Exception
    {
        Options options = buildOptions(BenchmarkUapCore.class, args);
        new Runner(options).run();
    }
}
