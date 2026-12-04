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
import java.util.List;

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

    @Test
    public void testUtf8EmptyMatchBoundaries()
    {
        Slice aAcuteA = utf8("a\u00E9a");
        Slice aEmojiA = utf8("a\uD83D\uDE00a");
        Slice aAcuteX = utf8("a\u00E9x");
        Slice acute = utf8("\u00E9");

        // Disabled by default: \B matches inside multi-byte UTF-8 characters
        Re2 defaultNoBoundary = Re2.compile(utf8("\\B"));
        assertThat(defaultNoBoundary.find(aAcuteA)).isTrue();
        assertThat(defaultNoBoundary.count(aAcuteA)).isEqualTo(1);

        Re2.Options options = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Re2 noBoundary = Re2.compile(utf8("\\B"), options);

        // No match when the only \B positions are inside multi-byte UTF-8 characters
        for (Slice input : new Slice[] {aAcuteA, aEmojiA}) {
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

            // Repeated failed finds preserve retryStart and stay false
            RegexpMatcher matcher = noBoundary.matcher(input);
            assertThat(matcher.find()).isFalse();
            assertThat(matcher.find()).isFalse();
            assertThat(matcher.find(2)).isFalse();
        }

        // Valid character-boundary \B positions next to non-ASCII characters still match
        assertThat(noBoundary.find(acute)).isTrue();
        assertThat(noBoundary.count(acute)).isEqualTo(2);
        Re2.ReplaceAllResult replacedAcute = noBoundary.replaceAll(acute, utf8("-"));
        assertThat(replacedAcute.replacementCount()).isEqualTo(2);
        assertThat(replacedAcute.result().toStringUtf8()).isEqualTo("-\u00E9-");

        // Skipping a mid-character empty match continues searching and finds later matches
        Re2 alt = Re2.compile(utf8("\\B|(x)"), options);
        assertThat(alt.find(aAcuteX)).isTrue();
        MatchResult altResult = alt.findResult(aAcuteX);
        assertThat(altResult).isNotNull();
        assertThat(altResult.start()).isEqualTo(3);
        assertThat(altResult.end()).isEqualTo(4);
        assertThat(altResult.groupUtf8(1)).isEqualTo("x");
        assertThat(alt.extract(aAcuteX, utf8("\\1"))).isEqualTo(utf8("x"));
        assertThat(alt.replaceFirst(aAcuteX, utf8("-")).toStringUtf8()).isEqualTo("a\u00E9-");

        Re2 aOrNoBoundary = Re2.compile(utf8("a|\\B"), options);
        Re2.ReplaceAllResult replacedAlt = aOrNoBoundary.replaceAll(aAcuteA, utf8("-"));
        assertThat(replacedAlt.replacementCount()).isEqualTo(2);
        assertThat(replacedAlt.result().toStringUtf8()).isEqualTo("-\u00E9-");
        assertThat(aOrNoBoundary.count(aAcuteA)).isEqualTo(2);

        // Subrange searches reject mid-character empty matches (including at subrange start/end)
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
        assertThat(noBoundary.findInto(aAcuteA, null)).isFalse();
        assertThatThrownBy(() -> noBoundary.findInto(aAcuteA, new int[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("group 0");

        // Matcher region uses its own logical bounds, while one-shot range retains whole-Slice context
        Re2 empty = Re2.compile(utf8(""), options);
        assertThat(empty.matches(acute, 1, 1)).isFalse();
        assertThat(empty.matcher(acute).reset(acute, 1, 1).matches()).isTrue();
        assertThat(noBoundary.matcher(aAcuteA).reset(aAcuteA, 0, 4).find()).isFalse();

        // Non-zero byteArrayOffset() Slice
        Slice padded = utf8("xxa\u00E9ayy").slice(2, aAcuteA.length());
        assertThat(noBoundary.find(padded)).isFalse();
        assertThat(noBoundary.count(padded)).isEqualTo(0);

        // Malformed UTF-8: stray continuations, truncated prefixes, and encoded surrogates
        Slice loneContinuation = Slices.wrappedBuffer(new byte[] {(byte) 0x80});
        assertThat(empty.find(loneContinuation)).isTrue();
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

        // Latin-1 mode is unaffected
        Re2 latin1NoBoundary = Re2.compile(utf8("\\B"), Re2.Options.latin1().setUtf8EmptyMatchBoundaries(true));
        assertThat(latin1NoBoundary.find(aAcuteA)).isTrue();
        assertThat(latin1NoBoundary.count(aAcuteA)).isEqualTo(1);

        // Re2Set rejects FIND mode with utf8EmptyMatchBoundaries in UTF-8, allows LOOKING_AT/FULL/Latin-1
        assertThatThrownBy(() -> Re2Set.builder(options, Re2Set.MatchMode.FIND))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utf8EmptyMatchBoundaries");
        Re2Set.Builder lookingAtSet = Re2Set.builder(options, Re2Set.MatchMode.LOOKING_AT);
        lookingAtSet.add(utf8("\\B"));
        Re2Set builtLookingAt = lookingAtSet.build();
        assertThat(builtLookingAt.matchesAny(aAcuteA)).isFalse();
        assertThat(builtLookingAt.matchesAny(acute)).isTrue();
        Re2Set.Builder defaultLookingAt = Re2Set.builder(Re2.Options.defaults(), Re2Set.MatchMode.LOOKING_AT);
        defaultLookingAt.add(utf8("\\B"));
        assertThat(builtLookingAt).isEqualTo(defaultLookingAt.build());
        Re2Set.Builder fullSet = Re2Set.builder(options, Re2Set.MatchMode.FULL);
        fullSet.add(utf8("a\\p{Latin}a"));
        assertThat(fullSet.build().matchesAny(aAcuteA)).isTrue();
        Re2Set.Builder latin1Set = Re2Set.builder(Re2.Options.latin1().setUtf8EmptyMatchBoundaries(true), Re2Set.MatchMode.FIND);
        latin1Set.add(utf8("\\B"));
        assertThat(latin1Set.build().matchesAny(aAcuteA)).isTrue();

        // FilteredRe2 verifies candidates through Re2.find and Re2.findResult
        FilteredRe2.Builder filtered = FilteredRe2.builder();
        filtered.add(utf8("\\B"), options);
        filtered.add(utf8("hello"), options);
        FilteredRe2 compiledFiltered = filtered.build();
        assertThat(compiledFiltered.matchingPatternIds(aAcuteA)).isEmpty();
        assertThat(compiledFiltered.firstMatchResult(aAcuteA)).isNull();
        assertThat(compiledFiltered.matchingPatternIds(utf8("hello"))).containsExactlyInAnyOrder(0, 1);

        // Options snapshot isolation
        Re2.Options mutable = Re2.Options.defaults().setUtf8EmptyMatchBoundaries(true);
        Re2 snapshotted = Re2.compile(utf8("\\B"), mutable);
        mutable.setUtf8EmptyMatchBoundaries(false);
        assertThat(snapshotted.find(aAcuteA)).isFalse();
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

            List<String> spans = new ArrayList<>();
            aStar.forEachMatch(utf8("ab"), (start, end) -> {
                spans.add(start + ":" + end);
                return true;
            });
            assertThat(spans).containsExactly("0:1", "2:2");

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

        // UTF-8 empty pattern and trailing empty match advance by whole code points
        Re2.Options combined = Re2.Options.defaults()
                .setUtf8EmptyMatchBoundaries(true)
                .setEmptyMatchAfterMatch(false);
        assertThat(Re2.compile(utf8(""), combined).count(utf8("\u00E9\uD83D\uDE00"))).isEqualTo(3);
        List<String> utf8Spans = new ArrayList<>();
        Re2.compile(utf8("a*"), combined).forEachMatch(utf8("a\u00E9"), (start, end) -> {
            utf8Spans.add(start + ":" + end);
            return true;
        });
        assertThat(utf8Spans).containsExactly("0:1", "3:3");
        assertThat(Re2.compile(utf8("a|\\B"), combined).count(utf8("a\u00E9a"))).isEqualTo(2);

        // Options snapshot isolation
        Re2.Options mutable = Re2.Options.defaults().setEmptyMatchAfterMatch(false);
        Re2 snapshotted = Re2.compile(utf8("a*"), mutable);
        mutable.setEmptyMatchAfterMatch(true);
        assertThat(snapshotted.count(utf8("a"))).isEqualTo(1);

        // Non-nullable patterns keep specialized count and bytecode generation
        Re2.Options generatedOptions = Re2.Options.defaults()
                .setUtf8EmptyMatchBoundaries(true)
                .setEmptyMatchAfterMatch(false)
                .setGenerateBytecode(true);
        Re2 exactLiteral = Re2.compile(utf8("a"), generatedOptions);
        assertThat(exactLiteral).isInstanceOf(Re2.ExactLiteralRe2.class);
        assertThat(exactLiteral.count(utf8("ababa"))).isEqualTo(3);
        Re2 generated = Re2.compile(utf8("x([^/]+)"), generatedOptions);
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        assertThat(generated.count(utf8("x1/x2/x3"))).isEqualTo(3);

        // Re2Set ignores setEmptyMatchAfterMatch in equals/hashCode
        Re2Set.Builder setDefault = Re2Set.builder(Re2.Options.defaults(), Re2Set.MatchMode.FIND);
        setDefault.add(utf8("a*"));
        Re2Set.Builder setSkipped = Re2Set.builder(Re2.Options.defaults().setEmptyMatchAfterMatch(false), Re2Set.MatchMode.FIND);
        setSkipped.add(utf8("a*"));
        Re2Set builtDefault = setDefault.build();
        Re2Set builtSkipped = setSkipped.build();
        assertThat(builtSkipped).isEqualTo(builtDefault).hasSameHashCodeAs(builtDefault);
    }

    private static Slice utf8(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(StandardCharsets.UTF_8));
    }
}
