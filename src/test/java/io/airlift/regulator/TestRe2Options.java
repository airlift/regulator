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
}
