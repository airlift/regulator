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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.airlift.slice.Slices.utf8Slice;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

// The collection's core is shared with FilteredRe2 and tested there; these tests cover what the
// Java, Rust, and Trino languages change: their parse, their options and modes, and their case
// folding.
public class TestFilteredLanguages
{
    // Characters whose Java case classes differ from RE2's simple case folding or reach outside
    // ASCII, the line tabulation, which Java's \s matches and RE2's does not, an Arabic-Indic
    // digit, which Java's \d matches only with UNICODE_CHARACTER_CLASS, and ASCII.
    private static final String JAVA_ALPHABET = "iI\u0130\u0131kK\u212AsS\u017F\u03C3\u03A3\u03C2\u00B5\u03BC\u000B\u0663ax0 ";
    // Case-insensitive ranges whose closing characters include the Kelvin sign, the long s, or
    // i and I.
    private static final String[] JAVA_RANGES = {"[h-j]", "[j-l]", "[r-t]", "[\u0130-\u0131]"};

    // The long s and Kelvin sign, which fold with s and k; an Arabic-Indic and an NKo digit, which
    // Unicode \d matches; a no-break space and an em space, which Unicode \s matches; and ASCII.
    private static final String RUST_ALPHABET = "sSkK\u017F\u212A\u0663\u07C0\u00A0\u2003ax0 ";
    // Byte-mode pieces that match raw bytes above 0x7F, alone or inside a literal string, a
    // Unicode-mode character in a byte-mode pattern, and case folding in either mode.
    private static final String[] RUST_BYTE_PIECES = {
            "(?-u:\\xC3\\x89)abc",
            "(?-u:[\\x80-\\x85])xyz",
            "(?-u:\\xFF)",
            "x(?-u:\\x89)y",
            "(?-u:\\xC3)",
            "(?-u:.)",
            "\u00C9",
            "(?i:\u00E9x)",
            "(?i-u:abc)",
            "(?i-u:[a-c\\x80-\\x85])",
    };
    // Text pieces: the alphabet's characters, ASCII words, É and é, and single bytes that are not
    // UTF-8, among them each byte of É alone.
    private static final byte[][] RUST_TEXT_PIECES = textPieces(RUST_ALPHABET, List.of("abc", "ABC", "xyz", "XYZ", "\u00C9", "\u00E9"), 0xC3, 0x89, 0xFF, 0x80, 0x85);

    // Sharp s and capital sharp s, which fold to ss, the fi ligature, dotted capital I, which folds
    // to i and a combining dot above, and that dot alone; dotless small i, which no simple fold
    // joins to i; the long s and the Kelvin sign, in the case classes of s and k; the Angstrom sign
    // with the capital and small A with ring above, its case class; the sigmas; and ASCII.
    private static final String TRINO_ALPHABET = "\u00DF\u1E9E\uFB01\u0130\u0307\u0131\u017F\u212A\u212B\u00C5\u00E5\u03C3\u03C2\u03A3sSfFiIkKx ";
    // Text pieces: the alphabet's characters, the pairs the multi-character folds spell out, and
    // single bytes that are not UTF-8, among them each byte of sharp s alone.
    private static final byte[][] TRINO_TEXT_PIECES = textPieces(TRINO_ALPHABET, List.of("ss", "SS", "fi", "FI", "i\u0307"), 0xC3, 0x9F, 0xFF, 0x80);

    @ParameterizedTest
    @EnumSource(Language.class)
    public void testFailedAddLeavesBuilderUnchanged(Language language)
    {
        Builder builder = language.builder();
        assertThat(builder.add().applyAsInt(utf8Slice("abc"))).isZero();

        for (String invalid : language.invalidPatterns()) {
            assertThatThrownBy(() -> builder.add().applyAsInt(utf8Slice(invalid)))
                    .isInstanceOf(RegexpParseException.class);
        }
        // The parse succeeds and the compile exceeds its budget.
        assertThatThrownBy(() -> builder.addWithOneByteBudget().applyAsInt(utf8Slice("(\\w+\\s){50}")))
                .isInstanceOf(RegexpCompileMemoryLimitException.class);
        assertThatThrownBy(() -> builder.add().applyAsInt(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("pattern is null");
        assertThat(builder.size().getAsInt()).isOne();

        Collection filtered = builder.build().get();
        assertThat(filtered.patternCount()).isOne();
        assertOneCallMatches(filtered, utf8Slice("xabc"), 0);
        assertThatThrownBy(() -> builder.add().applyAsInt(utf8Slice("def")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(language.collectionName + " builder has already built a collection");
    }

    // Every uap-core test user agent gets, from the filtered collection, the patterns and first
    // match that searching every rule finds.
    @ParameterizedTest
    @MethodSource("uapCoreSections")
    public void testUapCoreMatchesSearchingEveryRule(Language language, Section section)
    {
        Builder builder = language.builder();
        List<Rule> rules = section.rules();
        for (int ruleId = 0; ruleId < rules.size(); ruleId++) {
            assertThat(builder.add().applyAsInt(utf8Slice(rules.get(ruleId).regex()))).isEqualTo(ruleId);
        }
        Collection filtered = builder.build().get();
        assertThat(filtered.atoms()).isNotEmpty();
        assertThat(filtered.atomSearch()).isNotNull();

        for (JsonObject testCase : section.testCases()) {
            Slice userAgent = utf8Slice(testCase.getString("user_agent_string"));
            assertOneCallMatches(filtered, userAgent, searchEveryPattern(filtered, userAgent));
        }
    }

    // Random small collections over each language's adversarial characters, searched in random
    // text: see each language's randomCollection and randomText.
    @ParameterizedTest
    @EnumSource(Language.class)
    public void testOneCallMatchingEqualsSearchingEveryPattern(Language language)
    {
        Random random = new Random(20261210);
        for (int collection = 0; collection < 400; collection++) {
            Collection filtered = language.randomCollection(random);
            for (int textIndex = 0; textIndex < 30; textIndex++) {
                Slice text = language.randomText(random);
                assertOneCallMatches(filtered, text, searchEveryPattern(filtered, text));
            }
        }
    }

    // Each code point with a case partner, as a case-insensitive literal under each option that
    // folds case (Java) or in either mode (Rust), is a candidate for every text its pattern
    // matches that differs from it only in case.
    @ParameterizedTest
    @MethodSource("caseFoldingCollections")
    public void testCaseClassMembersPreserveMatchingPatterns(String description, CaseFolding folding, Function<List<Slice>, Collection> build)
    {
        List<Integer> casedCodePoints = new ArrayList<>();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (folding.cycleFoldRune(codePoint) != codePoint) {
                casedCodePoints.add(codePoint);
            }
        }
        assertThat(casedCodePoints).hasSizeGreaterThan(2_000);

        Collection filtered = build.apply(casedCodePoints.stream()
                .map(codePoint -> utf8Slice("<" + Character.toString(codePoint) + ">"))
                .toList());
        for (int patternId = 0; patternId < casedCodePoints.size(); patternId++) {
            int codePoint = casedCodePoints.get(patternId);
            int member = codePoint;
            do {
                Slice text = utf8Slice("<" + Character.toString(member) + ">");
                if (filtered.find().test(patternId, text)) {
                    assertThat(filtered.matchingPatternIds().apply(text)).as("U+%04X in a pattern of U+%04X", member, codePoint).contains(patternId);
                }
                member = folding.cycleFoldRune(member);
            }
            while (member != codePoint);
        }
    }

    @Test
    public void testJavaCanonicalizedTextMatchesAtoms()
    {
        // Java's case class of i holds dotted capital I and dotless small i, which RE2's simple
        // folding keeps apart; canonicalized with Java's rule, the class gives one atom.
        FilteredJavaRegexp filtered = java(JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true), "fix");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("fix");
        assertThat(filtered.canonicalizeText(utf8Slice("F\u0130X f\u0131x")).toStringUtf8()).isEqualTo("fix fix");
        assertOneCallMatches(collection(filtered), utf8Slice("F\u0130X"), 0);
        assertOneCallMatches(collection(filtered), utf8Slice("f\u0131x"), 0);

        // The Kelvin sign, long s, final sigma, and micro sign fold with their letters, and bytes
        // of invalid UTF-8 are preserved.
        assertThat(filtered.canonicalizeText(utf8Slice("\u212A\u017F\u03C2\u00B5\u03A3")).toStringUtf8()).isEqualTo("ks\u03C3\u03BC\u03C3");
        assertThat(filtered.canonicalizeText(bytes('A', 0x80, 0xC4, 0xB0, 0xC3, '(', 0xFF))).isEqualTo(bytes('a', 0x80, 'i', 0xC3, '(', 0xFF));

        // Without UNICODE_CASE, a case-insensitive literal folds ASCII alone, so its atom is still
        // found, and the pattern rejects the text.
        filtered = java(JavaRegexp.Options.defaults().setCaseInsensitive(true), "fix");
        assertOneCallMatches(collection(filtered), utf8Slice("F\u0130X"));
        assertOneCallMatches(collection(filtered), utf8Slice("FIX"), 0);
    }

    @Test
    public void testRustByteModeRawBytesGiveNoAtoms()
    {
        // A byte above 0x7F is no character, so it gives no atom, and the string's ASCII runs
        // are its atoms. The bytes C3 89 are É in UTF-8 text, which canonicalizes to é, so an atom
        // of the raw bytes would not be found in text the pattern matches.
        FilteredRustRegexp filtered = rust(RustRegexp.Options.bytes(), "(?-u:\\xC3\\x89)xyz(?-u:\\xFF)abc", "(?-u:[\\x80-\\x85])xyz");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("xyz", "abc");
        assertOneCallMatches(collection(filtered), bytes(0xC3, 0x89, 'x', 'y', 'z', 0xFF, 'a', 'b', 'c'), 0);
        assertOneCallMatches(collection(filtered), bytes('a', 0x85, 'x', 'y', 'z'), 1);

        // A Unicode-mode character in a byte-mode pattern matches its UTF-8 bytes, so it gives
        // its canonical atom, as in string mode, and both modes share one collection.
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        builder.add(utf8Slice("\u00C9xyz"), RustRegexp.Options.bytes());
        builder.add(utf8Slice("(?i)\u00E9xyz"), RustRegexp.Options.defaults());
        filtered = builder.build();
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("\u00E9xyz");
        assertOneCallMatches(collection(filtered), utf8Slice("\u00C9xyz"), 0, 1);
        assertOneCallMatches(collection(filtered), utf8Slice("\u00E9XYZ"), 1);
    }

    // Rust counts have no 1,000 cap, and the compiler holds a huge count of a class compactly, but
    // its expansion would not fit the compile budget, so the pattern stays unfiltered: it gives no
    // atom and is a candidate for every text.
    @Test
    public void testRustHugeCountedRepetitionStaysUnfiltered()
    {
        for (RustRegexp.Options options : List.of(RustRegexp.Options.defaults(), RustRegexp.Options.bytes())) {
            FilteredRustRegexp filtered = rust(options, "\\w{2147483647}");
            assertThat(filtered.atoms()).isEmpty();
            assertThat(filtered.potentialPatternIds(new int[0])).containsExactly(0);
            assertOneCallMatches(collection(filtered), utf8Slice("abc"));
        }
    }

    @Test
    public void testTrinoFullCaseFoldAtoms()
    {
        // A case-insensitive literal matches text whose full fold equals its own, and a
        // case-sensitive literal gives its full fold as its atom too, as the text folds.
        FilteredTrinoRegexp filtered = trino(FilteredTrinoRegexp.builder(1), "(?i)strasse", "(?i)\u00DF", "(?i)\uFB01", "stra\u00DFe");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("strasse", "ss", "fi");
        assertOneCallMatches(collection(filtered), utf8Slice("STRA\u1E9EE"), 0, 1);
        assertOneCallMatches(collection(filtered), utf8Slice("stra\u00DFe"), 0, 1, 3);
        assertOneCallMatches(collection(filtered), utf8Slice("STRASSE"), 0, 1);
        assertOneCallMatches(collection(filtered), utf8Slice("SS"), 1);
        assertOneCallMatches(collection(filtered), utf8Slice("FI"), 2);

        // Folding can lengthen the text, and bytes of invalid UTF-8 are preserved.
        assertThat(filtered.canonicalizeText(utf8Slice("STRA\u1E9EE \u0130 \uFB01")).toStringUtf8()).isEqualTo("strasse i\u0307 fi");
        assertThat(filtered.canonicalizeText(bytes('S', 0xC3, 0x9F, 0xC3, 'x', 0x9F, 0xFF))).isEqualTo(bytes('s', 's', 's', 0xC3, 'x', 0x9F, 0xFF));
    }

    // The first match names its groups, with offsets within a view of a larger slice.
    @Test
    public void testTrinoFirstMatchResultNamesGroups()
    {
        FilteredTrinoRegexp filtered = trino(FilteredTrinoRegexp.builder(), "xyz(?<word>b+)");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("xyz");

        FilteredTrinoRegexp.PatternMatch first = filtered.firstMatchResult(utf8Slice("--xyzbbbbb").slice(2, 6));
        assertThat(first.patternId()).isZero();
        assertThat(first.result().groupUtf8("word")).isEqualTo("bbb");
    }

    // The full fold is the same for every member of a simple case class and maps its own result
    // to itself. With the fold mapping each code point on its own, these make every text a
    // case-insensitive literal matches fold to the literal's atom.
    @Test
    public void testTrinoCanonicalizationFoldsCaseClassesAlike()
    {
        FilteredTrinoRegexp filtered = FilteredTrinoRegexp.builder().build();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                continue;
            }
            Slice canonical = filtered.canonicalizeText(utf8Slice(Character.toString(codePoint)));
            assertThat(filtered.canonicalizeText(canonical)).as("U+%04X", codePoint).isEqualTo(canonical);
            for (int member = CaseFolding.TRINO.cycleFoldRune(codePoint); member != codePoint; member = CaseFolding.TRINO.cycleFoldRune(member)) {
                assertThat(filtered.canonicalizeText(utf8Slice(Character.toString(member)))).as("U+%04X in the case class of U+%04X", member, codePoint).isEqualTo(canonical);
            }
        }
    }

    // Each code point with a case partner or a multi-character fold, as a case-insensitive
    // literal, is a candidate for every text its pattern matches among the members of its case
    // class, its full fold, and its full upper case; and each multi-character fold, as a
    // case-insensitive literal, is a candidate for the characters that fold to it. The pattern
    // must match each of these texts whose full fold equals the literal's.
    @Test
    public void testTrinoCaseInsensitiveLiteralsPreserveMatchingPatterns()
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

        FilteredTrinoRegexp filtered = trino(FilteredTrinoRegexp.builder(), literals.stream().map(literal -> "(?i)<" + literal + ">").toArray(String[]::new));
        for (int patternId = 0; patternId < literals.size(); patternId++) {
            String literal = literals.get(patternId);
            int[] literalFold = CaseFolding.TRINO.fold(literal.codePoints().toArray());
            for (String matched : texts.get(patternId)) {
                Slice text = utf8Slice("<" + matched + ">");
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

    private static Stream<Arguments> uapCoreSections()
    {
        return Arrays.stream(Language.values())
                .flatMap(language -> Arrays.stream(Section.values()).map(section -> arguments(language, section)));
    }

    private static Stream<Arguments> caseFoldingCollections()
    {
        return Stream.of(
                caseFolding("Java (?i)", CaseFolding.JAVA, patterns -> collection(java(JavaRegexp.Options.defaults().setCaseInsensitive(true), patterns))),
                caseFolding("Java (?iu)", CaseFolding.JAVA, patterns -> collection(java(JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true), patterns))),
                caseFolding("Java (?iU)", CaseFolding.JAVA, patterns -> collection(java(JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCharacterClasses(true), patterns))),
                caseFolding("Rust (?i)", CaseFolding.RE2, patterns -> collection(rust(RustRegexp.Options.defaults().setCaseInsensitive(true), patterns))),
                caseFolding("Rust bytes (?i)", CaseFolding.RE2, patterns -> collection(rust(RustRegexp.Options.bytes().setCaseInsensitive(true), patterns))));
    }

    private static Arguments caseFolding(String description, CaseFolding folding, Function<List<Slice>, Collection> build)
    {
        return arguments(description, folding, build);
    }

    private static String codePoints(String value)
    {
        return value.codePoints()
                .mapToObj(codePoint -> String.format(Locale.ROOT, "U+%04X", codePoint))
                .collect(joining(" "));
    }

    private static int[] searchEveryPattern(Collection filtered, Slice text)
    {
        return IntStream.range(0, filtered.patternCount())
                .filter(patternId -> filtered.find().test(patternId, text))
                .toArray();
    }

    // One-call results name the expected patterns, and the first carries the first match its
    // pattern finds on its own.
    private static void assertOneCallMatches(Collection filtered, Slice text, int... expectedPatternIds)
    {
        assertThat(filtered.matchingPatternIds().apply(text))
                .as("matchingPatternIds of %s", text.toStringUtf8())
                .containsExactly(expectedPatternIds);
        List<Integer> first = filtered.firstMatch().apply(text);
        if (expectedPatternIds.length == 0) {
            assertThat(first).isNull();
            return;
        }
        List<Integer> expected = new ArrayList<>();
        expected.add(expectedPatternIds[0]);
        expected.addAll(filtered.findOffsets().apply(expectedPatternIds[0], text));
        assertThat(first).isEqualTo(expected);
    }

    // The pattern id followed by every group's start and end, or null without a match.
    private static List<Integer> firstMatch(int patternId, MatchResult result)
    {
        List<Integer> offsets = new ArrayList<>();
        offsets.add(patternId);
        offsets.addAll(groupOffsets(result));
        return offsets;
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
    private static String javaRandomPattern(Random random)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            switch (random.nextInt(9)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, JAVA_ALPHABET, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append(JAVA_RANGES[random.nextInt(JAVA_RANGES.length)]);
                case 2 -> pattern.append(random.nextBoolean() ? "\\s" : "\\w");
                case 3 -> pattern.append("\\d+");
                case 4 -> pattern.append('(').append(randomLiteral(random, JAVA_ALPHABET)).append('|').append(randomLiteral(random, JAVA_ALPHABET)).append(')');
                case 5 -> pattern.append(randomLiteral(random, JAVA_ALPHABET)).append('*');
                case 6 -> pattern.append(random.nextBoolean() ? "(?iu:" : "(?-i:").append(randomLiteral(random, JAVA_ALPHABET)).append(')');
                default -> pattern.append(randomLiteral(random, JAVA_ALPHABET));
            }
        }
        return pattern.toString();
    }

    // A concatenation of literals, small classes, Unicode \d, \s, and \w, word boundaries,
    // repeats, alternations, groups that turn case folding on or off, and in byte mode, pieces
    // that match raw bytes.
    private static String rustRandomPattern(Random random, boolean byteMode)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            if (byteMode && random.nextInt(3) == 0) {
                pattern.append(RUST_BYTE_PIECES[random.nextInt(RUST_BYTE_PIECES.length)]);
                continue;
            }
            switch (random.nextInt(9)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, RUST_ALPHABET, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append(switch (random.nextInt(3)) {
                    case 0 -> "\\s";
                    case 1 -> "\\w";
                    default -> "\\d+";
                });
                case 2 -> pattern.append("\\b");
                case 3 -> pattern.append("(?-u:\\w)");
                case 4 -> pattern.append('(').append(randomLiteral(random, RUST_ALPHABET)).append('|').append(randomLiteral(random, RUST_ALPHABET)).append(')');
                case 5 -> pattern.append(randomLiteral(random, RUST_ALPHABET)).append('*');
                case 6 -> pattern.append(random.nextBoolean() ? "(?i:" : "(?-i:").append(randomLiteral(random, RUST_ALPHABET)).append(')');
                default -> pattern.append(randomLiteral(random, RUST_ALPHABET));
            }
        }
        return pattern.toString();
    }

    // A concatenation of literals, small classes, repeats, alternations, and groups that turn
    // case folding on or off.
    private static String trinoRandomPattern(Random random)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            switch (random.nextInt(7)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, TRINO_ALPHABET, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append('(').append(randomLiteral(random, TRINO_ALPHABET)).append('|').append(randomLiteral(random, TRINO_ALPHABET)).append(')');
                case 2 -> pattern.append(randomLiteral(random, TRINO_ALPHABET)).append('*');
                case 3 -> pattern.append(random.nextBoolean() ? "(?i:" : "(?-i:").append(randomLiteral(random, TRINO_ALPHABET)).append(')');
                default -> pattern.append(randomLiteral(random, TRINO_ALPHABET));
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

    private static Slice randomText(Random random, byte[][] textPieces, int pieceCount)
    {
        DynamicSliceOutput text = new DynamicSliceOutput(pieceCount * 4);
        for (int piece = 0; piece < pieceCount; piece++) {
            text.writeBytes(textPieces[random.nextInt(textPieces.length)]);
        }
        return text.slice();
    }

    private static byte[][] textPieces(String alphabet, List<String> words, int... invalidBytes)
    {
        List<byte[]> pieces = new ArrayList<>();
        alphabet.codePoints().forEach(codePoint -> pieces.add(utf8Slice(Character.toString(codePoint)).getBytes()));
        for (String word : words) {
            pieces.add(utf8Slice(word).getBytes());
        }
        for (int value : invalidBytes) {
            pieces.add(new byte[] {(byte) value});
        }
        return pieces.toArray(byte[][]::new);
    }

    private static FilteredJavaRegexp java(JavaRegexp.Options options, String... patterns)
    {
        return java(options, Arrays.stream(patterns).map(Slices::utf8Slice).toList());
    }

    private static FilteredJavaRegexp java(JavaRegexp.Options options, List<Slice> patterns)
    {
        FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
        patterns.forEach(pattern -> builder.add(pattern, options));
        return builder.build();
    }

    private static FilteredRustRegexp rust(RustRegexp.Options options, String... patterns)
    {
        return rust(options, Arrays.stream(patterns).map(Slices::utf8Slice).toList());
    }

    private static FilteredRustRegexp rust(RustRegexp.Options options, List<Slice> patterns)
    {
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        patterns.forEach(pattern -> builder.add(pattern, options));
        return builder.build();
    }

    private static FilteredTrinoRegexp trino(FilteredTrinoRegexp.Builder builder, String... patterns)
    {
        for (String pattern : patterns) {
            builder.add(utf8Slice(pattern), TrinoRegexp.Options.defaults());
        }
        return builder.build();
    }

    private static Collection collection(FilteredJavaRegexp filtered)
    {
        return new Collection(
                filtered.patternCount(),
                filtered.atoms(),
                filtered.atomSearchForDiagnostics(),
                filtered::matchingPatternIds,
                text -> {
                    FilteredJavaRegexp.PatternMatch first = filtered.firstMatchResult(text);
                    return first == null ? null : firstMatch(first.patternId(), first.result());
                },
                (patternId, text) -> filtered.pattern(patternId).find(text),
                (patternId, text) -> groupOffsets(filtered.pattern(patternId).findResult(text)));
    }

    private static Collection collection(FilteredRustRegexp filtered)
    {
        return new Collection(
                filtered.patternCount(),
                filtered.atoms(),
                filtered.atomSearchForDiagnostics(),
                filtered::matchingPatternIds,
                text -> {
                    FilteredRustRegexp.PatternMatch first = filtered.firstMatchResult(text);
                    return first == null ? null : firstMatch(first.patternId(), first.result());
                },
                (patternId, text) -> filtered.pattern(patternId).find(text),
                (patternId, text) -> groupOffsets(filtered.pattern(patternId).findResult(text)));
    }

    // Trino verifies candidates with contains and a matcher.
    private static Collection collection(FilteredTrinoRegexp filtered)
    {
        return new Collection(
                filtered.patternCount(),
                filtered.atoms(),
                filtered.atomSearchForDiagnostics(),
                filtered::matchingPatternIds,
                text -> {
                    FilteredTrinoRegexp.PatternMatch first = filtered.firstMatchResult(text);
                    return first == null ? null : firstMatch(first.patternId(), first.result());
                },
                (patternId, text) -> filtered.pattern(patternId).contains(text),
                (patternId, text) -> {
                    TrinoRegexpMatcher matcher = filtered.pattern(patternId).matcher(text);
                    assertThat(matcher.find()).isTrue();
                    List<Integer> offsets = new ArrayList<>();
                    for (int group = 0; group <= matcher.groupCount(); group++) {
                        offsets.add(matcher.start(group));
                        offsets.add(matcher.end(group));
                    }
                    return offsets;
                });
    }

    private static Slice bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return Slices.wrappedBuffer(bytes);
    }

    // The three collections share no type, so each is wrapped in the calls these tests make.
    private record Collection(
            int patternCount,
            List<Slice> atoms,
            Object atomSearch,
            Function<Slice, int[]> matchingPatternIds,
            Function<Slice, List<Integer>> firstMatch,
            BiPredicate<Integer, Slice> find,
            BiFunction<Integer, Slice, List<Integer>> findOffsets) {}

    // A builder adding with the language's default options, or with a one-byte compile budget.
    private record Builder(ToIntFunction<Slice> add, ToIntFunction<Slice> addWithOneByteBudget, IntSupplier size, Supplier<Collection> build) {}

    enum Language
    {
        JAVA("FilteredJavaRegexp") {
            @Override
            Builder builder()
            {
                FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
                return new Builder(
                        pattern -> builder.add(pattern, JavaRegexp.Options.defaults()),
                        pattern -> builder.add(pattern, JavaRegexp.Options.defaults().setMaxMemory(1)),
                        builder::size,
                        () -> collection(builder.build()));
            }

            // Every combination of the options that fold case or widen classes.
            @Override
            Collection randomCollection(Random random)
            {
                JavaRegexp.Options options = JavaRegexp.Options.defaults()
                        .setCaseInsensitive(random.nextBoolean())
                        .setUnicodeCase(random.nextBoolean())
                        .setUnicodeCharacterClasses(random.nextInt(4) == 0);
                FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder(1 + random.nextInt(3));
                int patternCount = 1 + random.nextInt(6);
                for (int pattern = 0; pattern < patternCount; pattern++) {
                    builder.add(utf8Slice(javaRandomPattern(random)), options);
                }
                return collection(builder.build());
            }

            @Override
            Slice randomText(Random random)
            {
                return utf8Slice(randomLiteral(random, JAVA_ALPHABET, random.nextInt(25)));
            }
        },
        RUST("FilteredRustRegexp") {
            @Override
            Builder builder()
            {
                FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
                return new Builder(
                        pattern -> builder.add(pattern, RustRegexp.Options.defaults()),
                        pattern -> builder.add(pattern, RustRegexp.Options.defaults().setMaxMemory(1)),
                        builder::size,
                        () -> collection(builder.build()));
            }

            // String-mode and byte-mode patterns mixed in one collection, searched in text that
            // mixes characters with raw bytes that are not UTF-8.
            @Override
            Collection randomCollection(Random random)
            {
                FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder(1 + random.nextInt(3));
                int patternCount = 1 + random.nextInt(6);
                for (int pattern = 0; pattern < patternCount; pattern++) {
                    boolean byteMode = random.nextBoolean();
                    RustRegexp.Options options = (byteMode ? RustRegexp.Options.bytes() : RustRegexp.Options.defaults())
                            .setCaseInsensitive(random.nextBoolean());
                    builder.add(utf8Slice(rustRandomPattern(random, byteMode)), options);
                }
                return collection(builder.build());
            }

            @Override
            Slice randomText(Random random)
            {
                return TestFilteredLanguages.randomText(random, RUST_TEXT_PIECES, random.nextInt(12));
            }
        },
        TRINO("FilteredTrinoRegexp") {
            @Override
            Builder builder()
            {
                FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
                return new Builder(
                        pattern -> builder.add(pattern, TrinoRegexp.Options.defaults()),
                        pattern -> builder.add(pattern, TrinoRegexp.Options.defaults().setMaxMemory(1)),
                        builder::size,
                        () -> collection(builder.build()));
            }

            // Case-sensitive and case-insensitive patterns over characters whose full folds span
            // several characters, searched in text that mixes them with the pairs they fold to
            // and with bytes that are not UTF-8.
            @Override
            Collection randomCollection(Random random)
            {
                FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder(1 + random.nextInt(3));
                int patternCount = 1 + random.nextInt(6);
                for (int pattern = 0; pattern < patternCount; pattern++) {
                    String prefix = random.nextBoolean() ? "(?i)" : "";
                    builder.add(utf8Slice(prefix + trinoRandomPattern(random)), TrinoRegexp.Options.defaults());
                }
                return collection(builder.build());
            }

            @Override
            Slice randomText(Random random)
            {
                return TestFilteredLanguages.randomText(random, TRINO_TEXT_PIECES, random.nextInt(12));
            }
        };

        private final String collectionName;

        Language(String collectionName)
        {
            this.collectionName = collectionName;
        }

        List<String> invalidPatterns()
        {
            // A raw byte above 0x7F parses only in byte mode.
            return this == RUST ? List.of("(", "(?-u:\\xFF)") : List.of("(");
        }

        abstract Builder builder();

        abstract Collection randomCollection(Random random);

        abstract Slice randomText(Random random);
    }
}
