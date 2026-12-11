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
import io.airlift.slice.DynamicSliceOutput;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.IntStream;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The collection's core is shared with FilteredRe2 and tested there; these tests cover what the
// Trino language changes: its parse and its full case folding. Candidate verification uses
// contains and a matcher.
public class TestFilteredTrinoRegexp
{
    // Sharp s and capital sharp s, which fold to ss, the fi ligature, dotted capital I, which folds
    // to i and a combining dot above, and that dot alone; dotless small i, which no simple fold
    // joins to i; the long s and the Kelvin sign, in the case classes of s and k; the Angstrom sign
    // with the capital and small A with ring above, its case class; the sigmas; and ASCII.
    private static final String ALPHABET = "\u00DF\u1E9E\uFB01\u0130\u0307\u0131\u017F\u212A\u212B\u00C5\u00E5\u03C3\u03C2\u03A3sSfFiIkKx ";
    // Text pieces: the alphabet's characters, the pairs the multi-character folds spell out, and
    // single bytes that are not UTF-8, among them each byte of sharp s alone.
    private static final byte[][] TEXT_PIECES = textPieces();

    @Test
    public void testFullCaseFoldAtoms()
    {
        // A case-insensitive literal matches text whose full fold equals its own, and a
        // case-sensitive literal gives its full fold as its atom too, as the text folds.
        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder(1);
        builder.add(utf8("(?i)strasse"), TrinoRegexp.Options.defaults());
        builder.add(utf8("(?i)\u00DF"), TrinoRegexp.Options.defaults());
        builder.add(utf8("(?i)\uFB01"), TrinoRegexp.Options.defaults());
        builder.add(utf8("stra\u00DFe"), TrinoRegexp.Options.defaults());
        FilteredTrinoRegexp filtered = builder.build();
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("strasse", "ss", "fi");
        assertOneCallMatches(filtered, utf8("STRA\u1E9EE"), 0, 1);
        assertOneCallMatches(filtered, utf8("stra\u00DFe"), 0, 1, 3);
        assertOneCallMatches(filtered, utf8("STRASSE"), 0, 1);
        assertOneCallMatches(filtered, utf8("SS"), 1);
        assertOneCallMatches(filtered, utf8("FI"), 2);

        // Folding can lengthen the text, and bytes of invalid UTF-8 are preserved.
        assertThat(filtered.canonicalizeText(utf8("STRA\u1E9EE \u0130 \uFB01")).toStringUtf8()).isEqualTo("strasse i\u0307 fi");
        byte[] invalid = {'S', (byte) 0xC3, (byte) 0x9F, (byte) 0xC3, 'x', (byte) 0x9F, (byte) 0xFF};
        byte[] canonicalInvalid = {'s', 's', 's', (byte) 0xC3, 'x', (byte) 0x9F, (byte) 0xFF};
        assertThat(filtered.canonicalizeText(Slices.wrappedBuffer(invalid))).isEqualTo(Slices.wrappedBuffer(canonicalInvalid));
    }

    @Test
    public void testFailedAddLeavesBuilderUnchanged()
    {
        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
        assertThat(builder.add(utf8("abc"), TrinoRegexp.Options.defaults())).isZero();

        assertThatThrownBy(() -> builder.add(utf8("("), TrinoRegexp.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        // The parse succeeds and the compile exceeds its budget.
        assertThatThrownBy(() -> builder.add(utf8("(\\w+\\s){50}"), TrinoRegexp.Options.defaults().setMaxMemory(1)))
                .isInstanceOf(RegexpCompileMemoryLimitException.class);
        assertThatThrownBy(() -> builder.add(null, TrinoRegexp.Options.defaults()))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("pattern is null");
        assertThat(builder.size()).isOne();

        FilteredTrinoRegexp filtered = builder.build();
        assertThat(filtered.patternCount()).isOne();
        assertOneCallMatches(filtered, utf8("xabc"), 0);
        assertThatThrownBy(() -> builder.add(utf8("def"), TrinoRegexp.Options.defaults()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("FilteredTrinoRegexp builder has already built a collection");
    }

    // The first match names its groups, with offsets within a view of a larger slice.
    @Test
    public void testFirstMatchResultNamesGroups()
    {
        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
        builder.add(utf8("xyz(?<word>b+)"), TrinoRegexp.Options.defaults());
        FilteredTrinoRegexp filtered = builder.build();
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("xyz");

        FilteredTrinoRegexp.PatternMatch first = filtered.firstMatchResult(utf8("--xyzbbbbb").slice(2, 6));
        assertThat(first.patternId()).isZero();
        assertThat(first.result().groupUtf8("word")).isEqualTo("bbb");
    }

    // Every uap-core test user agent gets, from the filtered collection, the patterns and first
    // match that searching every rule finds.
    @ParameterizedTest
    @EnumSource(Section.class)
    public void testUapCoreMatchesSearchingEveryRule(Section section)
    {
        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
        for (Rule rule : section.rules()) {
            builder.add(utf8(rule.regex()), TrinoRegexp.Options.defaults());
        }
        FilteredTrinoRegexp filtered = builder.build();
        assertThat(filtered.atoms()).isNotEmpty();
        assertThat(filtered.atomSearchForDiagnostics()).isNotNull();

        for (JsonObject testCase : section.testCases()) {
            Slice userAgent = utf8(testCase.getString("user_agent_string"));
            assertOneCallMatches(filtered, userAgent, searchEveryPattern(filtered, userAgent));
        }
    }

    // Random small collections of case-sensitive and case-insensitive patterns over characters
    // whose full folds span several characters, searched in text that mixes them with the pairs
    // they fold to and with bytes that are not UTF-8.
    @Test
    public void testOneCallMatchingEqualsSearchingEveryPattern()
    {
        Random random = new Random(20261210);
        for (int collection = 0; collection < 400; collection++) {
            FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder(1 + random.nextInt(3));
            int patternCount = 1 + random.nextInt(6);
            for (int pattern = 0; pattern < patternCount; pattern++) {
                String prefix = random.nextBoolean() ? "(?i)" : "";
                builder.add(utf8(prefix + randomPattern(random)), TrinoRegexp.Options.defaults());
            }
            FilteredTrinoRegexp filtered = builder.build();
            for (int textIndex = 0; textIndex < 30; textIndex++) {
                Slice text = randomText(random, random.nextInt(12));
                assertOneCallMatches(filtered, text, searchEveryPattern(filtered, text));
            }
        }
    }

    // The full fold is the same for every member of a simple case class and maps its own result
    // to itself. With the fold mapping each code point on its own, these make every text a
    // case-insensitive literal matches fold to the literal's atom.
    @Test
    public void testCanonicalizationFoldsCaseClassesAlike()
    {
        FilteredTrinoRegexp filtered = FilteredTrinoRegexp.builder().build();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                continue;
            }
            Slice canonical = filtered.canonicalizeText(utf8(Character.toString(codePoint)));
            assertThat(filtered.canonicalizeText(canonical)).as("U+%04X", codePoint).isEqualTo(canonical);
            for (int member = CaseFolding.TRINO.cycleFoldRune(codePoint); member != codePoint; member = CaseFolding.TRINO.cycleFoldRune(member)) {
                assertThat(filtered.canonicalizeText(utf8(Character.toString(member)))).as("U+%04X in the case class of U+%04X", member, codePoint).isEqualTo(canonical);
            }
        }
    }

    // Each code point with a case partner or a multi-character fold, as a case-insensitive
    // literal, is a candidate for every text its pattern matches among the members of its case
    // class, its full fold, and its full upper case; and each multi-character fold, as a
    // case-insensitive literal, is a candidate for the characters that fold to it. The pattern
    // must match each of these texts whose full fold equals the literal's.
    @Test
    public void testCaseInsensitiveLiteralsPreserveMatchingPatterns()
    {
        List<String> literals = new ArrayList<>();
        List<List<String>> texts = new ArrayList<>();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                continue;
            }
            int[] fold = CaseFolding.TRINO.fold(new int[] {codePoint});
            if (CaseFolding.TRINO.cycleFoldRune(codePoint) == codePoint && fold.length == 1) {
                continue;
            }
            String literal = Character.toString(codePoint);
            List<String> literalTexts = new ArrayList<>();
            int member = codePoint;
            do {
                literalTexts.add(Character.toString(member));
                member = CaseFolding.TRINO.cycleFoldRune(member);
            }
            while (member != codePoint);
            literalTexts.add(new String(fold, 0, fold.length));
            literalTexts.add(literal.toUpperCase(Locale.ROOT));
            literals.add(literal);
            texts.add(literalTexts);
        }
        assertThat(literals).hasSizeGreaterThan(2_000);
        for (UnicodeFullCaseFold.FoldToken token : CaseFolding.TRINO.multiCharacterTokens()) {
            List<String> sources = new ArrayList<>();
            for (RuneRange range : token.sourceRunes().ranges()) {
                for (int source = range.low(); source <= range.high(); source++) {
                    sources.add(Character.toString(source));
                }
            }
            literals.add(new String(token.foldedRunes(), 0, token.foldedRunes().length));
            texts.add(sources);
        }

        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
        for (String literal : literals) {
            builder.add(utf8("(?i)<" + literal + ">"), TrinoRegexp.Options.defaults());
        }
        FilteredTrinoRegexp filtered = builder.build();
        for (int patternId = 0; patternId < literals.size(); patternId++) {
            String literal = literals.get(patternId);
            int[] literalFold = CaseFolding.TRINO.fold(literal.codePoints().toArray());
            for (String matched : texts.get(patternId)) {
                Slice text = utf8("<" + matched + ">");
                String description = codePoints(matched) + " in a pattern of " + codePoints(literal);
                boolean patternMatches = filtered.pattern(patternId).contains(text);
                if (Arrays.equals(CaseFolding.TRINO.fold(matched.codePoints().toArray()), literalFold)) {
                    assertThat(patternMatches).as(description).isTrue();
                }
                if (patternMatches) {
                    assertThat(filtered.matchingPatternIds(text)).as(description).contains(patternId);
                }
            }
        }
    }

    private static String codePoints(String value)
    {
        return value.codePoints()
                .mapToObj(codePoint -> String.format(Locale.ROOT, "U+%04X", codePoint))
                .collect(joining(" "));
    }

    private static int[] searchEveryPattern(FilteredTrinoRegexp filtered, Slice text)
    {
        return IntStream.range(0, filtered.patternCount())
                .filter(patternId -> filtered.pattern(patternId).contains(text))
                .toArray();
    }

    // One-call results name the expected patterns, and the first carries the first match its
    // pattern's own matcher finds.
    private static void assertOneCallMatches(FilteredTrinoRegexp filtered, Slice text, int... expectedPatternIds)
    {
        assertThat(filtered.matchingPatternIds(text))
                .as("matchingPatternIds of %s", text.toStringUtf8())
                .containsExactly(expectedPatternIds);
        FilteredTrinoRegexp.PatternMatch first = filtered.firstMatchResult(text);
        if (expectedPatternIds.length == 0) {
            assertThat(first).isNull();
            return;
        }
        assertThat(first.patternId()).isEqualTo(expectedPatternIds[0]);
        List<Integer> expectedOffsets = new ArrayList<>();
        TrinoRegexpMatcher matcher = filtered.pattern(expectedPatternIds[0]).matcher(text);
        assertThat(matcher.find()).isTrue();
        for (int group = 0; group <= matcher.groupCount(); group++) {
            expectedOffsets.add(matcher.start(group));
            expectedOffsets.add(matcher.end(group));
        }
        assertThat(groupOffsets(first.result())).isEqualTo(expectedOffsets);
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

    // A concatenation of literals, small classes, repeats, alternations, and groups that turn
    // case folding on or off.
    private static String randomPattern(Random random)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            switch (random.nextInt(7)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append('(').append(randomLiteral(random)).append('|').append(randomLiteral(random)).append(')');
                case 2 -> pattern.append(randomLiteral(random)).append('*');
                case 3 -> pattern.append(random.nextBoolean() ? "(?i:" : "(?-i:").append(randomLiteral(random)).append(')');
                default -> pattern.append(randomLiteral(random));
            }
        }
        return pattern.toString();
    }

    private static String randomLiteral(Random random)
    {
        return randomLiteral(random, 1 + random.nextInt(4));
    }

    private static String randomLiteral(Random random, int length)
    {
        StringBuilder literal = new StringBuilder();
        for (int character = 0; character < length; character++) {
            literal.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return literal.toString();
    }

    private static Slice randomText(Random random, int pieceCount)
    {
        DynamicSliceOutput text = new DynamicSliceOutput(pieceCount * 4);
        for (int piece = 0; piece < pieceCount; piece++) {
            text.writeBytes(TEXT_PIECES[random.nextInt(TEXT_PIECES.length)]);
        }
        return text.slice();
    }

    private static byte[][] textPieces()
    {
        List<byte[]> pieces = new ArrayList<>();
        ALPHABET.codePoints().forEach(codePoint -> pieces.add(utf8(Character.toString(codePoint)).getBytes()));
        for (String piece : List.of("ss", "SS", "fi", "FI", "i\u0307")) {
            pieces.add(utf8(piece).getBytes());
        }
        for (int value : new int[] {0xC3, 0x9F, 0xFF, 0x80}) {
            pieces.add(new byte[] {(byte) value});
        }
        return pieces.toArray(byte[][]::new);
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }
}
