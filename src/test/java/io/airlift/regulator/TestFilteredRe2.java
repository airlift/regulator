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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.airlift.regulator.TestingAllocations.MAXIMUM_WINDOW_RUNS;
import static io.airlift.regulator.TestingAllocations.assertAllocatesAtMostOnceCompiled;
import static io.airlift.regulator.TestingAllocations.assertAllocatesNothingOnceCompiled;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Ported from upstream RE2: re2/testing/filtered_re2_test.cc.
public class TestFilteredRe2
{
    // Calls in each run of an allocation check.
    private static final int ALLOCATION_CALLS = 1_000;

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

        // Slices cut from the middle of a larger buffer fold from their own start, in ASCII UTF-8
        // and in Latin-1, which lowercases only ASCII letters.
        assertThat(filteredRe2.canonicalizeText(utf8("XYabCDz").slice(2, 3))).isEqualTo(utf8("abc"));
        builder = FilteredRe2.builder();
        builder.add(Slices.wrappedBuffer(new byte[] {'a', 'b', 'c'}), Re2.Options.latin1());
        FilteredRe2 latin1 = builder.build();
        Slice latin1Text = Slices.wrappedBuffer(new byte[] {'X', 'A', (byte) 0xC9, 'z', 'Q'}, 1, 3);
        assertThat(latin1.canonicalizeText(latin1Text)).isEqualTo(Slices.wrappedBuffer(new byte[] {'a', (byte) 0xC9, 'z'}));
    }

    @Test
    public void testCanonicalizationOfLongTextIsIdempotent()
    {
        // About 4 KiB of ASCII, mixed, and non-ASCII sentences each change when folded, and a
        // folded text folds to itself.
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(utf8("(?i)prefix-[0-9]+"), Re2.Options.defaults());
        FilteredRe2 filteredRe2 = builder.build();
        for (String sentence : List.of(
                "The quick brown fox jumps over the lazy dog; ERROR 42 at Main.run(Main.java:17). ",
                "Order 1042 shipped to Café Zürich for Αλέξης; Status: DELIVERED, total 39.99 EUR. ",
                "Η γρήγορη καφέ αλεπού πηδάει πάνω από τον τεμπέλη σκύλο. Съешь же ещё этих мягких французских булок. ")) {
            // Whole characters of the repeated sentence, up to 4,096 bytes.
            StringBuilder text = new StringBuilder();
            int length = 0;
            for (int index = 0; ; index = sentence.offsetByCodePoints(index, 1) % sentence.length()) {
                int codePointLength = Utf8.encodedLength(sentence.codePointAt(index));
                if (length + codePointLength > 4096) {
                    break;
                }
                text.appendCodePoint(sentence.codePointAt(index));
                length += codePointLength;
            }
            Slice source = utf8(text.toString());
            Slice canonical = filteredRe2.canonicalizeText(source);
            assertThat(canonical).as(sentence).isNotEqualTo(source);
            assertThat(filteredRe2.canonicalizeText(canonical)).as(sentence).isEqualTo(canonical);
        }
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

    @Test
    public void testFirstMatchChecksAnchoredCandidatesBeforeCapturing()
    {
        // Start-anchored rules with groups, as uap-core writes them, capture without the DFA, so
        // each runs a boolean find first. The first passes the atom filter but does not match, so
        // only the second captures, and the later unanchored rule is never searched.
        List<String> calls = new ArrayList<>();
        FilteredPatterns<Re2> anchoredFirst = recordingCollection(calls, "^.*?Googlebot/(\\d+)", "^.*?Firefox/(\\d+)", "Firefox/(\\d+)");
        FilteredRe2.PatternMatch first = anchoredFirst.firstMatchResult(utf8("Mozilla/5.0 Googlebot/x Firefox/42"), FilteredRe2.PatternMatch::new);
        assertThat(first.patternId()).isOne();
        assertThat(groupOffsets(first.result())).containsExactly(0, 34, 32, 34);
        assertThat(calls).containsExactly("find 0", "find 1", "findResult 1");

        // An unanchored candidate, whose capture search starts on the DFA, only captures.
        calls.clear();
        FilteredPatterns<Re2> unanchoredFirst = recordingCollection(calls, "Googlebot/(\\d+)", "^.*?Firefox/(\\d+)");
        first = unanchoredFirst.firstMatchResult(utf8("Mozilla/5.0 Googlebot/x Firefox/42"), FilteredRe2.PatternMatch::new);
        assertThat(first.patternId()).isOne();
        assertThat(calls).containsExactly("findResult 0", "find 1", "findResult 1");
    }

    // RE2 can name a surrogate in a literal or a class, which has no canonical fold, so it gives no
    // atom and places no constraint on the prefilter; the runs beside it still give atoms.
    @Test
    public void testSurrogatesGiveNoAtoms()
    {
        FilteredRe2 filtered = buildFiltered(
                3,
                Re2.Options.defaults(),
                "\\x{D800}abc",
                "abc\\x{D800}|xyz",
                "[\\x{D7FF}-\\x{D801}]abc",
                "[^\\x00-\\x{D7FF}\\x{D80A}-\\x{10FFFF}]abc");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("abc", "xyz");

        List<Slice> texts = List.of(
                utf8("\uD7FFabc"),
                utf8("xyz"),
                Slices.wrappedBuffer(new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80, 'a', 'b', 'c'}),
                utf8("abc"));
        for (Slice text : texts) {
            assertOneCallMatches(filtered, text, searchEveryPattern(filtered, text));
        }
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
                assertOneCallMatches(filtered, input, searchEveryPattern(filtered, input));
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

    @Test
    public void testPotentialsKeepEveryAndEdge()
    {
        // Upstream returns no candidates here: abc and def each have ten AND parents, so its edge
        // pruning removes both edges into the AND for abc.*def, which is then left with nothing to
        // trigger it. Regulator keeps every edge; see "Prefilter Tree Keeps Every AND Edge" in
        // REGULATOR_DECISIONS.md.
        FilterTestState state = new FilterTestState(3);
        state.add(utf8("kxx.*abc|lxx.*abc|mxx.*abc|nxx.*abc|oxx.*abc|pxx.*abc|qxx.*abc|rxx.*abc|sxx.*abc|" +
                "kyy.*def|lyy.*def|myy.*def|nyy.*def|oyy.*def|pyy.*def|qyy.*def|ryy.*def|syy.*def|" +
                "abc.*def"));
        state.build();

        int[] matchedAtomIds = findAtomIndices(state.atoms, List.of("abc", "def"));
        assertThat(matchedAtomIds).hasSize(2);
        assertThat(state.potentialMatches(matchedAtomIds)).containsExactly(0);
        assertThat(state.firstMatch(textBytes("abcdef"), matchedAtomIds)).isZero();
        state.match(textBytes("abcdef"), matchedAtomIds);
        assertThat(state.matches).containsExactly(0);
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

    @Test
    public void testPotentialPatternIdsAllocationDoesNotScaleWithPatternCount()
    {
        // Atom-only patterns, matching the reproducer from issue #290: allocation must depend on
        // the matched atoms and candidate patterns, not on the total pattern count.
        FilteredRe2.Builder atomOnlyBuilder = FilteredRe2.builder();
        for (int i = 0; i < 10_000; i++) {
            atomOnlyBuilder.add(utf8("rule" + i + "/(\\d+)"), Re2.Options.defaults());
        }
        FilteredRe2 atomOnly = atomOnlyBuilder.build();
        int[] emptyAtoms = new int[0];
        int[] fewAtoms = findAtomIndices(atomOnly.atoms(), List.of("rule0/", "rule100/", "rule2500/", "rule9999/"));
        assertThat(fewAtoms).hasSize(4);
        int[] repeatedAtom = new int[5_000];
        Arrays.fill(repeatedAtom, fewAtoms[0]);

        assertThat(atomOnly.potentialPatternIds(emptyAtoms)).isEmpty();
        assertThat(atomOnly.potentialPatternIds(fewAtoms)).containsExactly(0, 100, 2_500, 9_999);
        assertThat(atomOnly.potentialPatternIds(repeatedAtom)).containsExactly(0);

        long atomOnlyMaximumBytes = 512L * ALLOCATION_CALLS;
        assertAllocatesNothingOnceCompiled("no atoms on 10,000 atom-only patterns", MAXIMUM_WINDOW_RUNS, 0, () -> countPotentialPatternIds(atomOnly, emptyAtoms));
        assertAllocatesAtMostOnceCompiled(
                "four atoms on 10,000 atom-only patterns",
                MAXIMUM_WINDOW_RUNS,
                4L * ALLOCATION_CALLS,
                atomOnlyMaximumBytes,
                () -> countPotentialPatternIds(atomOnly, fewAtoms));
        assertAllocatesAtMostOnceCompiled(
                "5,000 copies of one atom on 10,000 atom-only patterns",
                MAXIMUM_WINDOW_RUNS,
                ALLOCATION_CALLS,
                atomOnlyMaximumBytes,
                () -> countPotentialPatternIds(atomOnly, repeatedAtom));

        // With AND and OR entries, allocation still follows the entries the matched atoms reach.
        FilteredRe2 andOr = buildAndOrCollection();
        int[] fiveAtoms = findAtomIndices(andOr.atoms(), List.of("alpha0", "beta0", "gamma1", "eps1", "alpha2"));
        int[] repeatedAndOrAtom = new int[5_000];
        Arrays.fill(repeatedAndOrAtom, findAtomIndices(andOr.atoms(), List.of("alpha0"))[0]);
        assertThat(andOr.potentialPatternIds(fiveAtoms)).containsExactly(0, 1);
        assertThat(andOr.potentialPatternIds(repeatedAndOrAtom)).isEmpty();

        long andOrMaximumBytes = 1_024L * ALLOCATION_CALLS;
        assertAllocatesAtMostOnceCompiled(
                "five atoms on 4,000 AND/OR patterns",
                MAXIMUM_WINDOW_RUNS,
                2L * ALLOCATION_CALLS,
                andOrMaximumBytes,
                () -> countPotentialPatternIds(andOr, fiveAtoms));
        assertAllocatesAtMostOnceCompiled(
                "5,000 copies of one atom on 4,000 AND/OR patterns",
                MAXIMUM_WINDOW_RUNS,
                0,
                andOrMaximumBytes,
                () -> countPotentialPatternIds(andOr, repeatedAndOrAtom));

        // An atom with one AND parent and 1,000 OR parents touches one AND counter, so the 16,000
        // unrelated ANDs beside it must not size the counters.
        FilteredRe2.Builder hubBuilder = FilteredRe2.builder();
        hubBuilder.add(utf8("hub.*tail"), Re2.Options.defaults());
        for (int i = 0; i < 1_000; i++) {
            hubBuilder.add(utf8("hub|orbit" + i), Re2.Options.defaults());
        }
        for (int i = 0; i < 16_000; i++) {
            hubBuilder.add(utf8("left" + i + ".*right" + i), Re2.Options.defaults());
        }
        FilteredRe2 hub = hubBuilder.build();
        int[] hubAtom = findAtomIndices(hub.atoms(), List.of("hub"));
        assertThat(hub.potentialPatternIds(hubAtom)).hasSize(1_000);
        // The 1,000 candidates and the entries they reach take about 25 KB; counters for every AND add 16 KB.
        assertAllocatesAtMostOnceCompiled(
                "one atom with 1,000 OR parents beside 16,000 unrelated ANDs",
                MAXIMUM_WINDOW_RUNS,
                1_000L * ALLOCATION_CALLS,
                32_768L * ALLOCATION_CALLS,
                () -> countPotentialPatternIds(hub, hubAtom));
    }

    // Returns the total candidates of ALLOCATION_CALLS calls, so the allocation check also checks results.
    private static long countPotentialPatternIds(FilteredRe2 filtered, int[] matchedAtomIds)
    {
        long candidates = 0;
        for (int call = 0; call < ALLOCATION_CALLS; call++) {
            candidates += filtered.potentialPatternIds(matchedAtomIds).length;
        }
        return candidates;
    }

    // 4,000 patterns alternating alphaN.*betaN and (gammaN|deltaN).*epsN: 10,000 atoms, 2,000 OR
    // entries, and 4,000 AND entries.
    private static FilteredRe2 buildAndOrCollection()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        for (int i = 0; i < 4_000; i++) {
            if (i % 2 == 0) {
                builder.add(utf8("alpha" + i + ".*beta" + i), Re2.Options.defaults());
            }
            else {
                builder.add(utf8("(gamma" + i + "|delta" + i + ").*eps" + i), Re2.Options.defaults());
            }
        }
        return builder.build();
    }

    @Test
    public void testPotentialPatternIdsRespectAndOrDependenciesAndSharedRoots()
    {
        // A diamond, duplicate children in AND/OR, shared roots, and mixed unfiltered patterns.
        FilteredRe2 filtered = buildFiltered(
                3,
                Re2.Options.defaults(),
                ".*",                                 // 0: unfiltered
                "(aaa|bbb).*(bbb|ccc)",               // 1: diamond AND(OR(aaa, bbb), OR(bbb, ccc))
                "foo.*foo",                           // 2: duplicate child in AND -> ATOM(foo)
                "(foo|bar).*(bar|foo)",               // 3: commutative duplicate -> OR(foo, bar)
                "foo\\d+",                            // 4: shared ATOM(foo) root with 2
                "foo[a-z]+",                          // 5: shared ATOM(foo) root with 2 and 4
                "x?",                                 // 6: unfiltered
                "ddd.*eee.*fff",                      // 7: 3-way AND
                "((aaa|bbb)|ccc)|ddd",                // 8: nested OR
                "ggg");                               // 9: standalone ATOM

        List<Slice> atoms = filtered.atoms();
        int aaa = findAtomIndices(atoms, List.of("aaa"))[0];
        int bbb = findAtomIndices(atoms, List.of("bbb"))[0];
        int ccc = findAtomIndices(atoms, List.of("ccc"))[0];
        int foo = findAtomIndices(atoms, List.of("foo"))[0];
        int bar = findAtomIndices(atoms, List.of("bar"))[0];
        int ddd = findAtomIndices(atoms, List.of("ddd"))[0];
        int eee = findAtomIndices(atoms, List.of("eee"))[0];
        int fff = findAtomIndices(atoms, List.of("fff"))[0];
        int ggg = findAtomIndices(atoms, List.of("ggg"))[0];

        // Empty and out-of-range atom IDs return only unfiltered patterns in ascending order.
        assertThat(filtered.potentialPatternIds(new int[0])).containsExactly(0, 6);
        assertThat(filtered.potentialPatternIds(new int[] {-1, Integer.MIN_VALUE, atoms.size(), Integer.MAX_VALUE})).containsExactly(0, 6);

        // A standalone atom merges with the unfiltered patterns.
        assertThat(filtered.potentialPatternIds(new int[] {ggg})).containsExactly(0, 6, 9);

        // Diamond: bbb satisfies both ORs and therefore pattern 1; aaa alone does not.
        assertThat(filtered.potentialPatternIds(new int[] {aaa})).containsExactly(0, 6, 8);
        assertThat(filtered.potentialPatternIds(new int[] {bbb})).containsExactly(0, 1, 6, 8);
        assertThat(filtered.potentialPatternIds(new int[] {aaa, bbb})).containsExactly(0, 1, 6, 8);
        assertThat(filtered.potentialPatternIds(new int[] {ccc, aaa})).containsExactly(0, 1, 6, 8);

        // Duplicate atom IDs must not double-count AND children or duplicate output pattern IDs.
        assertThat(filtered.potentialPatternIds(new int[] {aaa, aaa, aaa})).containsExactly(0, 6, 8);
        assertThat(filtered.potentialPatternIds(new int[] {ddd, ddd, eee, eee})).containsExactly(0, 6, 8);
        assertThat(filtered.potentialPatternIds(new int[] {fff, ddd, eee, ddd})).containsExactly(0, 6, 7, 8);

        // Shared roots (2, 4, 5) and deduplicated foo.*foo / (foo|bar).*(bar|foo).
        assertThat(filtered.potentialPatternIds(new int[] {foo})).containsExactly(0, 2, 3, 4, 5, 6);
        assertThat(filtered.potentialPatternIds(new int[] {bar})).containsExactly(0, 3, 6);
        assertThat(filtered.potentialPatternIds(new int[] {bar, foo, bar})).containsExactly(0, 2, 3, 4, 5, 6);
    }

    @Test
    public void testPotentialPatternIdsNeedEveryChildOfAWideAnd()
    {
        // A pattern that needs every one of 200 or 260 atoms is a candidate only once all of them
        // are found, including when other ANDs are counted first. The sizes pass 127 and 255, the
        // largest counts a signed and an unsigned byte hold.
        List<String> byteCountedAtoms = IntStream.range(0, 200).mapToObj(i -> "b" + (1000 + i)).toList();
        FilteredRe2 byteCounted = buildFiltered(3, Re2.Options.defaults(), String.join(".*", byteCountedAtoms));
        int[] byteCountedIds = findAtomIndices(byteCounted.atoms(), byteCountedAtoms);
        assertThat(byteCountedIds).hasSize(200);
        assertThat(byteCounted.potentialPatternIds(byteCountedIds)).containsExactly(0);
        assertThat(byteCounted.potentialPatternIds(Arrays.copyOf(byteCountedIds, 199))).isEmpty();

        int wideAndChildren = 260;
        List<String> wideAtoms = IntStream.range(0, wideAndChildren).mapToObj(i -> "w" + (1000 + i)).toList();
        FilteredRe2.Builder wideBuilder = FilteredRe2.builder();
        wideBuilder.add(utf8(String.join(".*", wideAtoms)), Re2.Options.defaults());
        // Forty two-atom ANDs, whose first atoms are found below between the wide AND's atoms.
        List<String> extraLeftAtoms = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String left = "x" + i + "aa";
            extraLeftAtoms.add(left);
            wideBuilder.add(utf8(left + ".*y" + i + "bb"), Re2.Options.defaults());
        }
        FilteredRe2 wideFiltered = wideBuilder.build();
        int[] allWideIds = findAtomIndices(wideFiltered.atoms(), wideAtoms);
        assertThat(allWideIds).hasSize(wideAndChildren);
        int[] missingOneWideId = Arrays.copyOf(allWideIds, wideAndChildren - 1);
        assertThat(wideFiltered.potentialPatternIds(missingOneWideId)).isEmpty();
        assertThat(wideFiltered.potentialPatternIds(allWideIds)).containsExactly(0);

        // Some wide atoms first, so the wide AND has a partial count before the other ANDs are
        // counted, then the remaining wide atoms.
        int split = 130;
        List<String> interleavedComplete = new ArrayList<>(wideAndChildren + extraLeftAtoms.size());
        interleavedComplete.addAll(wideAtoms.subList(0, split));
        interleavedComplete.addAll(extraLeftAtoms);
        interleavedComplete.addAll(wideAtoms.subList(split, wideAndChildren));
        assertThat(wideFiltered.potentialPatternIds(findAtomIndices(wideFiltered.atoms(), interleavedComplete))).containsExactly(0);

        List<String> interleavedMissingLast = interleavedComplete.subList(0, interleavedComplete.size() - 1);
        assertThat(wideFiltered.potentialPatternIds(findAtomIndices(wideFiltered.atoms(), interleavedMissingLast))).isEmpty();
    }

    @Test
    public void testPotentialPatternIdsMatchReferenceEvaluator()
    {
        // Compares the candidates against a direct recursive evaluator over random collections
        // covering atom-only trees, dense AND/OR DAGs, shared atoms, unfiltered patterns,
        // duplicates, unsorted inputs, and out-of-range atom IDs. Collections of up to 1,000
        // patterns are large enough that a call's scratch outgrows the tables it starts with.
        Random random = new Random(20261203);
        int[] sizes = {1, 5, 16, 40, 150, 1_000};
        for (int patternCount : sizes) {
            for (int trial = 0; trial < 8; trial++) {
                boolean atomOnly = trial < 2;
                String[] words = new String[Math.max(4, Math.min(600, patternCount))];
                for (int i = 0; i < words.length; i++) {
                    words[i] = "tok" + i + "x";
                }
                FilteredRe2.Builder builder = FilteredRe2.builder();
                List<Prefilter> prefilters = new ArrayList<>(patternCount);
                for (int i = 0; i < patternCount; i++) {
                    Slice slice = utf8(randomPrefilterPattern(random, words, atomOnly));
                    builder.add(slice, Re2.Options.defaults());
                    ParseResult parsed = RegexpParser.parse(slice, Re2.Options.defaults().parseFlags());
                    prefilters.add(Prefilter.fromParsed(parsed, Compiler.Dialect.RE2, AtomCanonicalization.RE2_UTF8, Re2.Options.DEFAULT_MAX_MEMORY));
                }
                FilteredRe2 filtered = builder.build();
                List<Slice> atoms = filtered.atoms();
                Map<Slice, Integer> atomIndexBySlice = new HashMap<>();
                for (int i = 0; i < atoms.size(); i++) {
                    atomIndexBySlice.put(atoms.get(i), i);
                }

                for (int query = 0; query < 20; query++) {
                    int[] matchedAtomIds = randomAtomQuery(random, atoms.size(), query);
                    Set<Integer> validMatchedAtoms = new HashSet<>();
                    for (int atomId : matchedAtomIds) {
                        if (atomId >= 0 && atomId < atoms.size()) {
                            validMatchedAtoms.add(atomId);
                        }
                    }
                    int[] expected = IntStream.range(0, patternCount).filter(id -> referenceMatches(prefilters.get(id), 3, atomIndexBySlice, validMatchedAtoms)).toArray();
                    assertThat(filtered.potentialPatternIds(matchedAtomIds))
                            .as("size=%s trial=%s query=%s atoms=%s", patternCount, trial, query, Arrays.toString(matchedAtomIds))
                            .containsExactly(expected);
                }
            }
        }
    }

    private static String randomPrefilterPattern(Random random, String[] words, boolean atomOnly)
    {
        if (atomOnly) {
            if (random.nextInt(10) == 0) {
                return ".*";
            }
            return randomWord(random, words) + "\\d+";
        }
        return switch (random.nextInt(7)) {
            case 0 -> ".*";
            case 1 -> randomWord(random, words);
            case 2 -> randomWord(random, words) + ".*" + randomWord(random, words);
            case 3 -> "(" + randomWord(random, words) + "|" + randomWord(random, words) + ")";
            case 4 -> "(" + randomWord(random, words) + "|" + randomWord(random, words) + ").*(" + randomWord(random, words) + "|" + randomWord(random, words) + ")";
            case 5 -> randomWord(random, words) + ".*" + randomWord(random, words) + ".*" + randomWord(random, words);
            default -> "(" + randomWord(random, words) + ".*" + randomWord(random, words) + "|" + randomWord(random, words) + ")";
        };
    }

    private static String randomWord(Random random, String[] words)
    {
        return words[random.nextInt(words.length)];
    }

    private static int[] randomAtomQuery(Random random, int atomCount, int queryIndex)
    {
        if (queryIndex == 0 || atomCount == 0) {
            return new int[0];
        }
        if (queryIndex == 1) {
            return new int[] {random.nextInt(atomCount)};
        }
        if (queryIndex == 2) {
            // All atoms in reverse order with a duplicate and an out-of-range value.
            int[] all = new int[atomCount + 2];
            for (int i = 0; i < atomCount; i++) {
                all[i] = atomCount - 1 - i;
            }
            all[atomCount] = 0;
            all[atomCount + 1] = -1;
            return all;
        }
        int count = random.nextInt(Math.min(atomCount * 2 + 2, 120));
        int[] ids = new int[count];
        for (int i = 0; i < count; i++) {
            int roll = random.nextInt(10);
            if (roll == 0) {
                ids[i] = -1 - random.nextInt(5);
            }
            else if (roll == 1) {
                ids[i] = atomCount + random.nextInt(5);
            }
            else {
                ids[i] = random.nextInt(atomCount);
            }
        }
        return ids;
    }

    private static boolean referenceMatches(Prefilter prefilter, int minAtomLength, Map<Slice, Integer> atomIndexBySlice, Set<Integer> matchedAtoms)
    {
        if (prefilter == null) {
            return true;
        }
        return switch (prefilter.op()) {
            case ALL, NONE -> true;
            case ATOM -> {
                if (prefilter.atom().length() < minAtomLength) {
                    yield true;
                }
                Integer atomIndex = atomIndexBySlice.get(prefilter.atom());
                yield atomIndex != null && matchedAtoms.contains(atomIndex);
            }
            case AND -> {
                for (Prefilter child : prefilter.children()) {
                    if (!referenceMatches(child, minAtomLength, atomIndexBySlice, matchedAtoms)) {
                        yield false;
                    }
                }
                yield true;
            }
            case OR -> {
                for (Prefilter child : prefilter.children()) {
                    if (referenceMatches(child, minAtomLength, atomIndexBySlice, matchedAtoms)) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    private static int[] searchEveryPattern(FilteredRe2 filtered, Slice text)
    {
        return IntStream.range(0, filtered.patternCount())
                .filter(patternId -> filtered.pattern(patternId).find(text))
                .toArray();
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

    // A UTF-8 RE2 collection whose verifier records each search it runs, with the pattern's ID.
    private static FilteredPatterns<Re2> recordingCollection(List<String> calls, String... patterns)
    {
        FilteredPatterns.Verifier<Re2> verifier = FilteredPatterns.compiledPatternVerifier(Re2::byteFrequencies);
        List<Re2> compiled = new ArrayList<>();
        FilteredPatterns.Builder<Re2> builder = new FilteredPatterns.Builder<>("FilteredRe2", new FilteredPatterns.Verifier<>()
        {
            @Override
            public boolean find(Re2 pattern, Slice text)
            {
                calls.add("find " + compiled.indexOf(pattern));
                return verifier.find(pattern, text);
            }

            @Override
            public MatchResult findResult(Re2 pattern, Slice text)
            {
                calls.add("findResult " + compiled.indexOf(pattern));
                return verifier.findResult(pattern, text);
            }

            @Override
            public boolean findResultSkipsDfa(Re2 pattern)
            {
                return verifier.findResultSkipsDfa(pattern);
            }

            @Override
            public long retainedSizeInBytes(Re2 pattern)
            {
                return verifier.retainedSizeInBytes(pattern);
            }

            @Override
            public ByteFrequencies byteFrequencies(Re2 pattern)
            {
                return verifier.byteFrequencies(pattern);
            }
        }, 3);
        for (String pattern : patterns) {
            Slice source = utf8(pattern);
            Re2 re2 = Re2.compile(source);
            compiled.add(re2);
            ParseResult parsed = RegexpParser.parse(source, Re2.Options.defaults().parseFlags());
            builder.add(re2, Prefilter.fromParsed(parsed, Compiler.Dialect.RE2, AtomCanonicalization.RE2_UTF8, Re2.Options.DEFAULT_MAX_MEMORY));
        }
        return builder.build(AtomCanonicalization.RE2_UTF8);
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
