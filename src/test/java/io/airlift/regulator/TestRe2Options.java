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

    @Test
    public void testExtendedUnicodeProperties()
    {
        Re2.Options options = Re2.Options.defaults().setExtendedUnicodeProperties(true);

        // Binary properties (including PropList, DerivedCoreProperties, Emoji, and loose aliases)
        assertThat(Re2.compile(utf8("^\\p{White_Space}+$"), options).matches(utf8(" \t\u00A0\u2003"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{whitespace}$"), options).matches(utf8("\u00A0"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Emoji}$"), options).matches(utf8("\uD83D\uDE00"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Hex_Digit}+$"), options).matches(utf8("09afAF"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{ASCII}+$"), options).matches(utf8("abc123"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{ASCII}+$"), options).matches(utf8("caf\u00E9"))).isFalse();
        assertThat(Re2.compile(utf8("^\\p{Assigned}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Cn}$"), options).matches(utf8("\u0378"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{C}$"), options).matches(utf8("\u0378"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Any}$"), options).matches(utf8("\u0378"))).isTrue();

        // Key=Value, Key:Value, Key!=Value, Script_Extensions, Age, and break properties
        assertThat(Re2.compile(utf8("^\\p{Script=Greek}+$"), options).matches(utf8("\u03B1\u03B2"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{sc:greek}+$"), options).matches(utf8("\u03B1\u03B2"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Script_Extensions=Greek}$"), options).matches(utf8("\u0342"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Age=1.1}$"), options).matches(utf8("A"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Age=1.1}$"), options).matches(utf8("\uD83D\uDE00"))).isFalse();
        assertThat(Re2.compile(utf8("^\\p{Grapheme_Cluster_Break=Regional_Indicator}$"), options).matches(utf8("\uD83C\uDDFA"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Word_Break=ALetter}$"), options).matches(utf8("A"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{Sentence_Break=ATerm}$"), options).matches(utf8("."))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{gc!=Nd}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{gc!=Nd}$"), options).matches(utf8("5"))).isFalse();

        // Negation combinations: \P, \p{^...}, and !=
        assertThat(Re2.compile(utf8("^\\p{^White_Space}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^White_Space}$"), options).matches(utf8("\u00A0"))).isFalse();
        assertThat(Re2.compile(utf8("^\\P{White_Space}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\P{^White_Space}$"), options).matches(utf8("\u00A0"))).isTrue();
        assertThat(Re2.compile(utf8("^\\P{gc!=Nd}$"), options).matches(utf8("5"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc!=Nd}$"), options).matches(utf8("5"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc:Nd}$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^\\p{^gc:Nd}$"), options).matches(utf8("5"))).isFalse();

        // Single-letter loose matching and character-class nesting
        assertThat(Re2.compile(utf8("^\\pl$"), options).matches(utf8("a"))).isTrue();
        assertThat(Re2.compile(utf8("^[a\\p{White_Space}]+$"), options).matches(utf8("a\u00A0a"))).isTrue();

        // Case-insensitive matching with extended properties
        assertThat(Re2.compile(utf8("(?i)^\\p{Lowercase_Letter}$"), options).matches(utf8("A"))).isTrue();
        assertThat(Re2.compile(utf8("(?i)^\\p{^Lowercase_Letter}$"), options).matches(utf8("A"))).isFalse();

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

        // Unknown properties and values still fail with BAD_CHAR_RANGE
        for (String invalid : new String[] {"\\p{NotAProperty}", "\\p{Script=NotAScript}", "\\p{Script=Unknown}", "\\p{}", "\\p{^}", "\\p{gc=}"}) {
            assertThatThrownBy(() -> Re2.parse(utf8(invalid), options))
                    .as("extended parse rejects %s", invalid)
                    .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                            assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_CHAR_RANGE));
        }

        // Re2Set honors extended Unicode properties via Re2.Options
        Re2Set.Builder setBuilder = Re2Set.builder(options, Re2Set.MatchMode.FIND);
        setBuilder.add(utf8("\\p{White_Space}"));
        Re2Set set = setBuilder.build();
        assertThat(set.matchingPatternIds(utf8("a\u00A0b"))).containsExactly(0);
    }

    @Test
    public void testAnyByteEscape()
    {
        // Enabled by default in UTF-8 and Latin-1 modes, splitting multi-byte UTF-8 characters
        RegexpMatcher anyByteMatcher = Re2.compile(utf8("\\C")).matcher(utf8("\u00E9"));
        assertThat(anyByteMatcher.find()).isTrue();
        assertThat(anyByteMatcher.start()).isEqualTo(0);
        assertThat(anyByteMatcher.end()).isEqualTo(1);
        assertThat(anyByteMatcher.find()).isTrue();
        assertThat(anyByteMatcher.start()).isEqualTo(1);
        assertThat(anyByteMatcher.end()).isEqualTo(2);
        assertThat(anyByteMatcher.find()).isFalse();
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

        // Re2Set honors setAnyByteEscape(false)
        Re2Set.Builder setBuilder = Re2Set.builder(noAnyByte, Re2Set.MatchMode.FIND);
        assertThatThrownBy(() -> setBuilder.add(utf8("\\C")))
                .isInstanceOfSatisfying(RegexpParseException.class, exception ->
                        assertThat(exception.errorCode()).isEqualTo(RegexpParseErrorCode.BAD_ESCAPE));
    }

    private static Slice utf8(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.UTF_8));
    }
}
