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
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The collection's core is shared with FilteredRe2 and tested there; these tests cover what the
// Rust language changes: its parse, its string and byte modes, and the raw bytes of byte mode.
public class TestFilteredRustRegexp
{
    // The long s and Kelvin sign, which fold with s and k; an Arabic-Indic and an NKo digit, which
    // Unicode \d matches; a no-break space and an em space, which Unicode \s matches; and ASCII.
    private static final String ALPHABET = "sSkK\u017F\u212A\u0663\u07C0\u00A0\u2003ax0 ";
    // Byte-mode pieces that match raw bytes above 0x7F, alone or inside a literal string, a
    // Unicode-mode character in a byte-mode pattern, and case folding in either mode.
    private static final String[] BYTE_PIECES = {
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
    private static final byte[][] TEXT_PIECES = textPieces();

    @Test
    public void testByteModeRawBytesGiveNoAtoms()
    {
        // A byte above 0x7F is no character, so it gives no atom, and the string's ASCII runs
        // are its atoms. The bytes C3 89 are É in UTF-8 text, which canonicalizes to é, so an atom
        // of the raw bytes would not be found in text the pattern matches.
        FilteredRustRegexp filtered = buildFiltered(RustRegexp.Options.bytes(), "(?-u:\\xC3\\x89)xyz(?-u:\\xFF)abc", "(?-u:[\\x80-\\x85])xyz");
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactlyInAnyOrder("xyz", "abc");
        assertOneCallMatches(filtered, bytes(0xC3, 0x89, 'x', 'y', 'z', 0xFF, 'a', 'b', 'c'), 0);
        assertOneCallMatches(filtered, bytes('a', 0x85, 'x', 'y', 'z'), 1);

        // A Unicode-mode character in a byte-mode pattern matches its UTF-8 bytes, so it gives
        // its canonical atom, as in string mode, and both modes share one collection.
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        builder.add(utf8("\u00C9xyz"), RustRegexp.Options.bytes());
        builder.add(utf8("(?i)\u00E9xyz"), RustRegexp.Options.defaults());
        filtered = builder.build();
        assertThat(filtered.atoms()).extracting(Slice::toStringUtf8).containsExactly("\u00E9xyz");
        assertOneCallMatches(filtered, utf8("\u00C9xyz"), 0, 1);
        assertOneCallMatches(filtered, utf8("\u00E9XYZ"), 1);
    }

    // Rust counts have no 1,000 cap, and the compiler holds a huge count of a class compactly, but
    // its expansion would not fit the compile budget, so the pattern stays unfiltered: it gives no
    // atom and is a candidate for every text.
    @Test
    public void testHugeCountedRepetitionStaysUnfiltered()
    {
        for (RustRegexp.Options options : List.of(RustRegexp.Options.defaults(), RustRegexp.Options.bytes())) {
            FilteredRustRegexp filtered = buildFiltered(options, "\\w{2147483647}");
            assertThat(filtered.atoms()).isEmpty();
            assertThat(filtered.potentialPatternIds(new int[0])).containsExactly(0);
            assertOneCallMatches(filtered, utf8("abc"));
        }
    }

    @Test
    public void testFailedAddLeavesBuilderUnchanged()
    {
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        assertThat(builder.add(utf8("abc"), RustRegexp.Options.defaults())).isZero();

        assertThatThrownBy(() -> builder.add(utf8("("), RustRegexp.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        // A raw byte above 0x7F parses only in byte mode.
        assertThatThrownBy(() -> builder.add(utf8("(?-u:\\xFF)"), RustRegexp.Options.defaults()))
                .isInstanceOf(RegexpParseException.class);
        // The parse succeeds and the compile exceeds its budget.
        assertThatThrownBy(() -> builder.add(utf8("(\\w+\\s){50}"), RustRegexp.Options.defaults().setMaxMemory(1)))
                .isInstanceOf(RegexpCompileMemoryLimitException.class);
        assertThatThrownBy(() -> builder.add(null, RustRegexp.Options.defaults()))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("pattern is null");
        assertThat(builder.size()).isOne();

        FilteredRustRegexp filtered = builder.build();
        assertThat(filtered.patternCount()).isOne();
        assertOneCallMatches(filtered, utf8("xabc"), 0);
        assertThatThrownBy(() -> builder.add(utf8("def"), RustRegexp.Options.defaults()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("FilteredRustRegexp builder has already built a collection");
    }

    // Every uap-core test user agent gets, from the filtered collection, the patterns and first
    // match that searching every rule finds.
    @ParameterizedTest
    @EnumSource(Section.class)
    public void testUapCoreMatchesSearchingEveryRule(Section section)
    {
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        for (Rule rule : section.rules()) {
            builder.add(utf8(rule.regex()), RustRegexp.Options.defaults());
        }
        FilteredRustRegexp filtered = builder.build();
        assertThat(filtered.atoms()).isNotEmpty();
        assertThat(filtered.atomSearchForDiagnostics()).isNotNull();

        for (JsonObject testCase : section.testCases()) {
            Slice userAgent = utf8(testCase.getString("user_agent_string"));
            assertOneCallMatches(filtered, userAgent, searchEveryPattern(filtered, userAgent));
        }
    }

    // Random small collections that mix string-mode and byte-mode patterns over characters whose
    // folds and classes reach outside ASCII and raw bytes that are not UTF-8, searched in text
    // that mixes both.
    @Test
    public void testOneCallMatchingEqualsSearchingEveryPattern()
    {
        Random random = new Random(20261210);
        for (int collection = 0; collection < 400; collection++) {
            FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder(1 + random.nextInt(3));
            int patternCount = 1 + random.nextInt(6);
            for (int pattern = 0; pattern < patternCount; pattern++) {
                boolean byteMode = random.nextBoolean();
                RustRegexp.Options options = (byteMode ? RustRegexp.Options.bytes() : RustRegexp.Options.defaults())
                        .setCaseInsensitive(random.nextBoolean());
                builder.add(utf8(randomPattern(random, byteMode)), options);
            }
            FilteredRustRegexp filtered = builder.build();
            for (int textIndex = 0; textIndex < 30; textIndex++) {
                Slice text = randomText(random, random.nextInt(12));
                assertOneCallMatches(filtered, text, searchEveryPattern(filtered, text));
            }
        }
    }

    // Each code point with a case partner, as a case-insensitive literal in either mode, is a
    // candidate for every text its pattern matches that differs from it only in case.
    @Test
    public void testCaseClassMembersPreserveMatchingPatterns()
    {
        List<Integer> casedCodePoints = new ArrayList<>();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (CaseFolding.RE2.cycleFoldRune(codePoint) != codePoint) {
                casedCodePoints.add(codePoint);
            }
        }
        assertThat(casedCodePoints).hasSizeGreaterThan(2_000);

        List<RustRegexp.Options> foldingOptions = List.of(
                RustRegexp.Options.defaults().setCaseInsensitive(true),
                RustRegexp.Options.bytes().setCaseInsensitive(true));
        for (RustRegexp.Options options : foldingOptions) {
            FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
            for (int codePoint : casedCodePoints) {
                builder.add(utf8("<" + Character.toString(codePoint) + ">"), options);
            }
            FilteredRustRegexp filtered = builder.build();
            for (int patternId = 0; patternId < casedCodePoints.size(); patternId++) {
                int codePoint = casedCodePoints.get(patternId);
                int member = codePoint;
                do {
                    Slice text = utf8("<" + Character.toString(member) + ">");
                    if (filtered.pattern(patternId).find(text)) {
                        assertThat(filtered.matchingPatternIds(text)).as("U+%04X in a pattern of U+%04X", member, codePoint).contains(patternId);
                    }
                    member = CaseFolding.RE2.cycleFoldRune(member);
                }
                while (member != codePoint);
            }
        }
    }

    private static int[] searchEveryPattern(FilteredRustRegexp filtered, Slice text)
    {
        return IntStream.range(0, filtered.patternCount())
                .filter(patternId -> filtered.pattern(patternId).find(text))
                .toArray();
    }

    // One-call results name the expected patterns, and the first carries the match its pattern
    // finds on its own.
    private static void assertOneCallMatches(FilteredRustRegexp filtered, Slice text, int... expectedPatternIds)
    {
        assertThat(filtered.matchingPatternIds(text))
                .as("matchingPatternIds of %s", text.toStringUtf8())
                .containsExactly(expectedPatternIds);
        FilteredRustRegexp.PatternMatch first = filtered.firstMatchResult(text);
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

    // A concatenation of literals, small classes, Unicode \d, \s, and \w, word boundaries,
    // repeats, alternations, groups that turn case folding on or off, and in byte mode, pieces
    // that match raw bytes.
    private static String randomPattern(Random random, boolean byteMode)
    {
        StringBuilder pattern = new StringBuilder();
        int pieces = 1 + random.nextInt(3);
        for (int piece = 0; piece < pieces; piece++) {
            if (byteMode && random.nextInt(3) == 0) {
                pattern.append(BYTE_PIECES[random.nextInt(BYTE_PIECES.length)]);
                continue;
            }
            switch (random.nextInt(9)) {
                case 0 -> pattern.append('[').append(randomLiteral(random, 1 + random.nextInt(3))).append(']');
                case 1 -> pattern.append(switch (random.nextInt(3)) {
                    case 0 -> "\\s";
                    case 1 -> "\\w";
                    default -> "\\d+";
                });
                case 2 -> pattern.append("\\b");
                case 3 -> pattern.append("(?-u:\\w)");
                case 4 -> pattern.append('(').append(randomLiteral(random)).append('|').append(randomLiteral(random)).append(')');
                case 5 -> pattern.append(randomLiteral(random)).append('*');
                case 6 -> pattern.append(random.nextBoolean() ? "(?i:" : "(?-i:").append(randomLiteral(random)).append(')');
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
        for (String piece : List.of("abc", "ABC", "xyz", "XYZ", "\u00C9", "\u00E9")) {
            pieces.add(utf8(piece).getBytes());
        }
        for (int value : new int[] {0xC3, 0x89, 0xFF, 0x80, 0x85}) {
            pieces.add(new byte[] {(byte) value});
        }
        return pieces.toArray(byte[][]::new);
    }

    private static FilteredRustRegexp buildFiltered(RustRegexp.Options options, String... patterns)
    {
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        for (String pattern : patterns) {
            builder.add(utf8(pattern), options);
        }
        return builder.build();
    }

    private static Slice bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return Slices.wrappedBuffer(bytes);
    }

    private static Slice utf8(String value)
    {
        return Slices.utf8Slice(value);
    }
}
