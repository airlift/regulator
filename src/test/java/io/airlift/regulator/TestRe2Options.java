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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Includes tests ported from upstream RE2: re2/testing/re2_test.cc.
public class TestRe2Options
{
    @Test
    public void testDefaultMemoryBudget()
    {
        assertThat(Re2.Options.defaults().maxMemory()).isEqualTo(24L << 20);
    }

    @Test
    public void testMemoryBudgetMustBePositive()
    {
        assertThatThrownBy(() -> Re2.Options.defaults().setMaxMemory(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than zero");
        assertThatThrownBy(() -> Re2.Options.defaults().setMaxMemory(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than zero");
    }

    @Test
    public void testByteFrequencies()
    {
        assertThat(Re2.Options.defaults().byteFrequencies()).isSameAs(ByteFrequencies.uniform());
        assertThatThrownBy(() -> Re2.Options.defaults().setByteFrequencies(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("byteFrequencies is null");
    }

    @Test
    public void testEqualsComparesPatternAndOptions()
    {
        // Each compile that generates bytecode defines its own class, and two compiles of one
        // pattern and options compare equal whichever class each built.
        Re2.Options generate = Re2.Options.defaults().setGenerateBytecode(true);
        Re2 compiled = Re2.compile(utf8("x([^/]+)"), generate);
        Re2 recompiled = Re2.compile(utf8("x([^/]+)"), generate);
        assertThat(recompiled.getClass()).isNotEqualTo(compiled.getClass());
        assertThat(recompiled).isEqualTo(compiled).hasSameHashCodeAs(compiled);

        // A different pattern, or any option that changes the compile, including options that
        // change only performance, makes the patterns unequal.
        assertThat(Re2.compile(utf8("x([^/]+)/"), generate)).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setCaseSensitive(false))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setMaxMemory(16 << 20))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setByteFrequencies(ByteFrequencies.englishText()))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setExtendedUnicodeProperties(true))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setAnyByteEscape(false))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setUtf8EmptyMatchBoundaries(true))).isNotEqualTo(compiled);
        assertThat(Re2.compile(utf8("x([^/]+)"), Re2.Options.defaults().setGenerateBytecode(true).setEmptyMatchAfterMatch(false))).isNotEqualTo(compiled);
    }

    @Test
    public void testSmallMemoryBudgetDoesNotBecomeUnlimited()
    {
        assertThatThrownBy(() -> Re2.compile(utf8("abc"), Re2.Options.defaults().setMaxMemory(1)))
                .isInstanceOf(RegexpCompileMemoryLimitException.class)
                .hasMessage("regular expression compilation exceeded the 1 byte memory limit; the pattern needs a larger memory budget, at least 5 KiB");
    }

    @Test
    public void testNeverNewline()
    {
        String[] regexps = {
                "(.*)",
                "(?s)(abc.*def)",
                "(abc(.|\\n)*def)",
                "(abc[^x]*def)",
                "(abc[^x]*def)",
        };
        String[] texts = {
                "abc\ndef\nghi\n",
                "abc\ndef\n",
                "abc\ndef\n",
                "abc\ndef\n",
                "abczzzdef\ndef\n",
        };
        String[] matches = {
                "abc",
                null,
                null,
                null,
                "abczzzdef",
        };

        Re2.Options options = Re2.Options.defaults()
                .setNeverNewline(true);

        for (int i = 0; i < regexps.length; i++) {
            Re2 re = Re2.compile(utf8(regexps[i]), options);
            if (matches[i] == null) {
                assertThat(re.find(utf8(texts[i]))).isFalse();
            }
            else {
                MatchResult result = re.findResult(utf8(texts[i]));
                assertThat(result).isNotNull();
                assertThat(result.groupUtf8(1)).isEqualTo(matches[i]);
            }
        }
    }

    @Test
    public void testDotNl()
    {
        Re2.Options options = Re2.Options.defaults()
                .setDotMatchesNewline(true);
        assertThat(Re2.compile(utf8("."), options).find(utf8("\n"))).isTrue();
        assertThat(Re2.compile(utf8("(?-s)."), options).find(utf8("\n"))).isFalse();

        options.setNeverNewline(true);
        assertThat(Re2.compile(utf8("."), options).find(utf8("\n"))).isFalse();
    }

    @Test
    public void testNeverCapture()
    {
        Re2 re = Re2.compile(utf8("(r)(e)"), Re2.Options.defaults().setNeverCapture(true));
        assertThat(re.capturingGroupCount()).isEqualTo(0);
    }

    @Test
    public void testBitstateCaptureBug()
    {
        Re2 re = Re2.compile(utf8("(_________$)"), Re2.Options.defaults().setMaxMemory(20000));
        Slice text = utf8("xxxxxxxxxxxxxxxxxxxxxxxxxx_________x");
        assertThat(re.findInto(text, null)).isFalse();
    }

    @Test
    public void testExtendedUnicodePropertiesDisabledByDefault()
    {
        for (String pattern : new String[] {
                "\\p{White_Space}",
                "\\p{Emoji}",
                "\\p{Script=Greek}",
                "\\p{gc:L}",
                "\\p{gc!=Nd}",
                "\\p{ASCII}",
                "\\p{Assigned}",
                "\\p{Cn}",
                "\\p{greek}",
                "\\pl",
        }) {
            assertThatThrownBy(() -> Re2.compile(utf8(pattern)))
                    .as("default compile rejects %s", pattern)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_CHAR_RANGE));
            assertThatThrownBy(() -> Re2.parse(utf8(pattern)))
                    .as("default parse rejects %s", pattern)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_CHAR_RANGE));
        }
    }

    // Every name the default lookup accepts, each general category, major class, and script, and
    // Any, names the same group under the option, except C, which gains the unassigned code points.
    @Test
    public void testExtendedUnicodePropertiesKeepDefaultGroups()
    {
        int parseFlags = Re2.Options.defaults().parseFlags();
        List<String> names = new ArrayList<>(UnicodeDatabase.generalCategories().names());
        names.addAll(UnicodeDatabase.scripts().names());
        names.add("Any");
        UnicodeDatabase.generalCategories().names().stream()
                .map(category -> category.substring(0, 1))
                .distinct()
                .forEach(names::add);
        for (String name : names) {
            Slice pattern = utf8("\\p{" + name + "}");
            Regexp defaultGroup = RegexpParser.parse(pattern, parseFlags).regexp();
            Regexp extendedGroup = RegexpParser.parse(pattern, parseFlags, RegexpParser.EXTENDED_UNICODE_PROPERTIES).regexp();
            if (name.equals("C")) {
                Regexp categoryUnion = RegexpParser.parse(utf8("[\\p{Cc}\\p{Cf}\\p{Co}\\p{Cs}\\p{Cn}]"), parseFlags, RegexpParser.EXTENDED_UNICODE_PROPERTIES).regexp();
                assertThat(extendedGroup).as(name).isEqualTo(categoryUnion);
            }
            else {
                assertThat(extendedGroup).as(name).isEqualTo(defaultGroup);
            }
        }
    }

    // The option promises RustRegexp's property names and sets, so the crate's own property cases
    // are its oracle. RE2 keeps its Cs group, which the crate leaves out because a Rust char cannot
    // hold a surrogate, and the database's Unicode 18.0 data has an Age 17.0 that the crate's
    // Unicode 16.0 tables lack.
    @Test
    public void testExtendedUnicodePropertySyntaxMatchesRustFixtures()
    {
        Re2.Options options = Re2.Options.defaults().setExtendedUnicodeProperties(true);
        int checked = 0;
        for (GoldenJsonl.JsonObject testCase : GoldenJsonl.readObjects("io/airlift/regulator/rust-regex-syntax.jsonl")) {
            String id = testCase.getString("id");
            if (!id.startsWith("property_")) {
                continue;
            }
            checked++;
            Slice pattern = Slices.wrappedBuffer(HexFormat.of().parseHex(testCase.getString("patternHex")));
            if (testCase.getBoolean("ok") || id.equals("property_general_category_surrogate") || id.equals("property_age_future")) {
                assertThat(Re2.parse(pattern, options)).as("parse: %s", id).isNotNull();
                assertThat(Re2.compile(pattern, options)).as("compile: %s", id).isNotNull();
            }
            else {
                assertThatThrownBy(() -> Re2.parse(pattern, options))
                        .as("parse: %s", id)
                        .isInstanceOf(RegexpParseException.class);
                assertThatThrownBy(() -> Re2.compile(pattern, options))
                        .as("compile: %s", id)
                        .isInstanceOf(RegexpParseException.class);
            }
        }
        assertThat(checked).isGreaterThan(100);
    }

    @Test
    public void testExtendedUnicodePropertyMatchesUseRustFixtureSpans()
    {
        Re2.Options options = Re2.Options.defaults().setExtendedUnicodeProperties(true);
        int checked = 0;
        for (GoldenJsonl.JsonObject testCase : GoldenJsonl.readObjects("io/airlift/regulator/rust-regex-match.jsonl")) {
            String id = testCase.getString("id");
            if (!id.startsWith("basic_property_") && !id.startsWith("fold_property_")) {
                continue;
            }
            checked++;
            Slice pattern = Slices.wrappedBuffer(HexFormat.of().parseHex(testCase.getString("patternHex")));
            Slice input = Slices.wrappedBuffer(HexFormat.of().parseHex(testCase.getString("textHex")));
            Re2 compiled = Re2.compile(pattern, options);
            MatchResult result = compiled.findResult(input);
            assertThat(result).as(id).isNotNull();
            assertThat(result.start() + ":" + result.end()).as("first match: %s", id).isEqualTo(testCase.getString("captures"));
            assertThat(forEachMatchSpans(compiled, input)).as("all matches: %s", id).isEqualTo(List.of(testCase.getString("matches").split(";")));
            assertThat(compiled.count(input)).as("count: %s", id).isEqualTo(Long.parseLong(testCase.getString("matchCount")));
        }
        assertThat(checked).isEqualTo(6);
    }

    @Test
    public void testExtendedUnicodePropertiesMatchRustRegexp()
    {
        Re2.Options options = Re2.Options.defaults().setExtendedUnicodeProperties(true);
        int[] codePoints = {
                0x00, 0x0A, 0x20, '.', '5', 'A', 'a', 0xA0, 0xAD, 0xE9, 0x0295, 0x0300, 0x0342, 0x0378, 0x03B1, 0x0600,
                0x200D, 0x2003, 0x2028, 0x4E00, 0xE000, 0xFE0F, 0x10D4A, 0x1171E, 0x1D7CE, 0x1F1FA, 0x1F600, 0x10FFFF,
        };
        List<String> names = new ArrayList<>(RustUnicodePropertyTables.PROPERTY_NAMES.keySet());
        names.addAll(RustUnicodePropertyTables.GENERAL_CATEGORY.keySet());
        names.addAll(RustUnicodePropertyTables.SCRIPT.keySet());
        RustUnicodePropertyTables.PROPERTY_VALUES.forEach((property, values) -> values.keySet().forEach(value -> {
            names.add(property + "=" + value);
            names.add(property + "!=" + value);
            names.add(property + ":" + value);
        }));
        List<String> differences = new ArrayList<>();
        for (String name : names) {
            Slice pattern = utf8("^\\p{" + name + "}$");
            Re2 re2 = compileOrNull(() -> Re2.compile(pattern, options));
            RustRegexp rust = compileOrNull(() -> RustRegexp.compile(pattern));
            if ((re2 == null) != (rust == null)) {
                differences.add(name + (re2 == null ? " rejected" : " accepted"));
                continue;
            }
            if (rust == null) {
                continue;
            }
            for (int codePoint : codePoints) {
                Slice text = utf8(Character.toString(codePoint));
                if (re2.matches(text) != rust.matches(text)) {
                    differences.add(name + " U+" + Integer.toHexString(codePoint));
                }
            }
        }
        assertThat(differences).containsExactlyInAnyOrder("cs accepted", "surrogate accepted");
    }

    @Test
    public void testExtendedUnicodeProperties()
    {
        Re2.Options options = Re2.Options.defaults().setExtendedUnicodeProperties(true);

        // RE2's negations combine with the crate's: \P, \p{^...}, and !=
        assertThat(Re2.compile(utf8("^\\p{^White_Space}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^White_Space}$"), options).matches(utf8("\u00A0"))).isFalse();
        assertThat(Re2.compile(utf8("^\\P{White_Space}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\P{^White_Space}$"), options).matches(utf8("\u00A0"))).isTrue();
        assertThat(Re2.compile(utf8("^\\P{gc!=Nd}$"), options).matches(utf8("5"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc!=Nd}$"), options).matches(utf8("5"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc:Nd}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc:Nd}$"), options).matches(utf8("5"))).isFalse();

        // Single-letter loose matching and a property inside a character class
        assertThat(Re2.compile(utf8("^\\pl$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^[a\\p{White_Space}]+$"), options).matches(utf8("a\u00A0a"))).isTrue();

        // Preserves RE2's \p{Cs} surrogate category
        Slice encodedSurrogate = Slices.wrappedBuffer(new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80});
        for (String surrogatePattern : new String[] {"\\p{Cs}", "\\p{Surrogate}", "\\p{gc=Cs}"}) {
            assertThat(Re2.parse(utf8(surrogatePattern), options).capturingGroupCount()).isEqualTo(0);
            Re2 compiled = Re2.compile(utf8(surrogatePattern), options);
            assertThat(compiled.matches(encodedSurrogate)).as(surrogatePattern).isTrue();
            assertThat(compiled.find(utf8("abc"))).as(surrogatePattern).isFalse();
        }

        // Latin-1 clips extended properties to 0x00..0xFF
        Re2.Options latin1Extended = Re2.Options.latin1().setExtendedUnicodeProperties(true);
        assertThat(Re2.compile(utf8("^\\p{White_Space}$"), latin1Extended).matches(Slices.wrappedBuffer(new byte[] {(byte) 0xA0}))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{White_Space}$"), latin1Extended).matches(utf8("a"))).isFalse();

        // POSIX syntax still rejects \p escapes even when extended properties are enabled
        Re2.Options posixExtended = Re2.Options.posix().setExtendedUnicodeProperties(true);
        assertThatThrownBy(() -> Re2.parse(utf8("\\p{White_Space}"), posixExtended))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));

        // Empty names still fail with BAD_CHAR_RANGE
        for (String invalid : new String[] {"\\p{}", "\\p{^}", "\\p{gc=}"}) {
            assertThatThrownBy(() -> Re2.parse(utf8(invalid), options))
                    .as("extended parse rejects %s", invalid)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_CHAR_RANGE));
        }
    }

    @Test
    public void testAnyByteEscape()
    {
        // Enabled by default in UTF-8 and Latin-1 modes, splitting multi-byte UTF-8 characters
        assertThat(matcherSpans(Re2.compile(utf8("\\C")).matcher(utf8("\u00E9")))).containsExactly("0:1", "1:2");
        assertThat(Re2.compile(utf8("\\C"), Re2.Options.latin1()).find(utf8("a"))).isTrue();

        // Disabled rejects \C in both UTF-8 and Latin-1 modes (parse and compile)
        for (Re2.Options options : new Re2.Options[] {
                Re2.Options.defaults().setAnyByteEscape(false),
                Re2.Options.latin1().setAnyByteEscape(false),
        }) {
            assertThatThrownBy(() -> Re2.compile(utf8("a\\Cb"), options))
                    .isInstanceOfSatisfying(RegexpParseException.class, exception -> {
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE);
                        assertThat(exception.byteOffset()).isEqualTo(3);
                        assertThat(exception.invalidPatternSegment().toStringUtf8()).isEqualTo("\\C");
                    });
            assertThatThrownBy(() -> Re2.parse(utf8("\\C"), options))
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));
        }

        // Literal quoting and literal mode still match literal \C
        Re2.Options noAnyByte = Re2.Options.defaults().setAnyByteEscape(false);
        assertThat(Re2.compile(utf8("\\Q\\C\\E"), noAnyByte).matches(utf8("\\C"))).isTrue();
        assertThat(Re2.compile(utf8("\\C"), Re2.Options.defaults().setLiteral(true).setAnyByteEscape(false)).matches(utf8("\\C"))).isTrue();

        // POSIX syntax still rejects \C regardless of setAnyByteEscape(true)
        assertThatThrownBy(() -> Re2.parse(utf8("\\C"), Re2.Options.posix()))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));
        assertThatThrownBy(() -> Re2.parse(utf8("\\C"), Re2.Options.posix().setAnyByteEscape(true)))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));

        // Re2Set and FilteredRe2 honor setAnyByteEscape(false)
        Re2Set.Builder setBuilder = Re2Set.builder(noAnyByte, Re2Set.MatchMode.FIND);
        assertThatThrownBy(() -> setBuilder.add(utf8("\\C")))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));
        assertThatThrownBy(() -> FilteredRe2.builder().add(utf8("\\C"), noAnyByte))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));
    }

    @Test
    public void testUtf8EmptyMatchBoundaries()
    {
        Slice aAcuteA = utf8("a\u00E9a");
        Slice aEuroA = utf8("a\u20ACa");
        Slice aEmojiA = utf8("a\uD83D\uDE00a");

        // Disabled by default: \B matches inside multi-byte UTF-8 characters
        Re2 defaultNoBoundary = Re2.compile(utf8("\\B"));
        assertThat(defaultNoBoundary.find(aAcuteA)).isTrue();
        assertThat(defaultNoBoundary.count(aAcuteA)).isEqualTo(1);

        // No match when the only \B positions are inside multi-byte UTF-8 characters
        Re2 noBoundary = Re2.compile(utf8("\\B"), Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true));
        for (Slice input : new Slice[] {aAcuteA, aEuroA, aEmojiA}) {
            assertThat(noBoundary.find(input)).isFalse();
            assertThat(noBoundary.find(input, 0, input.length())).isFalse();
            assertThat(noBoundary.findResult(input)).isNull();
            int[] groups = new int[] {99, 99};
            assertThat(noBoundary.findInto(input, groups)).isFalse();
            assertThat(groups).containsExactly(-1, -1);
            assertThat(noBoundary.count(input)).isEqualTo(0);
            assertThat(noBoundary.replaceFirst(input, utf8("-"))).isEqualTo(input);
            Re2.ReplaceAllResult replaced = noBoundary.replaceAll(input, utf8("-"));
            assertThat(replaced.replacementCount()).isEqualTo(0);
            assertThat(replaced.result()).isEqualTo(input);
            assertThat(noBoundary.extract(input, utf8("\\0"))).isNull();
        }

        // findInto still takes no capture array, and still rejects one without room for group 0
        assertThat(noBoundary.findInto(aAcuteA, null)).isFalse();
        assertThatThrownBy(() -> noBoundary.findInto(aAcuteA, new int[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("group 0");

        // Options snapshot isolation
        Re2.Options mutable = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Re2 snapshotted = Re2.compile(utf8("\\B"), mutable);
        mutable.setUtf8EmptyMatchBoundaries(false);
        assertThat(snapshotted.find(aAcuteA)).isFalse();
    }

    @Test
    public void testUtf8EmptyMatchBoundariesKeepOtherMatches()
    {
        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Slice acute = utf8("\u00E9");

        // Valid character-boundary \B positions next to non-ASCII characters still match
        Re2 noBoundary = Re2.compile(utf8("\\B"), options);
        assertThat(noBoundary.find(acute)).isTrue();
        assertThat(noBoundary.count(acute)).isEqualTo(2);
        Re2.ReplaceAllResult replacedAcute = noBoundary.replaceAll(acute, utf8("-"));
        assertThat(replacedAcute.replacementCount()).isEqualTo(2);
        assertThat(replacedAcute.result().toStringUtf8()).isEqualTo("-\u00E9-");

        // A non-empty match stays, even one that starts inside a character
        MatchResult anyByte = Re2.compile(utf8("\\C|\\B"), options).findResult(acute, 1, 2);
        assertThat(anyByte).isNotNull();
        assertThat(anyByte.start() + ":" + anyByte.end()).isEqualTo("1:2");

        // \B fails inside é, so the search goes on to the later x
        Slice aAcuteX = utf8("a\u00E9x");
        Re2 alt = Re2.compile(utf8("\\B|(x)"), options);
        assertThat(alt.find(aAcuteX)).isTrue();
        MatchResult altResult = alt.findResult(aAcuteX);
        assertThat(altResult).isNotNull();
        assertThat(altResult.start()).isEqualTo(3);
        assertThat(altResult.end()).isEqualTo(4);
        assertThat(altResult.groupUtf8(1)).isEqualTo("x");
        assertThat(alt.extract(aAcuteX, utf8("\\1"))).isEqualTo(utf8("x"));
        assertThat(alt.replaceFirst(aAcuteX, utf8("-")).toStringUtf8()).isEqualTo("a\u00E9-");

        Slice aAcuteA = utf8("a\u00E9a");
        Re2 aOrNoBoundary = Re2.compile(utf8("a|\\B"), options);
        Re2.ReplaceAllResult replacedAlt = aOrNoBoundary.replaceAll(aAcuteA, utf8("-"));
        assertThat(replacedAlt.replacementCount()).isEqualTo(2);
        assertThat(replacedAlt.result().toStringUtf8()).isEqualTo("-\u00E9-");
        assertThat(aOrNoBoundary.count(aAcuteA)).isEqualTo(2);
    }

    @Test
    public void testUtf8EmptyMatchBoundariesRuleForNonWordBoundaryOnly()
    {
        // \B is the one assertion that holds inside a character while failing at the boundaries
        // around it, so only a program with \B keeps its empty matches on character boundaries.
        // The others hold inside a character only where they also hold at the boundary after it,
        // where the search that skipped the split finds its next match. BitState does not apply
        // the rule, so a program with it cannot run BitState, and the NFA checks each position
        // for the rule only in a program with it.
        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Slice text = utf8("a\u2603\n\u2603b");
        List<BoundaryRuleCase> cases = List.of(
                new BoundaryRuleCase("\\B|.+z", true, List.of("4:4", "5:5")),
                new BoundaryRuleCase("\\b|.+z", false, List.of("0:0", "1:1", "8:8", "9:9")),
                new BoundaryRuleCase("^|.+z", false, List.of("0:0")),
                new BoundaryRuleCase("$|.+z", false, List.of("9:9")),
                new BoundaryRuleCase("(?m)^|.+z", false, List.of("0:0", "5:5")),
                new BoundaryRuleCase("(?m)$|.+z", false, List.of("4:4", "9:9")),
                new BoundaryRuleCase("\\A|.+z", false, List.of("0:0")),
                new BoundaryRuleCase("\\z|.+z", false, List.of("9:9")),
                new BoundaryRuleCase("|.+z", false, List.of("0:0", "1:1", "4:4", "5:5", "8:8", "9:9")),
                new BoundaryRuleCase("x*|.+z", false, List.of("0:0", "1:1", "4:4", "5:5", "8:8", "9:9")));
        for (BoundaryRuleCase testCase : cases) {
            Re2 pattern = Re2.compile(utf8(testCase.pattern()), options);
            Prog program = pattern.forwardProgramForDiagnostics();
            assertThat(program.emptyAssertionsStayOnCharacterBoundaries()).as(testCase.pattern()).isEqualTo(testCase.ruled());
            assertThat(program.canBitState()).as(testCase.pattern()).isEqualTo(!testCase.ruled());
            assertThat(Nfa.refusesEmptyFlags(program, false)).as(testCase.pattern()).isEqualTo(testCase.ruled());
            assertThat(forEachMatchSpans(pattern, text)).as(testCase.pattern()).isEqualTo(testCase.spans());
        }
        // The DFA ends no match of \B|.+z inside ☃, so no search skips one and rescans what .+z
        // reads.
        Prog noBoundaryOrZ = Re2.compile(utf8("\\B|.+z"), options).forwardProgramForDiagnostics();
        assertThat(Dfa.search(noBoundaryOrZ, utf8("a\u2603"), false, Prog.MatchKind.FIRST_MATCH, true)).isEqualTo(4);
        // Without the option, the same program runs BitState, and the NFA checks each position
        // only in a search with a CR before the context.
        Prog unruled = Re2.compile(utf8("\\B|.+z")).forwardProgramForDiagnostics();
        assertThat(unruled.canBitState()).isTrue();
        assertThat(Nfa.refusesEmptyFlags(unruled, true)).isTrue();

        // With \C, the filter alone skips the split, so the empty match still shadows \C there
        RegexpMatcher anyByte = Re2.compile(utf8("\\B|\\C"), options).matcher(utf8("\u00E9"));
        assertThat(anyByte.find(1)).isTrue();
        assertThat(anyByte.start() + ":" + anyByte.end()).isEqualTo("2:2");
    }

    @Test
    public void testUtf8EmptyMatchBoundariesKeepOnePassTables()
    {
        // OnePass checks the rule against the byte in the text, not a byte class, so a program
        // with the rule has tables the size of the same program's without it, and the least
        // budget that makes the program without it one-pass makes the program with it one-pass
        String expression = "a\\B([a-z]{100})";
        Re2 unruled = TestingPatternShapes.compileAtSmallestBudget(
                maxMemory -> Re2.compile(utf8(expression), Re2.Options.defaults().setMaxMemory(maxMemory)),
                pattern -> pattern.forwardProgramForDiagnostics().isOnePass());
        Prog ruled = Re2.compile(utf8(expression), Re2.Options.defaults().setMaxMemory(unruled.maxMemoryBytes()).setUtf8EmptyMatchBoundaries(true)).forwardProgramForDiagnostics();
        assertThat(ruled.emptyAssertionsStayOnCharacterBoundaries()).isTrue();
        assertThat(ruled.bytemapRange()).isEqualTo(unruled.forwardProgramForDiagnostics().bytemapRange() + 1);
        assertThat(ruled.isOnePass()).isTrue();
        assertThat(ruled.onePassMemory()).isEqualTo(unruled.forwardProgramForDiagnostics().onePassMemory());

        // A capture search past upstream's capture-bit capacity runs its own loop over those
        // classes, and applies the rule: the final \B fails before a stray continuation byte
        Re2 groups = Re2.compile(utf8("(\\B)()()()()()\u00E9\\B"), Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true));
        Prog groupsProgram = groups.forwardProgramForDiagnostics();
        assertThat(groupsProgram.isOnePass()).isTrue();
        int[] slots = new int[14];
        assertThat(groups.lookingAtInto(utf8("\u00E9"), slots)).isTrue();
        assertThat(slots).containsExactly(0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        Slice acuteThenContinuation = Slices.wrappedBuffer((byte) 0xC3, (byte) 0xA9, (byte) 0x80);
        assertThat(OnePass.search(groupsProgram, acuteThenContinuation, 0, 2, true, Prog.MatchKind.FULL_MATCH, new int[14])).isFalse();
        assertThat(groups.matchesInto(acuteThenContinuation, 0, 2, new int[14])).isFalse();
    }

    @Test
    public void testUtf8EmptyMatchBoundariesFailedFindKeepsRetryPosition()
    {
        // A failed find keeps the retry position of the last match it returned, not of an empty
        // match it skipped, so once the caller edits the input, the next find searches it all.
        // Editing the input under the matcher exposes that position. The \C keeps \B off the
        // rule, so the find selects the empty match inside é and skips it.
        Slice editable = utf8("a\u00E9a");
        RegexpMatcher retrying = Re2.compile(utf8("\\B|(x\\C)"), Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true)).matcher(editable);
        assertThat(retrying.find()).isFalse();
        editable.setByte(0, 'x');
        assertThat(retrying.find()).isTrue();
        assertThat(retrying.start() + ":" + retrying.end()).isEqualTo("0:2");
    }

    @Test
    public void testUtf8EmptyMatchBoundariesInRanges()
    {
        Re2 noBoundary = Re2.compile(utf8("\\B"), Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true));
        Slice aAcuteA = utf8("a\u00E9a");

        // Ranged searches reject mid-character empty matches, including at the range's start and end
        assertThat(noBoundary.find(aAcuteA, 0, 2)).isFalse();
        assertThat(noBoundary.lookingAt(aAcuteA, 2, 4)).isFalse();
        assertThat(noBoundary.matches(aAcuteA, 2, 2)).isFalse();
        int[] anchoredGroups = new int[] {99, 99};
        assertThat(noBoundary.lookingAtInto(aAcuteA, 2, 4, anchoredGroups)).isFalse();
        assertThat(anchoredGroups).containsExactly(-1, -1);
        anchoredGroups = new int[] {99, 99};
        assertThat(noBoundary.matchesInto(aAcuteA, 2, 2, anchoredGroups)).isFalse();
        assertThat(anchoredGroups).containsExactly(-1, -1);
        assertThat(noBoundary.lookingAtResult(aAcuteA, 2, 4)).isNull();
        assertThat(noBoundary.matchesResult(aAcuteA, 2, 2)).isNull();
    }

    @Test
    public void testUtf8EmptyMatchBoundariesContext()
    {
        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Re2 empty = Re2.compile(utf8(""), options);
        Re2 noBoundary = Re2.compile(utf8("\\B"), options);
        Slice aAcuteA = utf8("a\u00E9a");
        Slice acute = utf8("\u00E9");

        // Matcher region uses its own logical bounds, while one-shot range retains whole-Slice context
        assertThat(empty.matches(acute, 1, 1)).isFalse();
        assertThat(empty.matcher(acute).reset(acute, 1, 1).matches()).isTrue();
        assertThat(noBoundary.matcher(aAcuteA).reset(aAcuteA, 0, 4).find()).isFalse();
        assertThat(matcherSpans(empty.matcher(acute).reset(acute, 0, 1))).containsExactly("0:0", "1:1");
        assertThat(matcherSpans(empty.matcher(acute).reset(acute, 1, 2))).containsExactly("1:1", "2:2");
        assertThat(matcherSpans(empty.matcher(acute).reset(acute, 1, 1))).containsExactly("1:1");
        MatchResult rangeResult = empty.findResult(acute, 1, 2);
        assertThat(rangeResult).isNotNull();
        assertThat(rangeResult.start() + ":" + rangeResult.end()).isEqualTo("2:2");

        // Non-zero byteArrayOffset() Slice
        Slice padded = utf8("xxa\u00E9ayy").slice(2, aAcuteA.length());
        assertThat(noBoundary.find(padded)).isFalse();
        assertThat(noBoundary.count(padded)).isEqualTo(0);
    }

    @Test
    public void testUtf8EmptyMatchBoundariesOnMalformedUtf8()
    {
        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Re2 empty = Re2.compile(utf8(""), options);

        // Malformed UTF-8: stray continuations, truncated prefixes, and encoded surrogates
        Slice loneContinuation = Slices.wrappedBuffer(new byte[] {(byte) 0x80});
        assertThat(empty.lookingAt(loneContinuation)).isTrue();
        assertThat(empty.lookingAt(loneContinuation, 0, 1)).isTrue();
        Slice asciiThenContinuation = Slices.wrappedBuffer(new byte[] {'a', (byte) 0x80});
        assertThat(Re2.compile(utf8("\\b"), options).count(asciiThenContinuation)).isEqualTo(2);
        Slice truncatedPrefix = Slices.wrappedBuffer(new byte[] {(byte) 0xE2, (byte) 0x82});
        assertThat(empty.matches(truncatedPrefix, 1, 1)).isTrue();
        Slice acuteThenContinuation = Slices.wrappedBuffer(new byte[] {(byte) 0xC3, (byte) 0xA9, (byte) 0x80});
        assertThat(empty.matches(acuteThenContinuation, 1, 1)).isFalse();
        assertThat(empty.matches(acuteThenContinuation, 2, 2)).isTrue();
        Slice fourContinuations = Slices.wrappedBuffer(new byte[] {(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80});
        assertThat(empty.matches(fourContinuations, 3, 3)).isTrue();
        Slice encodedSurrogate = Slices.wrappedBuffer(new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80});
        assertThat(empty.matches(encodedSurrogate, 1, 1)).isTrue();

        // \B holds before a continuation byte only at the edge of the text, even before one that
        // continues no character, so neither an empty match nor the end of a match lands there
        Slice asciiThenTwoContinuations = Slices.wrappedBuffer(new byte[] {'a', (byte) 0x80, (byte) 0x80});
        assertThat(forEachMatchSpans(Re2.compile(utf8("\\B"), options), asciiThenTwoContinuations)).containsExactly("3:3");
        assertThat(Re2.compile(utf8("\u00E9\\B"), options).find(acuteThenContinuation)).isFalse();
        // At the edges of the text \B still holds before a stray continuation byte, and the
        // filter takes the text's start as a character boundary
        assertThat(forEachMatchSpans(Re2.compile(utf8("\\B"), options), loneContinuation)).containsExactly("0:0", "1:1");
    }

    @Test
    public void testUtf8EmptyMatchBoundariesIgnoredInLatin1()
    {
        Slice aAcuteA = utf8("a\u00E9a");
        Re2 latin1NoBoundary = Re2.compile(utf8("\\B"), Re2.Options.latin1().setUtf8EmptyMatchBoundaries(true));
        assertThat(latin1NoBoundary.find(aAcuteA)).isTrue();
        assertThat(latin1NoBoundary.count(aAcuteA)).isEqualTo(1);
    }

    @Test
    public void testUtf8EmptyMatchBoundariesInFilteredRe2()
    {
        // FilteredRe2 verifies candidates through Re2.find and Re2.findResult
        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Slice aAcuteA = utf8("a\u00E9a");
        FilteredRe2.Builder filtered = FilteredRe2.builder();
        filtered.add(utf8("\\B"), options);
        filtered.add(utf8("hello"), options);
        FilteredRe2 compiledFiltered = filtered.build();
        assertThat(compiledFiltered.matchingPatternIds(aAcuteA)).isEmpty();
        assertThat(compiledFiltered.firstMatchResult(aAcuteA)).isNull();
        assertThat(compiledFiltered.matchingPatternIds(utf8("hello"))).containsExactlyInAnyOrder(0, 1);
    }

    @Test
    public void testEmptyMatchAfterMatch()
    {
        // Default RE2 returns trailing empty match after non-empty match
        Re2 defaultAStar = Re2.compile(utf8("a*"));
        assertThat(defaultAStar.count(utf8("a"))).isEqualTo(2);
        assertThat(defaultAStar.count(utf8("ab"))).isEqualTo(3);

        // Disabled skips empty match ending where previous match ended (UTF-8 and Latin-1)
        for (Re2.Options options : new Re2.Options[] {
                Re2.Options.defaults().setEmptyMatchAfterMatch(false),
                Re2.Options.latin1().setEmptyMatchAfterMatch(false),
        }) {
            Re2 aStar = Re2.compile(utf8("a*"), options);
            assertThat(aStar.count(utf8("a"))).isEqualTo(1);
            assertThat(aStar.count(utf8("ab"))).isEqualTo(2);
            assertThat(forEachMatchSpans(aStar, utf8("ab"))).containsExactly("0:1", "2:2");

            // lookingAt followed by find skips trailing empty match, while find(1) starts fresh
            RegexpMatcher matcher = aStar.matcher(utf8("a"));
            assertThat(matcher.lookingAt()).isTrue();
            assertThat(matcher.start()).isEqualTo(0);
            assertThat(matcher.end()).isEqualTo(1);
            assertThat(matcher.find()).isFalse();
            assertThat(matcher.find(1)).isTrue();
            assertThat(matcher.start()).isEqualTo(1);
            assertThat(matcher.end()).isEqualTo(1);

            // Empty pattern still matches before and after every character
            Re2 empty = Re2.compile(utf8(""), options);
            assertThat(empty.count(utf8(""))).isEqualTo(1);
            assertThat(empty.count(utf8("ab"))).isEqualTo(3);

            // Repeated failed finds after a start-anchored empty match stay failed
            RegexpMatcher anchorMatcher = Re2.compile(utf8("^"), options).matcher(utf8("ab"));
            assertThat(anchorMatcher.find()).isTrue();
            assertThat(anchorMatcher.find()).isFalse();
            assertThat(anchorMatcher.find()).isFalse();
        }

        // Options snapshot isolation
        Re2.Options mutable = Re2.Options.defaults().setEmptyMatchAfterMatch(false);
        Re2 snapshotted = Re2.compile(utf8("a*"), mutable);
        mutable.setEmptyMatchAfterMatch(true);
        assertThat(snapshotted.count(utf8("a"))).isEqualTo(1);
    }

    @Test
    public void testEmptyMatchAfterMatchAdvancement()
    {
        Re2.Options combined = Re2.Options.defaults()
                .setUtf8EmptyMatchBoundaries(true)
                .setEmptyMatchAfterMatch(false);

        // With both options, the empty match where a match ended is skipped, and the search
        // advances a whole code point past it
        assertThat(forEachMatchSpans(Re2.compile(utf8("a*"), combined), utf8("a\u00E9"))).containsExactly("0:1", "3:3");

        // Skipping the empty match after a match keeps each API's advancement on malformed UTF-8,
        // with or without the boundary filter: past a truncated sequence the matcher steps to the
        // next character, and replaceAll steps one byte
        Slice truncated = Slices.wrappedBuffer(new byte[] {'a', (byte) 0xE2, (byte) 0x82, 'b'});
        for (Re2.Options options : new Re2.Options[] {Re2.Options.defaults().setEmptyMatchAfterMatch(false), combined}) {
            Re2 aStar = Re2.compile(utf8("a*"), options);
            assertThat(matcherSpans(aStar.matcher(truncated))).containsExactly("0:1", "3:3", "4:4");
            assertThat(aStar.count(truncated)).isEqualTo(3);
            assertThat(aStar.replaceAll(truncated, utf8("-")).replacementCount()).isEqualTo(4);
        }
        Re2 latin1AStar = Re2.compile(utf8("a*"), Re2.Options.latin1().setEmptyMatchAfterMatch(false));
        assertThat(matcherSpans(latin1AStar.matcher(truncated))).containsExactly("0:1", "2:2", "3:3", "4:4");
    }

    @Test
    public void testEmptyMatchOptionsKeepClassOfPatternsThatCannotMatchEmpty()
    {
        Re2.Options combined = Re2.Options.defaults()
                .setUtf8EmptyMatchBoundaries(true)
                .setEmptyMatchAfterMatch(false);

        // Non-nullable patterns keep specialized count and bytecode generation
        Re2.Options generatedOptions = combined.copy().setGenerateBytecode(true);
        Re2 exactLiteral = Re2.compile(utf8("a"), generatedOptions);
        assertThat(exactLiteral).isInstanceOf(Re2.ExactLiteralRe2.class);
        assertThat(exactLiteral.count(utf8("ababa"))).isEqualTo(3);
        Re2 generated = Re2.compile(utf8("x([^/]+)"), generatedOptions);
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        assertThat(generated.count(utf8("x1/x2/x3"))).isEqualTo(3);

        // Only a pattern that can match empty compiles to the class that filters empty matches;
        // every other pattern keeps the class it has without these options
        assertThat(Re2.compile(utf8("a*"), combined)).isInstanceOf(Re2.EmptyMatchFilterRe2.class);
        for (String pattern : new String[] {"(a+)b", "\\w+@\\w+", "a\\B"}) {
            assertThat(Re2.compile(utf8(pattern), combined).getClass()).as(pattern).isEqualTo(Re2.compile(utf8(pattern)).getClass());
        }
    }

    private static <T> T compileOrNull(Supplier<T> compile)
    {
        try {
            return compile.get();
        }
        catch (RegexpParseException e) {
            return null;
        }
    }

    private static List<String> forEachMatchSpans(Re2 pattern, Slice input)
    {
        List<String> spans = new ArrayList<>();
        pattern.forEachMatch(input, (start, end) -> {
            spans.add(start + ":" + end);
            return true;
        });
        return spans;
    }

    private static List<String> matcherSpans(RegexpMatcher matcher)
    {
        List<String> spans = new ArrayList<>();
        while (matcher.find()) {
            spans.add(matcher.start() + ":" + matcher.end());
        }
        return spans;
    }

    private static Slice utf8(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.UTF_8));
    }

    private record BoundaryRuleCase(String pattern, boolean ruled, List<String> spans) {}
}
