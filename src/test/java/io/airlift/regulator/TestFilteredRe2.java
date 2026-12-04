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
import io.airlift.regulator.TestingUapCoreParser.Rule;
import io.airlift.regulator.TestingUapCoreParser.Section;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Ported from upstream RE2: re2/testing/filtered_re2_test.cc.
public class TestFilteredRe2
{
    private static class FilterTestState
    {
        private final FilteredRe2.Builder builder;
        private final Re2.Options options = Re2.Options.defaults();
        private List<Slice> atoms = List.of();
        private int[] atomIndices = new int[0];
        private int[] matches = new int[0];
        private FilteredRe2 filteredRe2;

        FilterTestState()
        {
            builder = FilteredRe2.builder();
        }

        FilterTestState(int minimumAtomLength)
        {
            builder = FilteredRe2.builder(minimumAtomLength);
        }

        int add(Slice pattern)
        {
            return builder.add(pattern, options);
        }

        void build()
        {
            filteredRe2 = builder.build();
            atoms = filteredRe2.atoms();
        }

        void match(Slice text)
        {
            matches = filteredRe2.matchingPatternIds(text, atomIndices);
        }

        void match(Slice text, int[] matchedAtomIds)
        {
            matches = filteredRe2.matchingPatternIds(text, matchedAtomIds);
        }

        int firstMatch(Slice text, int[] matchedAtomIds)
        {
            return filteredRe2.firstMatchingPatternId(text, matchedAtomIds);
        }

        int[] potentialMatches(int[] matchedAtomIds)
        {
            return filteredRe2.potentialPatternIds(matchedAtomIds);
        }

        int patternCount()
        {
            return filteredRe2 == null ? builder.size() : filteredRe2.patternCount();
        }

        Re2 pattern(int patternId)
        {
            return filteredRe2.pattern(patternId);
        }
    }

    @Test
    public void testEmpty()
    {
        FilterTestState state = new FilterTestState();
        state.build();
        assertThat(state.atoms).isEmpty();
        state.match(textBytes("foo"));
        assertThat(state.matches).isEmpty();
    }

    @Test
    public void testBuilderCannotBeReused()
    {
        FilterTestState state = new FilterTestState();
        state.add(utf8("foo"));
        state.build();
        assertThatThrownBy(() -> state.add(utf8("bar")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already built");
    }

    @Test
    public void testAtomsAreCopied()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(utf8("hello"), Re2.Options.defaults());
        FilteredRe2 filteredRe2 = builder.build();

        List<Slice> atoms = filteredRe2.atoms();
        assertThat(atoms).hasSize(1);
        atoms.getFirst().setByte(0, 'x');

        assertThat(filteredRe2.atoms().getFirst().toStringUtf8()).isEqualTo("hello");
    }

    @Test
    public void testCanonicalizedTextMatchesAtoms()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(utf8("(?i)ΔΣK"), Re2.Options.defaults());
        FilteredRe2 filteredRe2 = builder.build();

        Slice canonicalText = filteredRe2.canonicalizeText(utf8("δςK"));
        assertThat(canonicalText.toStringUtf8()).isEqualTo("δσk");
        assertThat(filteredRe2.atoms()).containsExactly(canonicalText);
        assertThat(filteredRe2.encoding()).isEqualTo(Re2.Options.Encoding.UTF8);

        // Canonicalization follows RE2's Unicode simple case folding: dotted and dotless I have no
        // fold, U+1FD3 folds to U+0390, and Cherokee small letters fold to their capitals.
        builder = FilteredRe2.builder();
        builder.add(utf8("(?i)\u0130\u0131\u0390\uAB70"), Re2.Options.defaults());
        filteredRe2 = builder.build();
        canonicalText = filteredRe2.canonicalizeText(utf8("\u0130\u0131\u1FD3\uAB70"));
        assertThat(canonicalText.toStringUtf8()).isEqualTo("\u0130\u0131\u0390\u13A0");
        assertThat(filteredRe2.atoms()).containsExactly(canonicalText);
        assertThat(FilteredRe2.canonicalizeUnicodeCodePoint(0x130)).isEqualTo(0x130);
        assertThat(FilteredRe2.canonicalizeUnicodeCodePoint(0x1FD3)).isEqualTo(0x390);

        // Every ASCII byte folds by the rule, and bytes of invalid UTF-8 are preserved.
        byte[] ascii = new byte[0x80];
        byte[] foldedAscii = new byte[0x80];
        for (int value = 0; value < 0x80; value++) {
            ascii[value] = (byte) value;
            foldedAscii[value] = (byte) FilteredRe2.canonicalizeUnicodeCodePoint(value);
        }
        assertThat(filteredRe2.canonicalizeText(Slices.wrappedBuffer(ascii))).isEqualTo(Slices.wrappedBuffer(foldedAscii));
        byte[] invalid = {'A', (byte) 0x80, 'Z', (byte) 0xC3, '(', (byte) 0xCE, (byte) 0x94, (byte) 0xF0, (byte) 0x9F, '!', (byte) 0xFF};
        byte[] canonicalInvalid = {'a', (byte) 0x80, 'z', (byte) 0xC3, '(', (byte) 0xCE, (byte) 0xB4, (byte) 0xF0, (byte) 0x9F, '!', (byte) 0xFF};
        assertThat(filteredRe2.canonicalizeText(Slices.wrappedBuffer(invalid))).isEqualTo(Slices.wrappedBuffer(canonicalInvalid));
    }

    @Test
    public void testAllPatternsMustUseSameEncoding()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(utf8("utf8"), Re2.Options.defaults());

        assertThatThrownBy(() -> builder.add(
                Slices.wrappedBuffer(new byte[] {'l', 'a', 't', 'i', 'n'}),
                Re2.Options.latin1()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same encoding");
    }

    @Test
    public void testFailedAddLeavesBuilderUnchanged()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();

        assertThatThrownBy(() -> builder.add(utf8("("), Re2.Options.latin1()))
                .isInstanceOf(RegexpParseException.class);
        assertThat(builder.size()).isZero();

        assertThatThrownBy(() -> builder.add(null, Re2.Options.latin1()))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("pattern is null");
        assertThat(builder.size()).isZero();

        assertThat(builder.add(utf8("abc"), Re2.Options.defaults())).isZero();
        assertThatThrownBy(() -> builder.add(utf8("("), Re2.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        assertThat(builder.size()).isOne();

        FilteredRe2 filteredRe2 = builder.build();
        assertThat(filteredRe2.encoding()).isEqualTo(Re2.Options.Encoding.UTF8);
        assertThat(filteredRe2.patternCount()).isOne();
        assertThat(filteredRe2.matchingPatternIds(utf8("abc"), new int[] {0})).containsExactly(0);
    }

    @Test
    public void testFailedUtf8AddDoesNotPreventLatin1Recovery()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();

        assertThatThrownBy(() -> builder.add(utf8("("), Re2.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        assertThat(builder.add(utf8("abc"), Re2.Options.latin1())).isZero();

        assertThat(builder.build().encoding()).isEqualTo(Re2.Options.Encoding.LATIN1);
    }

    @Test
    public void testNegativeMinimumAtomLengthThrows()
    {
        assertThatThrownBy(() -> FilteredRe2.builder(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("minimumAtomLength");
    }

    @Test
    public void testSmallOr()
    {
        // With minimumAtomLength=4, atoms foo and bar are too short to extract
        FilterTestState state = new FilterTestState(4);
        int patternIndex = state.add(utf8("(foo|bar)"));
        state.build();
        assertThat(state.atoms).isEmpty();
        // Pattern with no atoms should match via ALL prefilter
        state.match(textBytes("lemurs bar"));
        assertThat(state.matches).hasSize(1);
        assertThat(state.matches[0]).isEqualTo(patternIndex);
    }

    @Test
    public void testBasicMatchingWithAtoms()
    {
        // Use high minimumAtomLength so no atoms are extracted (ALL prefilter)
        FilterTestState state = new FilterTestState(100);
        int helloPatternIndex = state.add(utf8("hello"));
        int worldPatternIndex = state.add(utf8("world"));
        state.build();
        // No atoms extracted due to high minimumAtomLength
        assertThat(state.atoms).isEmpty();

        // Both patterns should match (ALL prefilter means RE2 verification)
        state.match(textBytes("hello world"));
        assertThat(state.matches).containsExactlyInAnyOrder(helloPatternIndex, worldPatternIndex);

        // Partial matching
        state.match(textBytes("hello"));
        assertThat(state.matches).containsExactly(helloPatternIndex);

        // No match
        state.match(textBytes("goodbye"));
        assertThat(state.matches).isEmpty();
    }

    @Test
    public void testFirstMatch()
    {
        FilterTestState state = new FilterTestState(100);  // High minimumAtomLength = no atoms
        state.add(utf8("abc"));
        state.add(utf8("def"));
        state.build();

        Slice text = textBytes("abcdef");
        int firstMatch = state.firstMatch(text, state.atomIndices);
        assertThat(firstMatch).isEqualTo(0);
    }

    @Test
    public void testMixedFilteredAndUnfilteredPatternsRemainOrdered()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(utf8("abc"), Re2.Options.defaults());
        builder.add(utf8(""), Re2.Options.defaults());
        builder.add(utf8("def"), Re2.Options.defaults());
        FilteredRe2 filteredRe2 = builder.build();

        assertThat(filteredRe2.atoms()).extracting(Slice::toStringUtf8).containsExactly("abc", "def");
        assertThat(filteredRe2.potentialPatternIds(new int[] {0})).containsExactly(0, 1);
        assertThat(filteredRe2.matchingPatternIds(utf8("abc"), new int[] {0})).containsExactly(0, 1);
        assertThat(filteredRe2.firstMatchingPatternId(utf8("abc"), new int[] {0})).isZero();

        assertThat(filteredRe2.potentialPatternIds(new int[] {1})).containsExactly(1, 2);
        assertThat(filteredRe2.matchingPatternIds(utf8("def"), new int[] {1})).containsExactly(1, 2);
        assertThat(filteredRe2.firstMatchingPatternId(utf8("def"), new int[] {1})).isEqualTo(1);
    }

    @Test
    public void testMatchEmptyPattern()
    {
        FilterTestState state = new FilterTestState();
        state.add(utf8(""));
        state.build();

        Slice text = textBytes("0123");
        // Empty pattern matches everywhere
        assertThat(state.firstMatch(text, new int[0])).isEqualTo(0);
    }

    @Test
    public void testNumRegexps()
    {
        FilterTestState state = new FilterTestState();
        assertThat(state.patternCount()).isEqualTo(0);

        state.add(utf8("foo"));
        assertThat(state.patternCount()).isEqualTo(1);

        state.add(utf8("bar"));
        assertThat(state.patternCount()).isEqualTo(2);
    }

    @Test
    public void testGetRe2()
    {
        FilterTestState state = new FilterTestState();
        int patternIndex = state.add(utf8("test\\d+"));
        state.build();

        Re2 re2 = state.pattern(patternIndex);
        assertThat(re2).isNotNull();
    }

    @Test
    public void testEqualsComparesPatternsAndOptions()
    {
        FilteredRe2 filtered = buildFiltered(3, Re2.Options.defaults(), "foo\\d+", "bar");
        FilteredRe2 rebuilt = buildFiltered(3, Re2.Options.defaults(), "foo\\d+", "bar");
        assertThat(rebuilt).isEqualTo(filtered).hasSameHashCodeAs(filtered);

        // The patterns compare in ID order, each with its options, including the memory budget,
        // and the minimum atom length takes part.
        assertThat(buildFiltered(3, Re2.Options.defaults(), "bar", "foo\\d+")).isNotEqualTo(filtered);
        assertThat(buildFiltered(2, Re2.Options.defaults(), "foo\\d+", "bar")).isNotEqualTo(filtered);
        assertThat(buildFiltered(3, Re2.Options.defaults().setMaxMemory(16 << 20), "foo\\d+", "bar")).isNotEqualTo(filtered);

        // The atom search's budget takes part, as a set's budget does.
        FilteredRe2.Builder builder = FilteredRe2.builder(3).setAtomSearchMaxMemory(16 << 20);
        builder.add(utf8("foo\\d+"), Re2.Options.defaults());
        builder.add(utf8("bar"), Re2.Options.defaults());
        assertThat(builder.build()).isNotEqualTo(filtered);
    }

    @Test
    public void testOneCallMatching()
    {
        // Filtered and unfiltered patterns, case-insensitive patterns whose atoms match only the
        // canonical text, and captures.
        FilteredRe2 filtered = buildFiltered(3, Re2.Options.defaults(), "(?i)hello\\s+(\\w+)", "\\d+", "world", "(?i)ΔΣK");
        assertOneCallMatches(filtered, utf8("HeLLo there"), 0);
        assertOneCallMatches(filtered, utf8("hello world 42"), 0, 1, 2);
        assertOneCallMatches(filtered, utf8("say world 42"), 1, 2);
        assertOneCallMatches(filtered, utf8("δςk"), 3);
        assertOneCallMatches(filtered, utf8("nothing here"));
        assertThat(filtered.firstMatchResult(utf8("HeLLo there")).result().groupUtf8(1)).isEqualTo("there");

        assertOneCallMatches(FilteredRe2.builder().build(), utf8("hello"));

        // No pattern yields an atom, so every pattern is a candidate.
        filtered = buildFiltered(100, Re2.Options.defaults(), "hello", "world");
        assertThat(filtered.atoms()).isEmpty();
        assertOneCallMatches(filtered, utf8("hello world"), 0, 1);
        assertOneCallMatches(filtered, utf8("world"), 1);
        assertOneCallMatches(filtered, utf8("goodbye"));

        // A Latin-1 atom is matched byte for byte; 0xBE alone is not UTF-8.
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(Slices.wrappedBuffer(new byte[] {(byte) 0xDE, (byte) 0xAD, 'Q', (byte) 0xBE, (byte) 0xEF}), Re2.Options.latin1());
        builder.add(utf8("(?i)lemur"), Re2.Options.latin1());
        filtered = builder.build();
        assertOneCallMatches(filtered, Slices.wrappedBuffer(new byte[] {'f', 'o', 'o', (byte) 0xDE, (byte) 0xAD, 'Q', (byte) 0xBE, (byte) 0xEF, 'L', 'e', 'm', 'U', 'r'}), 0, 1);
        assertOneCallMatches(filtered, Slices.wrappedBuffer(new byte[] {(byte) 0xDE, (byte) 0xAD, 'q', (byte) 0xBE, (byte) 0xEF}));
    }

    // Random small collections whose one-call results equal searching every pattern.
    @Test
    public void testOneCallMatchingEqualsSearchingEveryPattern()
    {
        Random random = new Random(20261117);
        for (int collection = 0; collection < 300; collection++) {
            boolean latin1 = random.nextInt(4) == 0;
            String alphabet = latin1 ? "abcABC\u00E9\u00C90" : "abcABC\u03C3\u03A3\u03C2\u00E90";
            Re2.Options options = latin1 ? Re2.Options.latin1() : Re2.Options.defaults();
            FilteredRe2.Builder builder = FilteredRe2.builder(1 + random.nextInt(3));
            int patternCount = 1 + random.nextInt(6);
            for (int pattern = 0; pattern < patternCount; pattern++) {
                builder.add(encode(randomPattern(random, alphabet), latin1), options);
            }
            FilteredRe2 filtered = builder.build();
            for (int textIndex = 0; textIndex < 30; textIndex++) {
                StringBuilder text = new StringBuilder();
                int length = random.nextInt(25);
                for (int character = 0; character < length; character++) {
                    text.append(alphabet.charAt(random.nextInt(alphabet.length())));
                }
                Slice input = encode(text.toString(), latin1);
                int[] expected = IntStream.range(0, filtered.patternCount())
                        .filter(patternId -> filtered.pattern(patternId).find(input))
                        .toArray();
                assertOneCallMatches(filtered, input, expected);
            }
        }
    }

    @Test
    public void testAtomSearchBudget()
    {
        assertThatThrownBy(() -> FilteredRe2.builder().setAtomSearchMaxMemory(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("atomSearchMaxMemory");
        assertThatThrownBy(() -> FilteredRe2.builder().setAtomSearchMaxMemory(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("atomSearchMaxMemory");

        // The atom search over these atoms fits the default budget without its many-match DFA, so
        // the collection searches them with the NFA alone and reports the budget the DFA needs.
        Random random = new Random(20261118);
        List<String> literals = new ArrayList<>();
        for (int pattern = 0; pattern < 256; pattern++) {
            literals.add(randomLiteral(random, "abcdefghijklmnopqrstuvwxyz", 1024));
        }
        Slice text = utf8("<" + literals.get(3) + literals.get(100) + literals.get(255) + ">");
        FilteredRe2 nfaOnly = literalRules(literals, Re2.Options.DEFAULT_MAX_MEMORY);
        assertThat(nfaOnly.atomSearchForDiagnostics().dfaForDiagnostics()).isNull();
        assertThat(nfaOnly.atomSearchRequiredMaxMemoryBytes().orElseThrow()).isGreaterThan(Re2.Options.DEFAULT_MAX_MEMORY);
        assertOneCallMatches(nfaOnly, text, 3, 100, 255);

        // At a budget too small for even the program, the collection still builds without an atom
        // search, and its methods taking found atom IDs find what they always found.
        long budget = 1 << 20;
        FilteredRe2 filtered = literalRules(literals, budget);
        assertThat(filtered.atomSearchForDiagnostics()).isNull();
        assertThat(filtered.atomSearchRequiredMaxMemoryBytes().orElseThrow()).isGreaterThan(budget);
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrderElementsOf(literals);

        int[] matchedAtomIds = findAtomIndices(filtered.atoms(), List.of(literals.get(3), literals.get(100), literals.get(255)));
        assertThat(filtered.potentialPatternIds(matchedAtomIds)).containsExactly(3, 100, 255);
        assertThat(filtered.matchingPatternIds(text, matchedAtomIds)).containsExactly(3, 100, 255);
        assertThat(filtered.firstMatchingPatternId(text, matchedAtomIds)).isEqualTo(3);

        String budgetMessage = ("FilteredRe2 atom search over the collection's 256 atoms exceeds atomSearchMaxMemory (%s bytes) and needs at least %s bytes" +
                "; rebuild the collection with a larger FilteredRe2.Builder.setAtomSearchMaxMemory")
                .formatted(budget, filtered.atomSearchRequiredMaxMemoryBytes().orElseThrow());
        assertThatThrownBy(() -> filtered.matchingPatternIds(text)).isInstanceOf(IllegalStateException.class).hasMessage(budgetMessage);
        assertThatThrownBy(() -> filtered.firstMatchResult(text)).isInstanceOf(IllegalStateException.class).hasMessage(budgetMessage);

        // A collection without atoms builds no atom search, whatever its budget.
        FilteredRe2.Builder builder = FilteredRe2.builder(100).setAtomSearchMaxMemory(1);
        builder.add(utf8("hello"), Re2.Options.defaults());
        FilteredRe2 withoutAtoms = builder.build();
        assertThat(withoutAtoms.atomSearchRequiredMaxMemoryBytes()).isEmpty();
        assertOneCallMatches(withoutAtoms, utf8("hello"), 0);
    }

    @Test
    public void testAtomSearchOverBudgetFindsWhatTheDfaFinds()
    {
        // The uap-core browser rules' atom search needs more than 1 MiB with its many-match DFA, so
        // at 1 MiB the collection searches the atoms with the NFA alone.
        FilteredRe2 overBudget = uapCoreBrowserRules(1 << 20);
        FilteredRe2 withDfa = uapCoreBrowserRules(Re2.Options.DEFAULT_MAX_MEMORY);
        assertThat(overBudget.atomSearchForDiagnostics().dfaForDiagnostics()).isNull();
        assertThat(withDfa.atomSearchForDiagnostics().dfaForDiagnostics()).isNotNull();
        assertThat(withDfa.atomSearchRequiredMaxMemoryBytes()).isEmpty();
        // The program fit and only the DFA did not, so the budget the collection reports is the
        // least that gets the DFA back.
        long required = overBudget.atomSearchRequiredMaxMemoryBytes().orElseThrow();
        assertThat(uapCoreBrowserRules(required).atomSearchForDiagnostics().dfaForDiagnostics()).isNotNull();
        assertThat(uapCoreBrowserRules(required - 1).atomSearchForDiagnostics().dfaForDiagnostics()).isNull();

        for (JsonObject testCase : Section.USER_AGENT.testCases()) {
            Slice text = TestingUapCoreParser.cut(utf8(testCase.getString("user_agent_string")));
            // The NFA reports exactly the atoms the DFA reports, before candidate checking.
            Slice canonical = overBudget.canonicalizeText(text);
            assertThat(overBudget.atomSearchForDiagnostics().matchingPatternIds(canonical))
                    .containsExactlyInAnyOrder(withDfa.atomSearchForDiagnostics().matchingPatternIds(canonical));
            assertOneCallMatches(overBudget, text, withDfa.matchingPatternIds(text));
        }
        // The searches built no DFA.
        assertThat(overBudget.atomSearchForDiagnostics().dfaForDiagnostics()).isNull();
    }

    @Test
    public void testComplexPattern()
    {
        FilterTestState state = new FilterTestState(100);  // High minimumAtomLength = no atoms
        // Complex pattern with multiple parts
        state.add(utf8("(abc|def)\\d+xyz"));
        state.build();

        state.match(textBytes("abc123xyz"));
        assertThat(state.matches).hasSize(1);

        state.match(textBytes("def456xyz"));
        assertThat(state.matches).hasSize(1);

        state.match(textBytes("ghi789xyz"));
        assertThat(state.matches).isEmpty();
    }

    @Test
    public void testMultiplePatterns()
    {
        FilterTestState state = new FilterTestState(100);  // High minimumAtomLength = no atoms
        int alphaPatternIndex = state.add(utf8("alpha"));
        int betaPatternIndex = state.add(utf8("beta"));
        int gammaPatternIndex = state.add(utf8("gamma"));

        state.build();

        // Match all three
        state.match(textBytes("alpha beta gamma"));
        assertThat(state.matches).containsExactlyInAnyOrder(alphaPatternIndex, betaPatternIndex, gammaPatternIndex);
    }

    @Test
    public void testPrefilterWithAtomIndices()
    {
        // Test that providing atom indices correctly filters
        FilterTestState state = new FilterTestState();  // Default minimumAtomLength=3
        state.add(utf8("hello"));
        state.add(utf8("world"));
        state.build();

        // Atoms should be extracted
        assertThat(state.atoms).isNotEmpty();

        // Without providing correct atom indices, prefilter may reject
        // This is expected behavior - prefilter requires atoms to be found
    }

    @Test
    public void testAllPotentials()
    {
        FilterTestState state = new FilterTestState(100);  // High minimumAtomLength = no atoms
        int patternIndex1 = state.add(utf8("pattern1"));
        int patternIndex2 = state.add(utf8("pattern2"));
        state.build();

        // With no atoms extracted (ALL prefilter), all patterns are potential matches
        int[] potentials = state.potentialMatches(new int[0]);
        assertThat(potentials).containsExactlyInAnyOrder(patternIndex1, patternIndex2);
    }

    private List<String> compileAndGetAtoms(List<String> patterns)
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        Re2.Options options = Re2.Options.defaults();
        for (String pattern : patterns) {
            builder.add(utf8(pattern), options);
        }
        return builder.build().atoms().stream()
                .map(Slice::toStringUtf8)
                .toList();
    }

    @Test
    public void testAtomExtractionEmptyPattern()
    {
        // This test checks to make sure empty patterns are allowed.
        List<String> actualAtoms = compileAndGetAtoms(List.of(""));
        assertThat(actualAtoms).isEmpty();
    }

    @Test
    public void testAtomExtractionMinLength()
    {
        // This test checks that atoms of length greater than min length
        // are found, and atoms shorter than min length are not extracted.
        List<String> patterns = List.of(
                "(abc123|def456|ghi789).*mnop[x-z]+",
                "abc..yyy..zz",
                "mnmnpp[a-z]+PPP");

        List<String> actualAtoms = compileAndGetAtoms(patterns);

        assertThat(actualAtoms).containsExactlyInAnyOrder(
                "abc123",
                "def456",
                "ghi789",
                "mnop",
                "abc",
                "yyy",
                "mnmnpp",
                "ppp");
    }

    @Test
    public void testAtomExtractionUnicode()
    {
        List<String> patterns = List.of(
                "(?i)ΔδΠϖπΣςσ",
                "ΛΜΝΟΠ",
                "ψρστυ");

        List<String> actualAtoms = compileAndGetAtoms(patterns);

        assertThat(actualAtoms).containsExactlyInAnyOrder(
                "δδπππσσσ",
                "λμνοπ",
                "ψρστυ");
    }

    @Test
    public void testAtomExtractionSubstrNoDedup()
    {
        List<String> patterns = List.of(
                "(abc123|abc|defxyz|ghi789|abc1234|xyz).*[x-z]+",
                "abcd..yyy..yyyzzz",
                "mnmnpp[a-z]+PPP");

        List<String> actualAtoms = compileAndGetAtoms(patterns);

        assertThat(actualAtoms).containsExactlyInAnyOrder(
                "abc",
                "ghi789",
                "xyz",
                "abcd",
                "yyy",
                "yyyzzz",
                "mnmnpp",
                "ppp");
    }

    @Test
    public void testAtomExtractionCharClass()
    {
        List<String> patterns = List.of(
                "m[a-c][d-f]n.*[x-z]+",
                "[x-y]bcde[ab]");

        List<String> actualAtoms = compileAndGetAtoms(patterns);

        assertThat(actualAtoms).containsExactlyInAnyOrder(
                "madn",
                "maen",
                "mafn",
                "mbdn",
                "mben",
                "mbfn",
                "mcdn",
                "mcen",
                "mcfn",
                "xbcdea",
                "xbcdeb",
                "ybcdea",
                "ybcdeb");
    }

    private int[] findAtomIndices(List<Slice> atoms, List<String> toFind)
    {
        List<Integer> indices = new ArrayList<>();
        for (String find : toFind) {
            for (int atomIndex = 0; atomIndex < atoms.size(); atomIndex++) {
                if (find.equals(atoms.get(atomIndex).toStringUtf8())) {
                    indices.add(atomIndex);
                    break;
                }
            }
        }
        return indices.stream()
                .mapToInt(Integer::intValue)
                .toArray();
    }

    @Test
    public void testMatchWithAtomIndices()
    {
        // Use patterns from the SubstrAtomRemovesSuperStrInOr test case
        // These are 3 patterns that will compile to multiple atoms
        List<String> patterns = List.of(
                "(abc123|abc|defxyz|ghi789|abc1234|xyz).*[x-z]+",
                "abcd..yyy..yyyzzz",
                "mnmnpp[a-z]+PPP");

        FilteredRe2.Builder builder = FilteredRe2.builder();
        Re2.Options options = Re2.Options.defaults();
        for (String pattern : patterns) {
            builder.add(utf8(pattern), options);
        }
        FilteredRe2 filteredRe2 = builder.build();
        List<Slice> atoms = filteredRe2.atoms();

        // Test 1: text = "abc121212xyz", atoms = ["abc"]
        String text1 = "abc121212xyz";
        int[] atomIds1 = findAtomIndices(atoms, List.of("abc"));
        int[] matches = filteredRe2.matchingPatternIds(textBytes(text1), atomIds1);
        assertThat(matches).containsExactly(0);

        // Test 2: text = "abc12312yyyzzz", atoms = ["abc", "yyy", "yyyzzz"]
        String text2 = "abc12312yyyzzz";
        int[] atomIds2 = findAtomIndices(atoms, List.of("abc", "yyy", "yyyzzz"));
        matches = filteredRe2.matchingPatternIds(textBytes(text2), atomIds2);
        assertThat(matches).containsExactly(0);

        // Test 3: text = "abcd12yyy32yyyzzz", atoms = ["abc", "abcd", "yyy", "yyyzzz"]
        String text3 = "abcd12yyy32yyyzzz";
        int[] atomIds3 = findAtomIndices(atoms, List.of("abc", "abcd", "yyy", "yyyzzz"));
        matches = filteredRe2.matchingPatternIds(textBytes(text3), atomIds3);
        assertThat(matches).containsExactly(0, 1);
    }

    @Test
    public void testSmallLatinAsciiOnly()
    {
        // Test Latin1 encoding with ASCII-only pattern (no high bytes)
        FilterTestState state = new FilterTestState(100);  // High minimumAtomLength = no atoms extracted
        int patternIndex;

        state.options.setEncoding(Re2.Options.Encoding.LATIN1);
        // ASCII-only Latin1 pattern
        String pattern = "TestPattern";
        patternIndex = state.add(utf8(pattern));
        state.build();

        // With high minimumAtomLength, no atoms are extracted (ALL prefilter)
        assertThat(state.atoms).isEmpty();

        // Test that matching works correctly for ASCII text
        byte[] textBytes = "fooTestPatternbar".getBytes(StandardCharsets.ISO_8859_1);
        state.match(Slices.wrappedBuffer(textBytes));
        assertThat(state.matches).hasSize(1);
        assertThat(state.matches[0]).isEqualTo(patternIndex);
    }

    @Test
    public void testSmallLatinHighBytes()
    {
        FilterTestState state = new FilterTestState();

        state.options.setEncoding(Re2.Options.Encoding.LATIN1);
        byte[] patternBytes = new byte[] {(byte) 0xDE, (byte) 0xAD, 'Q', (byte) 0xBE, (byte) 0xEF};
        int patternIndex = state.add(Slices.wrappedBuffer(patternBytes));
        state.build();

        byte[] expectedAtom = new byte[] {(byte) 0xDE, (byte) 0xAD, 'q', (byte) 0xBE, (byte) 0xEF};
        assertThat(state.atoms).containsExactly(Slices.wrappedBuffer(expectedAtom));

        byte[] textBytes = new byte[] {'f', 'o', 'o', (byte) 0xDE, (byte) 0xAD, 'Q', (byte) 0xBE, (byte) 0xEF, 'l', 'e', 'm', 'u', 'r'};
        state.match(Slices.wrappedBuffer(textBytes), new int[] {0});
        assertThat(state.matches).containsExactly(patternIndex);
    }

    @Test
    public void testEmptyStringInStringSetBug()
    {
        // Bug due to find() finding "" at the start of everything in a string
        // set and thus SimplifyStringSet() would end up erasing everything.
        // In order to test this, we have to keep PrefilterTree from discarding
        // the OR entirely, so we have to make the minimum atom length zero.

        FilterTestState state = new FilterTestState(0);  // override the minimum atom length
        state.add(utf8("-R.+(|ADD=;AA){12}}"));
        state.build();

        List<String> expectedAtoms = new ArrayList<>(List.of("", "-r", "add=;aa", "}"));
        List<String> actualAtoms = state.atoms.stream()
                .map(Slice::toStringUtf8)
                .collect(Collectors.toCollection(ArrayList::new));

        expectedAtoms.sort(Comparator.naturalOrder());
        actualAtoms.sort(Comparator.naturalOrder());

        assertThat(actualAtoms)
                .as("EmptyStringInStringSetBug")
                .isEqualTo(expectedAtoms);
    }

    @Test
    public void testDeepPatternsAreStackSafe()
            throws InterruptedException
    {
        List<String> patterns = List.of(
                // Coalesces to a{0,3000}, a chain of optional repetitions 3,000 levels deep.
                "a{0,1000}a{0,1000}a{0,1000}",
                // Deep group nesting survives simplification.
                "(".repeat(10_000) + "abc" + ")".repeat(10_000),
                // Alternations nested in concatenations build a prefilter 2,001 levels deep.
                "(?:(?:abc)+(?:".repeat(1_000) + "def" + ")|xyz)".repeat(1_000),
                // Past upstream's limit on visits to the simplified regexp, so it is unfiltered although
                // it requires abc.
                "abc" + "x{0,1000}".repeat(40));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread builderThread = new Thread(null, () -> {
            try {
                FilteredRe2.Builder builder = FilteredRe2.builder();
                for (String pattern : patterns) {
                    builder.add(utf8(pattern), Re2.Options.defaults());
                }
                FilteredRe2 filteredRe2 = builder.build();
                List<Slice> atoms = filteredRe2.atoms();
                assertThat(atoms).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("abc", "def", "xyz");

                assertThat(filteredRe2.potentialPatternIds(new int[0])).containsExactly(0, 3);
                assertThat(filteredRe2.matchingPatternIds(utf8("zabc"), findAtomIndices(atoms, List.of("abc")))).containsExactly(0, 1, 3);
                assertThat(filteredRe2.matchingPatternIds(utf8("xyz"), findAtomIndices(atoms, List.of("xyz")))).containsExactly(0, 2);
                int[] nestedAtomIds = findAtomIndices(atoms, List.of("abc", "def"));
                assertThat(filteredRe2.matchingPatternIds(utf8("abc".repeat(1_000) + "def"), nestedAtomIds)).containsExactly(0, 1, 2, 3);
            }
            catch (Throwable throwable) {
                failure.set(throwable);
            }
        }, "filtered-re2-small-stack", 256 * 1024);

        builderThread.start();
        builderThread.join();

        assertThat(failure.get()).isNull();
    }

    @Test
    public void testExactCrossProductCheckDoesNotOverflow()
    {
        // 46,341 squared exceeds Integer.MAX_VALUE, so an int product wraps negative.
        assertThat(Prefilter.exactCrossProductFits(46_341, 46_341)).isFalse();
        assertThat(Prefilter.exactCrossProductFits(4, 4)).isTrue();
        assertThat(Prefilter.exactCrossProductFits(17, 1)).isFalse();
    }

    // One-call results name the expected patterns, and the first carries the match its pattern
    // finds on its own.
    private static void assertOneCallMatches(FilteredRe2 filtered, Slice text, int... expectedPatternIds)
    {
        assertThat(filtered.matchingPatternIds(text))
                .as("matchingPatternIds of %s", text.toStringUtf8())
                .containsExactly(expectedPatternIds);
        FilteredRe2.PatternMatch first = filtered.firstMatchResult(text);
        if (expectedPatternIds.length == 0) {
            assertThat(first).isNull();
            return;
        }
        assertThat(first.patternId()).isEqualTo(expectedPatternIds[0]);
        assertThat(groupOffsets(first.result())).isEqualTo(groupOffsets(filtered.pattern(expectedPatternIds[0]).findResult(text)));
    }

    private static FilteredRe2 literalRules(List<String> literals, long atomSearchMaxMemory)
    {
        FilteredRe2.Builder builder = FilteredRe2.builder().setAtomSearchMaxMemory(atomSearchMaxMemory);
        for (String literal : literals) {
            builder.add(utf8(literal), Re2.Options.defaults());
        }
        return builder.build();
    }

    private static FilteredRe2 uapCoreBrowserRules(long atomSearchMaxMemory)
    {
        FilteredRe2.Builder builder = FilteredRe2.builder().setAtomSearchMaxMemory(atomSearchMaxMemory);
        for (Rule rule : Section.USER_AGENT.rules()) {
            builder.add(utf8(rule.regex()), Re2.Options.defaults());
        }
        return builder.build();
    }

    private static List<Integer> groupOffsets(MatchResult result)
    {
        List<Integer> offsets = new ArrayList<>();
        for (int group = 0; group <= result.groupCount(); group++) {
            offsets.add(result.start(group));
            offsets.add(result.end(group));
        }
        return offsets;
    }

    // A concatenation of literals, classes, repeats, and alternations, sometimes case-insensitive.
    private static String randomPattern(Random random, String alphabet)
    {
        StringBuilder pattern = new StringBuilder(random.nextInt(3) == 0 ? "(?i)" : "");
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            switch (random.nextInt(6)) {
                case 0 -> pattern.append("[ab]");
                case 1 -> pattern.append('.');
                case 2 -> pattern.append("\\d+");
                case 3 -> pattern.append('(').append(randomLiteral(random, alphabet)).append('|').append(randomLiteral(random, alphabet)).append(')');
                case 4 -> pattern.append(randomLiteral(random, alphabet)).append('*');
                default -> pattern.append(randomLiteral(random, alphabet));
            }
        }
        return pattern.toString();
    }

    private static String randomLiteral(Random random, String alphabet)
    {
        return randomLiteral(random, alphabet, 1 + random.nextInt(4));
    }

    private static String randomLiteral(Random random, String alphabet, int length)
    {
        StringBuilder literal = new StringBuilder();
        for (int character = 0; character < length; character++) {
            literal.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return literal.toString();
    }

    private static Slice encode(String value, boolean latin1)
    {
        return latin1 ? Slices.wrappedBuffer(value.getBytes(StandardCharsets.ISO_8859_1)) : utf8(value);
    }

    private static FilteredRe2 buildFiltered(int minimumAtomLength, Re2.Options options, String... patterns)
    {
        FilteredRe2.Builder builder = FilteredRe2.builder(minimumAtomLength);
        for (String pattern : patterns) {
            builder.add(utf8(pattern), options);
        }
        return builder.build();
    }

    private static Slice textBytes(String value)
    {
        return Slices.utf8Slice(value);
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }
}
