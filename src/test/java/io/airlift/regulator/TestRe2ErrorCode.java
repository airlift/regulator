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

// Ported from upstream RE2: re2/testing/re2_test.cc.
public class TestRe2ErrorCode
{
    private record ErrorCase(byte[] pattern, RegexpParseErrorCode code, byte[] arg) {}

    @Test
    public void testErrorCodeAndArg()
    {
        List<ErrorCase> cases = new ArrayList<>();
        cases.add(new ErrorCase(utf8Bytes("ab\\\u03b1cd"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\\u03b1")));
        cases.add(new ErrorCase(utf8Bytes("ef\\x\u263a01"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\x\u263a0")));
        cases.add(new ErrorCase(utf8Bytes("gh\\x1\u263a01"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\x1\u263a")));
        cases.add(new ErrorCase(utf8Bytes("ij\\x1"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\x1")));
        cases.add(new ErrorCase(utf8Bytes("kl\\x"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\x")));
        cases.add(new ErrorCase(utf8Bytes("uv\\x{0000\u263a}"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\x{0000\u263a")));
        cases.add(new ErrorCase(utf8Bytes("wx\\p{ABC"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("\\p{ABC")));
        cases.add(new ErrorCase(utf8Bytes("\\p^L"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("\\p^")));
        cases.add(new ErrorCase(utf8Bytes("[\\P^L]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("\\P^")));
        // Upstream reads an empty group name after \p at the end of the pattern, but in a class
        // it needs a character after \p to read a group, so there \p is an invalid escape.
        cases.add(new ErrorCase(utf8Bytes("\\p"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("\\p")));
        cases.add(new ErrorCase(utf8Bytes("\\P"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("\\P")));
        cases.add(new ErrorCase(utf8Bytes("[\\p"), RegexpParseErrorCode.BAD_ESCAPE, utf8Bytes("\\p")));
        cases.add(new ErrorCase(utf8Bytes("[[:foo:]]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("[:foo:]")));
        cases.add(new ErrorCase(utf8Bytes("[[:foo1:]]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("[:foo1:]")));
        cases.add(new ErrorCase(utf8Bytes("[[:foo!:]]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("[:foo!:]")));
        cases.add(new ErrorCase(utf8Bytes("[[:^foo1:]]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("[:^foo1:]")));
        cases.add(new ErrorCase(utf8Bytes("[[:é:]]"), RegexpParseErrorCode.BAD_CHAR_RANGE, utf8Bytes("[:é:]")));
        cases.add(new ErrorCase(utf8Bytes("yz(?smiUX:abc)"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?smiUX")));
        cases.add(new ErrorCase(utf8Bytes("aa(?sm\u263ai"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?sm\u263a")));
        cases.add(new ErrorCase(utf8Bytes("(?-)"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?-)")));
        cases.add(new ErrorCase(utf8Bytes("(?-:a)"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?-:")));
        cases.add(new ErrorCase(utf8Bytes("(?i--)a"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?i--")));
        cases.add(new ErrorCase(utf8Bytes("(?"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?")));
        cases.add(new ErrorCase(utf8Bytes("(?i"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?i")));
        cases.add(new ErrorCase(utf8Bytes("(?i-"), RegexpParseErrorCode.BAD_PERL_OP, utf8Bytes("(?i-")));
        cases.add(new ErrorCase(utf8Bytes("bb[abc"), RegexpParseErrorCode.MISSING_BRACKET, utf8Bytes("[abc")));
        cases.add(new ErrorCase(utf8Bytes("[\\"), RegexpParseErrorCode.TRAILING_BACKSLASH, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("[a-\\"), RegexpParseErrorCode.TRAILING_BACKSLASH, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("abc(def"), RegexpParseErrorCode.MISSING_PAREN, utf8Bytes("abc(def")));
        cases.add(new ErrorCase(utf8Bytes("abc)def"), RegexpParseErrorCode.UNEXPECTED_PAREN, utf8Bytes("abc)def")));
        cases.add(new ErrorCase(utf8Bytes("*hello"), RegexpParseErrorCode.REPEAT_ARGUMENT, utf8Bytes("*")));
        // Upstream reports an inverted range and a count over the limit alike as RepeatSize.
        cases.add(new ErrorCase(utf8Bytes("a{2,1}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a{1002,1001}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a{2000,1500}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a{9999,20000}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a{1001,1002}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        // Upstream reads counts of up to nine digits; a longer one leaves the brace a literal.
        cases.add(new ErrorCase(utf8Bytes("a{999999999}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a{1,999999999}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        // Upstream checks the counts before the operand, so only valid counts with nothing to
        // repeat are a missing argument.
        cases.add(new ErrorCase(utf8Bytes("{2,1}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("{2000}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("a|{2,1}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("(?i){2,1}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));
        cases.add(new ErrorCase(utf8Bytes("{2}"), RegexpParseErrorCode.REPEAT_ARGUMENT, utf8Bytes("{")));

        cases.add(new ErrorCase(new byte[] {'m', 'n', '\\', 'x', '1', (byte) 0xFF}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));
        cases.add(new ErrorCase(new byte[] {'o', 'p', (byte) 0xFF, 'q', 'r'}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));
        cases.add(new ErrorCase(new byte[] {'s', 't', '\\', 'x', '{', '0', '0', '0', '0', '0', (byte) 0xFF}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));
        cases.add(new ErrorCase(new byte[] {'z', 'z', '\\', 'p', '{', (byte) 0xFF, '}'}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));
        cases.add(new ErrorCase(new byte[] {'z', 'z', '\\', 'x', '{', '0', '0', (byte) 0xFF, '}'}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));
        cases.add(new ErrorCase(new byte[] {'z', 'z', '(', '?', 'P', '<', 'n', 'a', 'm', 'e', (byte) 0xFF, '>', 'a', 'b', 'c', ')'}, RegexpParseErrorCode.BAD_UTF8, new byte[0]));

        assertErrorCases(cases, Re2.Options.defaults());
    }

    @Test
    public void testLatin1ErrorCodeAndArg()
    {
        List<ErrorCase> cases = new ArrayList<>();
        // Upstream reads each Latin-1 byte as one character, so the UTF-8 encoding of ÿ is the
        // two name characters Ã and ¿, and ² is not a name character.
        cases.add(new ErrorCase(latin1Bytes("(?P<a\u00C3\u00BF>x)"), RegexpParseErrorCode.BAD_NAMED_CAPTURE, latin1Bytes("(?P<a\u00C3\u00BF>")));
        cases.add(new ErrorCase(latin1Bytes("(?P<a\u00B2>x)"), RegexpParseErrorCode.BAD_NAMED_CAPTURE, latin1Bytes("(?P<a\u00B2>")));
        cases.add(new ErrorCase(latin1Bytes("\\p"), RegexpParseErrorCode.BAD_CHAR_RANGE, latin1Bytes("\\p")));
        cases.add(new ErrorCase(latin1Bytes("[\\p"), RegexpParseErrorCode.BAD_ESCAPE, latin1Bytes("\\p")));
        cases.add(new ErrorCase(latin1Bytes("a{999999999}"), RegexpParseErrorCode.REPEAT_SIZE, new byte[0]));

        assertErrorCases(cases, Re2.Options.latin1());
    }

    private static void assertErrorCases(List<ErrorCase> cases, Re2.Options options)
    {
        for (ErrorCase test : cases) {
            assertThatThrownBy(() -> Re2.compile(Slices.wrappedBuffer(test.pattern()), options))
                    .as("expected parse failure for: %s", new String(test.pattern(), StandardCharsets.ISO_8859_1))
                    .isInstanceOfSatisfying(RegexpParseException.class, parseException -> {
                        assertThat(parseException.errorCode()).isEqualTo(test.code());
                        assertErrorArg(parseException.invalidPatternSegment(), test.arg());
                    });
        }
    }

    private static void assertErrorArg(Slice actual, byte[] expected)
    {
        if (expected.length == 0) {
            assertThat(actual == null || actual.length() == 0).isTrue();
            return;
        }
        assertThat(actual).isNotNull();
        byte[] bytes = new byte[actual.length()];
        System.arraycopy(actual.byteArray(), actual.byteArrayOffset(), bytes, 0, actual.length());
        assertThat(bytes).isEqualTo(expected);
    }

    private static byte[] utf8Bytes(String value)
    {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] latin1Bytes(String value)
    {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }
}
