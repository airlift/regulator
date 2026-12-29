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

import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.airlift.regulator.TestTrinoLikeCorpus.Outcome.ERROR;
import static io.airlift.regulator.TestTrinoLikeCorpus.Outcome.MATCH;
import static io.airlift.regulator.TrinoLikePattern.Plan.CONTAINS;
import static io.airlift.regulator.TrinoLikePattern.Plan.EMPTY;
import static io.airlift.regulator.TrinoLikePattern.Plan.ENDS_WITH;
import static io.airlift.regulator.TrinoLikePattern.Plan.EQUALS;
import static io.airlift.regulator.TrinoLikePattern.Plan.LITERAL_GAPS;
import static io.airlift.regulator.TrinoLikePattern.Plan.ORDERED_LITERALS;
import static io.airlift.regulator.TrinoLikePattern.Plan.STARTS_WITH;
import static io.airlift.regulator.TrinoLikePattern.Plan.TRINO_WILDCARD;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestTrinoLikeCorpus
{
    private static final String CORPUS = "/io/airlift/regulator/trino-like-corpus.tsv";

    // Rows where Regulator deliberately differs from the corpus's Trino SQL result, mapped to
    // Regulator's result. See "Trino LIKE Frontend" in REGULATOR_DECISIONS.md. Regulator reads each
    // maximal invalid subpart of malformed input as one character that only _ or % consumes. Trino
    // takes a character's width from its lead byte without checking continuation bytes, and fails
    // the whole match on a byte it cannot decode.
    private static final Map<String, Boolean> SQL_DEVIATIONS = Map.ofEntries(
            // Trino's NFA compares a supplementary literal as two UTF-16 surrogates, so it never matches.
            entry("supplementary-nfa-quirk", true),
            // A lone invalid byte or a truncated sequence is one character; Trino fails the match.
            entry("underscore-invalid-single", true),
            entry("underscore-truncated", true),
            entry("mixed-malformed", true),
            entry("gap-invalid-single", true),
            entry("gap-continuation-lead", true),
            entry("gap-truncated", true),
            entry("gap-truncated-before-multibyte-literal", true),
            entry("gap-invalid-before-match", true),
            entry("gap-retry-after-invalid", true),
            entry("wildcard-invalid-before-match", true),
            entry("wildcard-invalid-between-segments", true),
            entry("wildcard-prefix-invalid-next", true),
            entry("wildcard-prefix-invalid-end", true),
            entry("wildcard-prefix-invalid-then-ascii", true),
            entry("percent-underscore-invalid", true),
            // A lead byte followed by an invalid byte does not swallow it; Trino decodes C2 'a' as one character.
            entry("gap-lead-swallows-literal", true),
            // Overlong, surrogate, and out-of-range forms are one character per maximal subpart, not one per lead byte.
            entry("underscore-overlong", false),
            entry("underscore-invalid-continuation", false),
            entry("underscore-out-of-range", false),
            entry("underscore-surrogate", false),
            entry("underscore-above-unicode", false),
            entry("underscore-pair-overlong", true),
            entry("gap-overlong", false),
            entry("gap-invalid-continuation", false),
            entry("gap-out-of-range", false),
            entry("gap-surrogate", false),
            entry("wildcard-gap-overlong", false),
            // An overlong form never equals a literal; Trino decodes C1 A3 as 'c'.
            entry("gap-overlong-literal", false),
            entry("wildcard-overlong-literal", false));

    private static final int MALFORMED = -1;

    // Unicode Table 3-7, well-formed UTF-8 byte sequences: first-byte range, second-byte range, length.
    private static final int[][] WELL_FORMED_UTF8 = {
            {0xC2, 0xDF, 0x80, 0xBF, 2},
            {0xE0, 0xE0, 0xA0, 0xBF, 3},
            {0xE1, 0xEC, 0x80, 0xBF, 3},
            {0xED, 0xED, 0x80, 0x9F, 3},
            {0xEE, 0xEF, 0x80, 0xBF, 3},
            {0xF0, 0xF0, 0x90, 0xBF, 4},
            {0xF1, 0xF3, 0x80, 0xBF, 4},
            {0xF4, 0xF4, 0x80, 0x8F, 4},
    };

    @Test
    public void testCorpusShape()
    {
        List<TestCase> cases = loadCorpus();
        Set<String> names = new HashSet<>();
        for (TestCase testCase : cases) {
            assertThat(names.add(testCase.name()))
                    .as("unique case name: %s", testCase.name())
                    .isTrue();
            assertThat(testCase.escapeCodePoint().isEmpty() || Character.isValidCodePoint(testCase.escapeCodePoint().orElseThrow()))
                    .as("valid escape code point: %s", testCase.name())
                    .isTrue();
        }

        assertThat(cases).anyMatch(testCase -> testCase.sqlOutcome() == ERROR);
        assertThat(cases).anyMatch(testCase -> testCase.sqlOutcome() != testCase.optimizedOutcome());
        assertThat(names).contains(
                "empty-empty",
                "redundant-percent",
                "ordered-dense-false",
                "escaped-mixed",
                "malformed-pattern-replacement-match",
                "underscore-invalid-continuation",
                "supplementary-nfa-quirk");
    }

    @Test
    public void testSqlCompatibilityCorpus()
    {
        Set<String> deviations = new HashSet<>();
        for (TestCase testCase : loadCorpus()) {
            // Trino accepts a pattern that is not valid UTF-8; Regulator rejects it.
            if (testCase.sqlOutcome() == ERROR || Utf8.firstInvalidOffset(Slices.wrappedBuffer(testCase.pattern())) >= 0) {
                assertThatThrownBy(() -> compile(testCase))
                        .as(testCase.name())
                        .isInstanceOf(TrinoLikePatternSyntaxException.class);
                for (boolean aarch64 : new boolean[] {false, true}) {
                    TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                    assertThatThrownBy(() -> compile(testCase, options))
                            .as(testCase.name())
                            .isInstanceOf(TrinoLikePatternSyntaxException.class);
                }
                continue;
            }

            boolean expected = testCase.sqlOutcome() == MATCH;
            Boolean deviation = SQL_DEVIATIONS.get(testCase.name());
            if (deviation != null) {
                deviations.add(testCase.name());
                assertThat(deviation).as("deviation differs from Trino: %s", testCase.name()).isNotEqualTo(expected);
                assertThat(isValidUtf8(testCase.input()))
                        .as("only malformed input deviates: %s", testCase.name())
                        .isEqualTo(testCase.name().equals("supplementary-nfa-quirk"));
                expected = deviation;
            }

            // The wildcard and gap matchers index the backing array directly, so also match a
            // slice whose neighbors are continuation bytes that a stray read would consume.
            byte[] input = testCase.input();
            byte[] padded = new byte[input.length + 6];
            Arrays.fill(padded, (byte) 0x80);
            System.arraycopy(input, 0, padded, 3, input.length);
            // Every pattern also runs as generated bytecode with both emitter variants, which must
            // give the interpreted result.
            List<TrinoLikePattern> patterns = new ArrayList<>(List.of(compile(testCase)));
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                TrinoLikePattern generated = compile(testCase, options);
                assertThat(generated.usesGeneratedBytecode()).as(testCase.name()).isTrue();
                patterns.add(generated);
            }
            for (TrinoLikePattern pattern : patterns) {
                assertThat(pattern.matches(Slices.wrappedBuffer(input)))
                        .as(testCase.name())
                        .isEqualTo(expected);
                assertThat(pattern.matches(Slices.wrappedBuffer(padded, 3, input.length)))
                        .as("%s at a nonzero offset", testCase.name())
                        .isEqualTo(expected);
            }
        }
        assertThat(deviations).isEqualTo(SQL_DEVIATIONS.keySet());
    }

    @Test
    public void testMatchesCodePointReference()
    {
        // Malformed input matches as if each maximal invalid subpart were one U+FFFD.
        assertThat(referenceCharacters(bytes(0xE2, 0x82))).containsExactly(MALFORMED);
        assertThat(referenceCharacters(bytes(0xC0, 0xAF))).containsExactly(MALFORMED, MALFORMED);
        assertThat(referenceCharacters(bytes(0xC2, 'A'))).containsExactly(MALFORMED, 'A');
        assertThat(referenceCharacters(bytes(0xE0, 0x80))).containsExactly(MALFORMED, MALFORMED);
        assertThat(referenceCharacters(bytes(0xED, 0xA0, 0x80))).containsExactly(MALFORMED, MALFORMED, MALFORMED);
        assertThat(referenceCharacters(bytes(0xF4, 0x90, 0x80, 0x80))).containsExactly(MALFORMED, MALFORMED, MALFORMED, MALFORMED);
        assertThat(referenceCharacters(bytes(0xF7, 0xBF, 0xBF, 0xBF))).containsExactly(MALFORMED, MALFORMED, MALFORMED, MALFORMED);
        assertThat(referenceCharacters(bytes(0xF0, 0x9F, 0x98, 'x'))).containsExactly(MALFORMED, 'x');
        assertThat(referenceCharacters(bytes(0xEF, 0xBF, 0xBD))).containsExactly(0xFFFD);

        // Patterns draw from literals of every UTF-8 width, a literal longer than the short
        // comparison limit, wildcards, and escapes, so every plan is selected. Inputs follow the
        // pattern with substitutions from valid characters and malformed sequences. No pattern
        // contains U+FFFD, whose literal matches only its own bytes.
        String[] literals = {"a", "b", "ab", "\u03C0", "\u20AC", "\uD83D\uDE00", "0123456789abcdefg"};
        byte[][] substitutes = {
                bytes('a'), bytes('b'), bytes('z'), bytes('%'), bytes('_'),
                "\u03C0".getBytes(UTF_8), "\u20AC".getBytes(UTF_8), "\uD83D\uDE00".getBytes(UTF_8), "\uFFFD".getBytes(UTF_8),
                bytes(0xFF), bytes(0x80), bytes(0xC0, 0xAF), bytes(0xC1, 0xA3), bytes(0xC2), bytes(0xE2, 0x82), bytes(0xE0, 0x80),
                bytes(0xED, 0xA0, 0x80), bytes(0xF0, 0x9F, 0x98), bytes(0xF4, 0x90, 0x80, 0x80), bytes(0xF7, 0xBF, 0xBF, 0xBF),
        };
        Random random = new Random(20261016);
        Map<TrinoLikePattern.Plan, int[]> outcomes = new EnumMap<>(TrinoLikePattern.Plan.class);
        int malformedMatches = 0;
        int malformedMisses = 0;
        for (int patternIndex = 0; patternIndex < 10_000; patternIndex++) {
            boolean escaped = random.nextBoolean();
            List<String> atoms = new ArrayList<>();
            if (random.nextInt(5) == 0) {
                // The literal-gap shape: %, a literal of at least two bytes, then _ runs between literals.
                atoms.add("%");
                atoms.add(literals[2 + random.nextInt(literals.length - 2)]);
                for (int gap = random.nextInt(3); gap >= 0; gap--) {
                    atoms.addAll(Collections.nCopies(1 + random.nextInt(2), "_"));
                    atoms.add(literals[random.nextInt(literals.length)]);
                }
                if (random.nextBoolean()) {
                    atoms.add("%");
                }
            }
            else {
                for (int atom = random.nextInt(7); atom > 0; atom--) {
                    int choice = random.nextInt(10);
                    if (choice < 2) {
                        atoms.add("%");
                    }
                    else if (choice < 4) {
                        atoms.add("_");
                    }
                    else if (choice == 4 && escaped) {
                        atoms.add("\\" + "%_\\".charAt(random.nextInt(3)));
                    }
                    else {
                        atoms.add(literals[random.nextInt(literals.length)]);
                    }
                }
            }

            // Each template entry is null for %, empty for _, or the literal's bytes.
            StringBuilder patternText = new StringBuilder();
            List<byte[]> template = new ArrayList<>();
            for (String atom : atoms) {
                patternText.append(atom);
                template.add(switch (atom) {
                    case "%" -> null;
                    case "_" -> new byte[0];
                    default -> (atom.startsWith("\\") ? atom.substring(1) : atom).getBytes(UTF_8);
                });
            }
            Slice patternSlice = Slices.utf8Slice(patternText.toString());
            OptionalInt escape = escaped ? OptionalInt.of('\\') : OptionalInt.empty();
            TrinoLikePattern.Options interpretedOptions = TrinoLikePattern.Options.defaults();
            escape.ifPresent(interpretedOptions::setEscape);
            TrinoLikePattern pattern = TrinoLikePattern.compile(patternSlice, interpretedOptions);
            // Every pattern also runs as generated bytecode with both emitter variants.
            List<TrinoLikePattern> generatedPatterns = new ArrayList<>();
            for (boolean aarch64 : new boolean[] {false, true}) {
                TrinoLikePattern.Options options = TrinoLikePattern.Options.defaults().setGenerateBytecode(true).setAarch64ForTesting(aarch64);
                escape.ifPresent(options::setEscape);
                TrinoLikePattern generated = TrinoLikePattern.compile(patternSlice, options);
                assertThat(generated.usesGeneratedBytecode()).as(patternText.toString()).isTrue();
                generatedPatterns.add(generated);
            }
            List<TrinoLikeParser.Element> elements = TrinoLikeParser.parse(patternSlice, escape);

            for (int inputIndex = 0; inputIndex < 8; inputIndex++) {
                ByteArrayOutputStream inputBytes = new ByteArrayOutputStream();
                for (byte[] atom : template) {
                    int repetitions = atom == null ? random.nextInt(4) : 1;
                    for (int repetition = 0; repetition < repetitions; repetition++) {
                        boolean substitute = atom == null || atom.length == 0 || random.nextInt(8) == 0;
                        inputBytes.writeBytes(substitute ? substitutes[random.nextInt(substitutes.length)] : atom);
                    }
                }
                if (random.nextInt(4) == 0) {
                    inputBytes.writeBytes(substitutes[random.nextInt(substitutes.length)]);
                }
                byte[] input = inputBytes.toByteArray();

                boolean expected = referenceMatches(elements, input);
                byte[] padded = new byte[input.length + 6];
                Arrays.fill(padded, (byte) 0x80);
                System.arraycopy(input, 0, padded, 3, input.length);
                String description = patternText + " against " + HexFormat.of().formatHex(input);
                assertThat(pattern.matches(Slices.wrappedBuffer(input))).as(description).isEqualTo(expected);
                assertThat(pattern.matches(Slices.wrappedBuffer(padded, 3, input.length))).as(description).isEqualTo(expected);
                for (TrinoLikePattern generated : generatedPatterns) {
                    assertThat(generated.matches(Slices.wrappedBuffer(input))).as("generated %s", description).isEqualTo(expected);
                    assertThat(generated.matches(Slices.wrappedBuffer(padded, 3, input.length))).as("generated %s", description).isEqualTo(expected);
                }

                outcomes.computeIfAbsent(pattern.planForDiagnostics(), _ -> new int[2])[expected ? 1 : 0]++;
                if (!isValidUtf8(input)) {
                    if (expected) {
                        malformedMatches++;
                    }
                    else {
                        malformedMisses++;
                    }
                }
            }
        }

        assertThat(outcomes).containsOnlyKeys(TrinoLikePattern.Plan.values());
        outcomes.forEach((plan, counts) -> {
            assertThat(counts[0]).as("%s misses", plan).isGreaterThanOrEqualTo(20);
            assertThat(counts[1]).as("%s matches", plan).isGreaterThanOrEqualTo(20);
        });
        assertThat(malformedMatches).isGreaterThan(5_000);
        assertThat(malformedMisses).isGreaterThan(5_000);
    }

    @Test
    public void testNonZeroInputOffset()
    {
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%needle%"));
        Slice input = Slices.utf8Slice("ignored-xxneedleyy-ignored").slice(8, 10);
        assertThat(pattern.matches(input)).isTrue();
    }

    @Test
    public void testDirectLiteralPlansWithMultibyteNonZeroInputOffset()
    {
        assertDirectLiteralPlan("π", "π", EQUALS, true);
        assertDirectLiteralPlan("π", "ρ", EQUALS, false);
        assertDirectLiteralPlan("π%", "π-tail", STARTS_WITH, true);
        assertDirectLiteralPlan("π%", "head-π", STARTS_WITH, false);
        assertDirectLiteralPlan("%π", "head-π", ENDS_WITH, true);
        assertDirectLiteralPlan("%π", "π-tail", ENDS_WITH, false);
        assertDirectLiteralPlan("%π%", "head-π-tail", CONTAINS, true);
        assertDirectLiteralPlan("%π%", "head-ρ-tail", CONTAINS, false);
    }

    @Test
    public void testPlanSelectionAndNormalization()
    {
        assertPlan("", EMPTY);
        assertPlan("needle", EQUALS);
        assertPlan("needle%%%", STARTS_WITH);
        assertPlan("%%%needle", ENDS_WITH);
        assertPlan("%%%needle%%%", CONTAINS);
        assertPlan("%alpha%%omega%", ORDERED_LITERALS);
        assertPlan("alpha%%omega", ORDERED_LITERALS);
        assertPlan("_", TRINO_WILDCARD);
        assertPlan("%alpha_omega%", LITERAL_GAPS);
        assertPlan("%a_b%", TRINO_WILDCARD);

        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("\\%"), TrinoLikePattern.Options.defaults().setEscape('\\')).planForDiagnostics())
                .isEqualTo(EQUALS);
        // An escaped underscore is a literal, so the pattern is a prefix.
        TrinoLikePattern escapedUnderscore = TrinoLikePattern.compile(Slices.utf8Slice("user\\_%"), TrinoLikePattern.Options.defaults().setEscape('\\'));
        assertThat(escapedUnderscore.planForDiagnostics()).isEqualTo(STARTS_WITH);
        assertThat(escapedUnderscore.matches(Slices.utf8Slice("user_name"))).isTrue();
        assertThat(escapedUnderscore.matches(Slices.utf8Slice("username"))).isFalse();

        // Everyday patterns compile with a backslash escape.
        for (String pattern : List.of(
                "%needle%",
                "prefix%",
                "%suffix",
                "exact match",
                "_",
                "%",
                "a_b_c",
                "%foo%bar%",
                "%a__b%",
                "prefix%middle%suffix",
                "___%",
                "%x",
                "%alpha%omega%",
                "%😀%",
                "http://%.example.com/%",
                "ERROR%",
                "%2024-__-__%",
                "abc",
                "%a%b%c%d%e%",
                "%needle",
                "%éè%",
                "____-__-__",
                "%.jpg")) {
            assertThat(TrinoLikePattern.compile(Slices.utf8Slice(pattern), TrinoLikePattern.Options.defaults().setEscape('\\'))).as(pattern).isNotNull();
        }
    }

    @Test
    public void testOrderedLiteralSharedSearchRoute()
    {
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%alpha%omega%tail%"));
        assertThat(pattern.planForDiagnostics()).isEqualTo(ORDERED_LITERALS);
        assertThat(pattern.usesSharedOrderedLiteralSearchForDiagnostics()).isTrue();

        byte[] bytes = {'!', '!', (byte) 0xFF, 'a', 'l', 'p', 'h', 'a', '-', 'o', 'm', 'e', 'g', 'a', '-', 't', 'a', 'i', 'l', (byte) 0xC0, '!', '!'};
        Slice input = Slices.wrappedBuffer(bytes).slice(2, bytes.length - 4);
        assertThat(pattern.matches(input)).isTrue();
        assertThat(pattern.matches(Slices.utf8Slice("alpha-omega-miss"))).isFalse();
    }

    @Test
    public void testContainsSearchRoute()
    {
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%needle%"));
        assertThat(pattern.planForDiagnostics()).isEqualTo(CONTAINS);
        assertThat(pattern.usesContainsSearchForDiagnostics()).isTrue();
        // A one-byte literal has no contains search; LiteralMatchKernel.findByte finds it.
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("%x%")).usesContainsSearchForDiagnostics()).isFalse();

        byte[] bytes = {'!', '!', (byte) 0xFF, 'x', 'n', 'e', 'e', 'd', 'l', 'e', (byte) 0xC0, '!', '!'};
        Slice input = Slices.wrappedBuffer(bytes).slice(2, bytes.length - 4);
        assertThat(pattern.matches(input)).isTrue();
        assertThat(pattern.matches(Slices.utf8Slice("needl-needlx"))).isFalse();
    }

    @Test
    public void testLiteralGapSharedSearchRoute()
    {
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%alpha_bravo_charlie%"));
        assertThat(pattern.usesSharedLiteralGapSearchForDiagnostics()).isTrue();

        Slice backing = Slices.utf8Slice("!xxalpha💰bravo-charlieyy?");
        Slice input = backing.slice(1, backing.length() - 2);
        assertThat(pattern.matches(input)).isTrue();
        assertThat(pattern.matches(Slices.utf8Slice("alpha-bravocharlie"))).isFalse();
        assertThat(pattern.matches(Slices.utf8Slice("alpha-bravo-charlie"))).isTrue();
        assertThat(pattern.matches(Slices.utf8Slice("bravo-alpha-charlie"))).isFalse();

        TrinoLikePattern retry = TrinoLikePattern.compile(Slices.utf8Slice("%alpha_omega%"));
        assertThat(retry.matches(Slices.utf8Slice("alpha--alpha💰omega"))).isTrue();
        assertThat(retry.matches(Slices.utf8Slice("alpha\nomega"))).isTrue();

        TrinoLikePattern multipleCodePoints = TrinoLikePattern.compile(Slices.utf8Slice("%alpha__omega%"));
        assertThat(multipleCodePoints.usesSharedLiteralGapSearchForDiagnostics()).isTrue();
        assertThat(multipleCodePoints.matches(Slices.utf8Slice("alpha💰πomega"))).isTrue();
        assertThat(multipleCodePoints.matches(Slices.utf8Slice("alpha💰omega"))).isFalse();

        TrinoLikePattern denseSingleBytePrefix = TrinoLikePattern.compile(Slices.utf8Slice("%a_b%"));
        assertThat(denseSingleBytePrefix.usesSharedLiteralGapSearchForDiagnostics()).isFalse();
        assertThat(denseSingleBytePrefix.matches(Slices.utf8Slice("aaa"))).isFalse();
        assertThat(denseSingleBytePrefix.matches(Slices.utf8Slice("aaab"))).isTrue();
    }

    @Test
    public void testAsciiWildcardParserUsesCopiedLiterals()
    {
        Slice source = Slices.utf8Slice("xx%alpha_omega%yy");
        Slice pattern = source.slice(2, source.length() - 4);
        List<TrinoLikeParser.Element> parsed = TrinoLikeParser.parseAsciiNoEscape(pattern);
        assertThat(parsed).containsExactly(
                TrinoLikeParser.ZeroOrMore.INSTANCE,
                new TrinoLikeParser.Literal(Slices.utf8Slice("alpha")),
                new TrinoLikeParser.Any(1),
                new TrinoLikeParser.Literal(Slices.utf8Slice("omega")),
                TrinoLikeParser.ZeroOrMore.INSTANCE);
        assertThat(TrinoLikeParser.parse(pattern, OptionalInt.empty())).isEqualTo(parsed);
        assertThat(TrinoLikeParser.parseAsciiNoEscape(Slices.utf8Slice("\u03C0%"))).isNull();
        assertThat(TrinoLikeParser.parse(Slices.utf8Slice("a\u03C0%"), OptionalInt.empty()))
                .containsExactly(new TrinoLikeParser.Literal(Slices.utf8Slice("a\u03C0")), TrinoLikeParser.ZeroOrMore.INSTANCE);
        for (String ascii : List.of("", "%", "_", "__%", "abc", "prefix%", "%suffix", "%alpha_omega%", "a%%b", "a__b%")) {
            assertThat(TrinoLikeParser.parseAsciiNoEscape(Slices.utf8Slice(ascii)))
                    .as(ascii)
                    .isEqualTo(TrinoLikeParser.parse(Slices.utf8Slice(ascii), OptionalInt.of('\\')));
        }

        source.fill((byte) 'x');
        assertThat(literalText(parsed.get(1))).isEqualTo("alpha");
    }

    @Test
    public void testAsciiFastPathMatchesGeneralParser()
    {
        // The general parser runs whenever an escape is supplied. An escape code point that no
        // pattern contains makes it the reference for the no-escape fast path, over patterns that
        // mix wildcards, escapes and multibyte runes at non-zero slice offsets.
        byte[][] atoms = {
                {'a'}, {'b'}, {'%'}, {'_'}, {'\\'}, {'!'},
                {(byte) 0xCF, (byte) 0x80},
                {(byte) 0xE2, (byte) 0x82, (byte) 0xAC},
                {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD},
                {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80},
        };
        OptionalInt absentEscape = OptionalInt.of(0x2603);
        Random random = new Random(20260923);
        int fastPathPatterns = 0;
        for (int iteration = 0; iteration < 20_000; iteration++) {
            int atomCount = random.nextInt(9);
            byte[] body = new byte[0];
            for (int atom = 0; atom < atomCount; atom++) {
                byte[] next = atoms[random.nextInt(atoms.length)];
                body = Arrays.copyOf(body, body.length + next.length);
                System.arraycopy(next, 0, body, body.length - next.length, next.length);
            }
            int prefix = random.nextInt(4);
            byte[] backing = new byte[prefix + body.length + random.nextInt(4)];
            Arrays.fill(backing, (byte) 0xFF);
            System.arraycopy(body, 0, backing, prefix, body.length);
            Slice pattern = Slices.wrappedBuffer(backing, prefix, body.length);
            String description = "pattern " + Arrays.toString(body) + " at offset " + prefix;

            List<TrinoLikeParser.Element> reference = TrinoLikeParser.parse(pattern, absentEscape);
            List<TrinoLikeParser.Element> parsed = TrinoLikeParser.parse(pattern, OptionalInt.empty());
            assertThat(parsed).as(description).isEqualTo(reference);

            List<TrinoLikeParser.Element> fast = TrinoLikeParser.parseAsciiNoEscape(pattern);
            boolean ascii = true;
            for (byte value : body) {
                ascii &= value >= 0;
            }
            if (ascii) {
                fastPathPatterns++;
                assertThat(fast).as(description).isEqualTo(reference);
            }
            else {
                assertThat(fast).as(description).isNull();
            }
            assertLiteralsCopied(parsed, backing);
        }
        assertThat(fastPathPatterns).isGreaterThan(1_000);
    }

    @Test
    public void testSimpleAsciiConstructionRoute()
    {
        assertSimpleAsciiConstruction("needle", true);
        assertSimpleAsciiConstruction("needle%", true);
        assertSimpleAsciiConstruction("%needle", true);
        assertSimpleAsciiConstruction("%needle%", true);

        assertSimpleAsciiConstruction("needle%%%", false);
        assertSimpleAsciiConstruction("%alpha%omega%", false);
        assertSimpleAsciiConstruction("_", false);
        assertSimpleAsciiConstruction("π", false);
    }

    @Test
    public void testCompiledSimplePatternDoesNotRetainCallerBuffer()
    {
        byte[] backing = "xxneedle%yy".getBytes(StandardCharsets.UTF_8);
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.wrappedBuffer(backing).slice(2, 7));
        Arrays.fill(backing, (byte) 'x');

        assertThat(pattern.matches(Slices.utf8Slice("needle-value"))).isTrue();
        assertThat(pattern.matches(Slices.utf8Slice("xxxxxx-value"))).isFalse();
        assertThat(pattern.pattern()).isEqualTo(Slices.utf8Slice("needle%"));
        pattern.pattern().setByte(0, 'x');
        assertThat(pattern.pattern()).isEqualTo(Slices.utf8Slice("needle%"));
    }

    @Test
    public void testEqualsComparesPatternAndOptions()
    {
        // Each compile that generates bytecode defines its own class, and two compiles of one
        // pattern and options compare equal whichever class each built, both for a simple
        // pattern, which keeps only its literal, and for one that keeps its source.
        TrinoLikePattern.Options generate = TrinoLikePattern.Options.defaults().setGenerateBytecode(true);
        for (String source : List.of("%needle%", "a_c%")) {
            TrinoLikePattern compiled = TrinoLikePattern.compile(Slices.utf8Slice(source), generate);
            TrinoLikePattern recompiled = TrinoLikePattern.compile(Slices.utf8Slice(source), generate);
            assertThat(recompiled.getClass()).as(source).isNotEqualTo(compiled.getClass());
            assertThat(recompiled).as(source).isEqualTo(compiled).hasSameHashCodeAs(compiled);
            assertThat(TrinoLikePattern.compile(Slices.utf8Slice(source))).as(source).isNotEqualTo(compiled);
        }

        // Compiling without options uses the default options. A different pattern or escape
        // makes the patterns unequal.
        TrinoLikePattern simple = TrinoLikePattern.compile(Slices.utf8Slice("%needle%"));
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("%needle%"), TrinoLikePattern.Options.defaults())).isEqualTo(simple).hasSameHashCodeAs(simple);
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("%needles%"))).isNotEqualTo(simple);
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("%needle%"), TrinoLikePattern.Options.defaults().setEscape('#'))).isNotEqualTo(simple);
    }

    @Test
    public void testLiteralGapCountsFillTheGapArray()
    {
        // Elements: %, literal, then (any, literal) pairs; a gap is recorded for every pair, so the
        // array sized from the element count is exactly full when every element is used.
        List<TrinoLikeParser.Element> elements = TrinoLikeParser.parse(Slices.utf8Slice("%ab_cd__ef___gh"), OptionalInt.empty());
        assertThat(elements).hasSize(8);
        LiteralGapMatcher matcher = LiteralGapMatcher.analyze(elements, 0, elements.size() - 1, false);
        assertThat(matcher).isNotNull();
        assertThat(matcher.codePointGaps()).containsExactly(1, 2, 3);
        assertThat(matches(matcher, "xabycdzzefzzzghx")).isTrue();
        assertThat(matches(matcher, "xabycdzzefzzghx")).isFalse();

        // A shorter element range records only the gaps inside it.
        LiteralGapMatcher shorter = LiteralGapMatcher.analyze(elements, 0, 5, false);
        assertThat(shorter).isNotNull();
        assertThat(shorter.codePointGaps()).containsExactly(1, 2);
    }

    @Test
    public void testEscapedLiteralsDoNotAliasThePattern()
    {
        // An escape forces the buffered literal path; the compiled pattern must not observe later
        // writes to the caller's bytes, including bytes outside the pattern's slice.
        byte[] backing = "xxa\\%b_cyy".getBytes(StandardCharsets.UTF_8);
        Slice pattern = Slices.wrappedBuffer(backing, 2, backing.length - 4);
        TrinoLikePattern compiled = TrinoLikePattern.compile(pattern, TrinoLikePattern.Options.defaults().setEscape('\\'));
        assertThat(compiled.matches(Slices.utf8Slice("a%bxc"))).isTrue();
        assertThat(compiled.matches(Slices.utf8Slice("a%b\u00E9c"))).isTrue();
        assertThat(compiled.matches(Slices.utf8Slice("aXbxc"))).isFalse();
        assertThat(compiled.matches(Slices.utf8Slice("a%bc"))).isFalse();

        Arrays.fill(backing, (byte) 'z');
        assertThat(compiled.matches(Slices.utf8Slice("a%bxc"))).isTrue();
        assertThat(compiled.matches(Slices.utf8Slice("a%b\u00E9c"))).isTrue();
        assertThat(compiled.matches(Slices.utf8Slice("aXbxc"))).isFalse();
        assertThat(compiled.matches(Slices.utf8Slice("zzzzz"))).isFalse();
        assertThat(compiled.pattern()).isEqualTo(Slices.utf8Slice("a\\%b_c"));
    }

    @Test
    public void testParsedLiteralsDecodeEscapes()
    {
        byte[] storage = "xxab%c_d\\%e\\\\f".getBytes(StandardCharsets.UTF_8);
        Slice pattern = Slices.wrappedBuffer(storage, 2, storage.length - 2);
        List<TrinoLikeParser.Element> elements = TrinoLikeParser.parse(pattern, OptionalInt.of('\\'));
        assertThat(elements).hasSize(5);
        assertThat(literalText(elements.get(0))).isEqualTo("ab");
        assertThat(elements.get(1)).isEqualTo(TrinoLikeParser.ZeroOrMore.INSTANCE);
        assertThat(literalText(elements.get(2))).isEqualTo("c");
        assertThat(elements.get(3)).isEqualTo(new TrinoLikeParser.Any(1));
        assertThat(literalText(elements.get(4))).isEqualTo("d%e\\f");
        assertLiteralsCopied(elements, storage);
    }

    @Test
    public void testSyntaxErrors()
    {
        assertThatThrownBy(() -> TrinoLikePattern.compile(Slices.utf8Slice("abc\\"), TrinoLikePattern.Options.defaults().setEscape('\\')))
                .isInstanceOf(TrinoLikePatternSyntaxException.class)
                .extracting("byteOffset")
                .isEqualTo(3);
        assertThatThrownBy(() -> TrinoLikePattern.compile(Slices.utf8Slice("abc\\x"), TrinoLikePattern.Options.defaults().setEscape('\\')))
                .isInstanceOf(TrinoLikePatternSyntaxException.class)
                .extracting("byteOffset")
                .isEqualTo(4);
        TrinoLikePattern supplementaryEscape = TrinoLikePattern.compile(Slices.utf8Slice("😀%"), TrinoLikePattern.Options.defaults().setEscape(0x1F600));
        assertThat(supplementaryEscape.matches(Slices.utf8Slice("%"))).isTrue();
        assertThatThrownBy(() -> TrinoLikePattern.Options.defaults().setEscape(Character.MAX_CODE_POINT + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("escapeCodePoint must be a Unicode scalar value: 1114112");
        assertThatThrownBy(() -> TrinoLikePattern.Options.defaults().setEscape(Character.MIN_SURROGATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("escapeCodePoint must be a Unicode scalar value: 55296");
        assertThatThrownBy(() -> TrinoLikePattern.Options.defaults().setEscape(Character.MAX_SURROGATE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("escapeCodePoint must be a Unicode scalar value: 57343");
        TrinoLikePattern.Options clearedEscape = TrinoLikePattern.Options.defaults().setEscape('\\').clearEscape();
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice("abc\\"), clearedEscape).matches(Slices.utf8Slice("abc\\"))).isTrue();

        assertEscapeErrorOffset(new byte[] {(byte) 0xC3, (byte) 0xA9, '\\'}, 2);
        assertEscapeErrorOffset(new byte[] {(byte) 0xC3, (byte) 0xA9, '\\', 'x'}, 3);
        assertEscapeErrorOffset(new byte[] {'a', (byte) 0xE2, (byte) 0x82, (byte) 0xAC, '\\', 'x'}, 5);

        byte[] backing = new byte[] {'!', '!', (byte) 0xC3, (byte) 0xA9, '\\', 'x', '!', '!'};
        Slice pattern = Slices.wrappedBuffer(backing).slice(2, 4);
        assertThatThrownBy(() -> TrinoLikePattern.compile(pattern, TrinoLikePattern.Options.defaults().setEscape('\\')))
                .isInstanceOf(TrinoLikePatternSyntaxException.class)
                .extracting("byteOffset")
                .isEqualTo(3);

        // Trino accepts a pattern that is not valid UTF-8; Regulator rejects it at the first bad byte.
        assertInvalidUtf8Offset(new byte[] {'a', (byte) 0xE2, (byte) 0x82, 'b'}, 1);
        assertInvalidUtf8Offset(new byte[] {'%', '_', (byte) 0xED, (byte) 0xA0, (byte) 0x80}, 2);
        assertInvalidUtf8Offset(new byte[] {(byte) 0xFF}, 0);
    }

    @Test
    public void testConcurrentMatching()
            throws Exception
    {
        TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%alpha_omega%"));
        Slice match = Slices.utf8Slice("xxalpha💰omegayy");
        Slice miss = Slices.utf8Slice("xxalphaomegayy");
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int task = 0; task < 100; task++) {
                int taskId = task;
                futures.add(executor.submit(() -> pattern.matches((taskId & 1) == 0 ? match : miss)));
            }
            for (int task = 0; task < futures.size(); task++) {
                assertThat(futures.get(task).get()).isEqualTo((task & 1) == 0);
            }
        }
    }

    private static void assertPlan(String pattern, TrinoLikePattern.Plan expected)
    {
        assertThat(TrinoLikePattern.compile(Slices.utf8Slice(pattern)).planForDiagnostics())
                .as(pattern)
                .isEqualTo(expected);
    }

    private static void assertSimpleAsciiConstruction(String pattern, boolean expected)
    {
        assertThat(TrinoLikePattern.usesSimpleAsciiConstructionForDiagnostics(Slices.utf8Slice(pattern)))
                .as(pattern)
                .isEqualTo(expected);
    }

    private static void assertDirectLiteralPlan(String pattern, String input, TrinoLikePattern.Plan plan, boolean expected)
    {
        Slice logicalInput = Slices.utf8Slice(input);
        Slice offsetInput = Slices.utf8Slice("ignored-" + input + "-ignored").slice(8, logicalInput.length());
        TrinoLikePattern compiledPattern = TrinoLikePattern.compile(Slices.utf8Slice(pattern));

        assertThat(compiledPattern.planForDiagnostics()).as(pattern).isEqualTo(plan);
        assertThat(compiledPattern.matches(offsetInput)).as("%s against %s", pattern, input).isEqualTo(expected);
    }

    private static void assertEscapeErrorOffset(byte[] pattern, int byteOffset)
    {
        assertThatThrownBy(() -> TrinoLikePattern.compile(Slices.wrappedBuffer(pattern), TrinoLikePattern.Options.defaults().setEscape('\\')))
                .isInstanceOf(TrinoLikePatternSyntaxException.class)
                .extracting("byteOffset")
                .isEqualTo(byteOffset);
    }

    private static void assertInvalidUtf8Offset(byte[] pattern, int byteOffset)
    {
        assertThatThrownBy(() -> TrinoLikePattern.compile(Slices.wrappedBuffer(pattern)))
                .isInstanceOf(TrinoLikePatternSyntaxException.class)
                .extracting("byteOffset")
                .isEqualTo(byteOffset);
        assertEscapeErrorOffset(pattern, byteOffset);
    }

    private static TrinoLikePattern compile(TestCase testCase)
    {
        return compile(testCase, TrinoLikePattern.Options.defaults());
    }

    private static TrinoLikePattern compile(TestCase testCase, TrinoLikePattern.Options options)
    {
        testCase.escapeCodePoint().ifPresent(options::setEscape);
        return TrinoLikePattern.compile(Slices.wrappedBuffer(testCase.pattern()), options);
    }

    private static String literalText(TrinoLikeParser.Element element)
    {
        return ((TrinoLikeParser.Literal) element).bytes().toStringUtf8();
    }

    // Every literal must be a copy, so later writes to the caller's array cannot reach it.
    private static void assertLiteralsCopied(List<TrinoLikeParser.Element> elements, byte[] callerArray)
    {
        for (TrinoLikeParser.Element element : elements) {
            if (element instanceof TrinoLikeParser.Literal literal) {
                assertThat(literal.bytes().byteArray()).isNotSameAs(callerArray);
            }
        }
    }

    private static boolean matches(LiteralGapMatcher matcher, String input)
    {
        Slice slice = Slices.utf8Slice(input);
        return matcher.matches(slice, 0, slice.length());
    }

    // Reference LIKE: decode the input, then match code points. A literal never equals a
    // MALFORMED character; _ and % consume it like any other.
    private static boolean referenceMatches(List<TrinoLikeParser.Element> pattern, byte[] input)
    {
        int[] characters = referenceCharacters(input);
        // matched[i]: the pattern elements seen so far match exactly characters[0, i)
        boolean[] matched = new boolean[characters.length + 1];
        matched[0] = true;
        for (TrinoLikeParser.Element element : pattern) {
            switch (element) {
                case TrinoLikeParser.ZeroOrMore _ -> {
                    for (int index = 1; index <= characters.length; index++) {
                        matched[index] |= matched[index - 1];
                    }
                }
                case TrinoLikeParser.Any any -> matched = shift(matched, characters, any.count(), null);
                case TrinoLikeParser.Literal literal -> {
                    int[] codePoints = literal.bytes().toStringUtf8().codePoints().toArray();
                    matched = shift(matched, characters, codePoints.length, codePoints);
                }
            }
        }
        return matched[characters.length];
    }

    // Advances every match by count characters, which must equal codePoints when they are given.
    private static boolean[] shift(boolean[] matched, int[] characters, int count, int[] codePoints)
    {
        boolean[] next = new boolean[matched.length];
        for (int start = 0; start + count < matched.length; start++) {
            boolean equal = matched[start];
            for (int index = 0; equal && codePoints != null && index < count; index++) {
                equal = characters[start + index] == codePoints[index];
            }
            next[start + count] = equal;
        }
        return next;
    }

    // Decodes UTF-8, reading each maximal subpart of malformed input as one MALFORMED character
    // (Unicode chapter 3, "U+FFFD Substitution of Maximal Subparts"). The JVM decoder is not the
    // reference because it replaces an encoded surrogate such as ED A0 80 with one U+FFFD, not three.
    private static int[] referenceCharacters(byte[] input)
    {
        List<Integer> characters = new ArrayList<>();
        int position = 0;
        while (position < input.length) {
            int first = input[position] & 0xFF;
            int[] form = null;
            for (int[] candidate : WELL_FORMED_UTF8) {
                if (first >= candidate[0] && first <= candidate[1]) {
                    form = candidate;
                }
            }
            int width = 1;
            if (form != null && position + 1 < input.length && (input[position + 1] & 0xFF) >= form[2] && (input[position + 1] & 0xFF) <= form[3]) {
                width = 2;
                while (width < form[4] && position + width < input.length && (input[position + width] & 0xC0) == 0x80) {
                    width++;
                }
            }
            boolean wellFormed = first < 0x80 || (form != null && width == form[4]);
            characters.add(wellFormed ? new String(input, position, width, UTF_8).codePointAt(0) : MALFORMED);
            position += width;
        }
        return characters.stream().mapToInt(Integer::intValue).toArray();
    }

    private static boolean isValidUtf8(byte[] input)
    {
        try {
            UTF_8.newDecoder().decode(ByteBuffer.wrap(input));
            return true;
        }
        catch (CharacterCodingException e) {
            return false;
        }
    }

    private static byte[] bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }

    private static List<TestCase> loadCorpus()
    {
        return TsvTestData.load(CORPUS, 6, 95).stream()
                .map(row -> new TestCase(
                        row.field(0),
                        HexFormat.of().parseHex(row.field(1)),
                        row.field(2).equals("-") ? OptionalInt.empty() : OptionalInt.of(Integer.parseInt(row.field(2), 16)),
                        HexFormat.of().parseHex(row.field(3)),
                        Outcome.parse(row.field(4)),
                        Outcome.parse(row.field(5))))
                .toList();
    }

    enum Outcome
    {
        MATCH,
        NO_MATCH,
        ERROR;

        static Outcome parse(String value)
        {
            return switch (value) {
                case "true" -> MATCH;
                case "false" -> NO_MATCH;
                case "error" -> ERROR;
                default -> throw new IllegalArgumentException("unknown Trino LIKE outcome: " + value);
            };
        }
    }

    private record TestCase(String name, byte[] pattern, OptionalInt escapeCodePoint, byte[] input, Outcome sqlOutcome, Outcome optimizedOutcome) {}
}
