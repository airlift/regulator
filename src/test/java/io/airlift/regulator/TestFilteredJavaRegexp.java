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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The collection's core is shared with FilteredRe2 and tested there; these tests cover what the
// Java language changes: its parse, its options, and its case folding.
public class TestFilteredJavaRegexp
{
    // Characters whose Java case classes differ from RE2's simple case folding or reach outside
    // ASCII, the line tabulation, which Java's \s matches and RE2's does not, an Arabic-Indic
    // digit, which Java's \d matches only with UNICODE_CHARACTER_CLASS, and ASCII.
    private static final String ADVERSARIAL_ALPHABET = "iI\u0130\u0131kK\u212AsS\u017F\u03C3\u03A3\u03C2\u00B5\u03BC\u000B\u0663ax0 ";
    // Case-insensitive ranges whose closing characters include the Kelvin sign, the long s, or
    // i and I.
    private static final String[] RANGES = {"[h-j]", "[j-l]", "[r-t]", "[\u0130-\u0131]"};

    @Test
    public void testCanonicalizedTextMatchesAtoms()
    {
        // Java's case class of i holds dotted capital I and dotless small i, which RE2's simple
        // folding keeps apart; canonicalized with Java's rule, the class gives one atom.
        FilteredJavaRegexp filtered = buildFiltered(JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true), "fix");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("fix");
        assertThat(filtered.canonicalizeText(utf8("F\u0130X f\u0131x")).toStringUtf8()).isEqualTo("fix fix");
        assertOneCallMatches(filtered, utf8("F\u0130X"), 0);
        assertOneCallMatches(filtered, utf8("f\u0131x"), 0);

        // The Kelvin sign, long s, final sigma, and micro sign fold with their letters, and bytes
        // of invalid UTF-8 are preserved.
        assertThat(filtered.canonicalizeText(utf8("\u212A\u017F\u03C2\u00B5\u03A3")).toStringUtf8()).isEqualTo("ks\u03C3\u03BC\u03C3");
        byte[] invalid = {'A', (byte) 0x80, (byte) 0xC4, (byte) 0xB0, (byte) 0xC3, '(', (byte) 0xFF};
        byte[] canonicalInvalid = {'a', (byte) 0x80, 'i', (byte) 0xC3, '(', (byte) 0xFF};
        assertThat(filtered.canonicalizeText(Slices.wrappedBuffer(invalid))).isEqualTo(Slices.wrappedBuffer(canonicalInvalid));

        // Without UNICODE_CASE, a case-insensitive literal folds ASCII alone, so its atom is still
        // found, and the pattern rejects the text.
        filtered = buildFiltered(JavaRegexp.Options.defaults().setCaseInsensitive(true), "fix");
        assertOneCallMatches(filtered, utf8("F\u0130X"));
        assertOneCallMatches(filtered, utf8("FIX"), 0);
    }

    @Test
    public void testFailedAddLeavesBuilderUnchanged()
    {
        FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
        assertThat(builder.add(utf8("abc"), JavaRegexp.Options.defaults())).isZero();

        assertThatThrownBy(() -> builder.add(utf8("("), JavaRegexp.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        // The parse succeeds and the compile exceeds its budget.
        assertThatThrownBy(() -> builder.add(utf8("(\\w+\\s){50}"), JavaRegexp.Options.defaults().setMaxMemory(1)))
                .isInstanceOf(RegexpCompileMemoryLimitException.class);
        assertThatThrownBy(() -> builder.add(null, JavaRegexp.Options.defaults()))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("pattern is null");
        assertThat(builder.size()).isOne();

        FilteredJavaRegexp filtered = builder.build();
        assertThat(filtered.patternCount()).isOne();
        assertOneCallMatches(filtered, utf8("xabc"), 0);
        assertThatThrownBy(() -> builder.add(utf8("def"), JavaRegexp.Options.defaults()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("FilteredJavaRegexp builder has already built a collection");
    }

    // Every uap-core test user agent gets, from the filtered collection, the patterns and first
    // match that searching every rule finds.
    @ParameterizedTest
    @EnumSource(Section.class)
    public void testUapCoreMatchesSearchingEveryRule(Section section)
    {
        FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
        for (Rule rule : section.rules()) {
            builder.add(utf8(rule.regex()), JavaRegexp.Options.defaults());
        }
        FilteredJavaRegexp filtered = builder.build();
        assertThat(filtered.atoms()).isNotEmpty();
        assertThat(filtered.atomSearchForDiagnostics()).isNotNull();

        for (JsonObject testCase : section.testCases()) {
            Slice userAgent = utf8(testCase.getString("user_agent_string"));
            assertOneCallMatches(filtered, userAgent, searchEveryPattern(filtered, userAgent));
        }
    }

    // Random small collections over characters whose case classes and character classes differ
    // between Java and RE2, with every combination of the options that fold case or widen classes.
    @Test
    public void testOneCallMatchingEqualsSearchingEveryPattern()
    {
        Random random = new Random(20261210);
        for (int collection = 0; collection < 400; collection++) {
            JavaRegexp.Options options = JavaRegexp.Options.defaults()
                    .setCaseInsensitive(random.nextBoolean())
                    .setUnicodeCase(random.nextBoolean())
                    .setUnicodeCharacterClasses(random.nextInt(4) == 0);
            FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder(1 + random.nextInt(3));
            int patternCount = 1 + random.nextInt(6);
            for (int pattern = 0; pattern < patternCount; pattern++) {
                builder.add(utf8(randomPattern(random)), options);
            }
            FilteredJavaRegexp filtered = builder.build();
            for (int textIndex = 0; textIndex < 30; textIndex++) {
                Slice text = utf8(randomLiteral(random, random.nextInt(25)));
                assertOneCallMatches(filtered, text, searchEveryPattern(filtered, text));
            }
        }
    }

    // Each code point with a case partner, as a case-insensitive literal under each option that
    // folds case, is a candidate for every text its pattern matches that differs from it only in
    // case.
    @Test
    public void testCaseClassMembersPreserveMatchingPatterns()
    {
        List<Integer> casedCodePoints = new ArrayList<>();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (CaseFolding.JAVA.cycleFoldRune(codePoint) != codePoint) {
                casedCodePoints.add(codePoint);
            }
        }
        assertThat(casedCodePoints).hasSizeGreaterThan(2_000);

        List<JavaRegexp.Options> foldingOptions = List.of(
                JavaRegexp.Options.defaults().setCaseInsensitive(true),
                JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true),
                JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCharacterClasses(true));
        for (JavaRegexp.Options options : foldingOptions) {
            FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
            for (int codePoint : casedCodePoints) {
                builder.add(utf8("<" + Character.toString(codePoint) + ">"), options);
            }
            FilteredJavaRegexp filtered = builder.build();
            for (int patternId = 0; patternId < casedCodePoints.size(); patternId++) {
                int codePoint = casedCodePoints.get(patternId);
                int member = codePoint;
                do {
                    Slice text = utf8("<" + Character.toString(member) + ">");
                    if (filtered.pattern(patternId).find(text)) {
                        assertThat(filtered.matchingPatternIds(text)).as("U+%04X in a pattern of U+%04X", member, codePoint).contains(patternId);
                    }
                    member = CaseFolding.JAVA.cycleFoldRune(member);
                }
                while (member != codePoint);
            }
        }
    }

    private static int[] searchEveryPattern(FilteredJavaRegexp filtered, Slice text)
    {
        return IntStream.range(0, filtered.patternCount())
                .filter(patternId -> filtered.pattern(patternId).find(text))
                .toArray();
    }

    // One-call results name the expected patterns, and the first carries the match its pattern
    // finds on its own.
    private static void assertOneCallMatches(FilteredJavaRegexp filtered, Slice text, int... expectedPatternIds)
    {
        assertThat(filtered.matchingPatternIds(text))
                .as("matchingPatternIds of %s", text.toStringUtf8())
                .containsExactly(expectedPatternIds);
        FilteredJavaRegexp.PatternMatch first = filtered.firstMatchResult(text);
        if (expectedPatternIds.length == 0) {
            assertThat(first).isNull();
            return;
        }
        assertThat(first.patternId()).isEqualTo(expectedPatternIds[0]);
        assertThat(groupOffsets(first.result())).isEqualTo(groupOffsets(filtered.pattern(expectedPatternIds[0]).findResult(text)));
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

    // A concatenation of literals, small classes and ranges, Java's \s, \w, and \d, repeats,
    // alternations, and groups that turn case folding on or off.
    private static String randomPattern(Random random)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            switch (random.nextInt(9)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append(RANGES[random.nextInt(RANGES.length)]);
                case 2 -> pattern.append(random.nextBoolean() ? "\\s" : "\\w");
                case 3 -> pattern.append("\\d+");
                case 4 -> pattern.append('(').append(randomLiteral(random)).append('|').append(randomLiteral(random)).append(')');
                case 5 -> pattern.append(randomLiteral(random)).append('*');
                case 6 -> pattern.append(random.nextBoolean() ? "(?iu:" : "(?-i:").append(randomLiteral(random)).append(')');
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
            literal.append(ADVERSARIAL_ALPHABET.charAt(random.nextInt(ADVERSARIAL_ALPHABET.length())));
        }
        return literal.toString();
    }

    private static FilteredJavaRegexp buildFiltered(JavaRegexp.Options options, String... patterns)
    {
        FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
        for (String pattern : patterns) {
            builder.add(utf8(pattern), options);
        }
        return builder.build();
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }
}
