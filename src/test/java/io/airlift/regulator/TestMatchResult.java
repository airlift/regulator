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

import java.util.List;

import static io.airlift.regulator.TestMatchResult.Parse.INT;
import static io.airlift.regulator.TestMatchResult.Parse.LONG;
import static io.airlift.regulator.TestMatchResult.Parse.UNSIGNED_INT;
import static io.airlift.regulator.TestMatchResult.Parse.UNSIGNED_LONG;
import static io.airlift.slice.Slices.utf8Slice;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A match's groups as slices, text, and numbers.
// Adapted from upstream RE2: re2/testing/re2_test.cc and re2/testing/re2_arg_test.cc.
public class TestMatchResult
{
    // Calls the parse method without a radix argument.
    private static final int NO_RADIX = -1;
    private static final String ZEROS = "0".repeat(1_000);

    @Test
    public void testResultPresenceAndGroups()
    {
        Re2 foo = compile("(foo)");
        assertThat(foo.matchesResult(utf8Slice("foo"))).isNotNull();
        assertThat(foo.matchesResult(utf8Slice("bar"))).isNull();
        assertThat(foo.findResult(utf8Slice("xfoo"))).isNotNull();
        byte[] bytes = "foo".getBytes(UTF_8);
        assertThat(foo.matchesResult(Slices.wrappedBuffer(bytes, 0, bytes.length)).groupUtf8(1)).isEqualTo("foo");
        assertThat(foo.matchesResult(utf8Slice("foo")).groupUtf8(1)).isEqualTo("foo");

        Re2 re = compile("(?P<word>\\w+)-(?P<num>\\d+)");
        MatchResult result = re.matchesResult(utf8Slice("abc-42"));
        assertThat(result).isNotNull();
        assertThat(result.groupCount()).isEqualTo(2);
        assertThat(result.start()).isZero();
        assertThat(result.end()).isEqualTo(6);
        assertThat(result.length()).isEqualTo(6);
        assertThat(result.groupSlice()).isEqualTo(utf8Slice("abc-42"));
        assertThat(result.groupUtf8()).isEqualTo("abc-42");
        assertThat(result.groupUtf8(1)).isEqualTo("abc");
        assertThat(result.groupUtf8(2)).isEqualTo("42");
        assertThat(result.groupUtf8("word")).isEqualTo("abc");
        assertThat(result.groupUtf8("num")).isEqualTo("42");
        assertThatThrownBy(() -> result.groupUtf8("missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown named group");

        assertThat(compile("h(.*)o").matchesResult(utf8Slice("hello")).groupUtf8(1)).isEqualTo("ell");
        MatchResult pair = compile("(\\w+):(\\d+)").matchesResult(utf8Slice("ruby:1234"));
        assertThat(pair.groupUtf8(1)).isEqualTo("ruby");
        assertThat(pair.parseInt(2)).isEqualTo(1234);
        assertThat(compile("(foo)|hello").matchesResult(utf8Slice("hello")).groupSlice(1)).isNull();
    }

    @Test
    public void testNumericParsing()
    {
        String cRadix = "([0-9a-fA-FxX]+)[uUlL]*";
        for (ParseCase parseCase : List.of(
                // Signed and unsigned limits, and leading zeros
                new ParseCase("(\\d+)", "1001", INT, NO_RADIX, 1001L),
                new ParseCase("(-?\\d+)", "-123", INT, NO_RADIX, -123L),
                new ParseCase("(-?\\d+)", "100", INT, NO_RADIX, 100L),
                new ParseCase("(-?\\d+)", "-100", INT, NO_RADIX, -100L),
                new ParseCase("(-?\\d+)", "2147483647", INT, NO_RADIX, (long) Integer.MAX_VALUE),
                new ParseCase("(-?\\d+)", "-2147483648", INT, NO_RADIX, (long) Integer.MIN_VALUE),
                new ParseCase("(-?\\d+)", "2147483648", INT, NO_RADIX, null),
                new ParseCase("(-?\\d+)", "-2147483649", INT, NO_RADIX, null),
                new ParseCase("(-?\\d+)", ZEROS + "2147483647", INT, NO_RADIX, (long) Integer.MAX_VALUE),
                new ParseCase("(-?\\d+)", "-" + ZEROS + "2147483648", INT, NO_RADIX, (long) Integer.MIN_VALUE),
                new ParseCase("(-?\\d+)", "-" + ZEROS + "2147483649", INT, NO_RADIX, null),
                new ParseCase("(\\d+)", "1234567890123456789012345678901234567890", INT, NO_RADIX, null),
                new ParseCase("(\\d+)", "100", UNSIGNED_INT, NO_RADIX, 100L),
                new ParseCase("(\\d+)", "4294967295", UNSIGNED_INT, NO_RADIX, 0xFFFF_FFFFL),
                new ParseCase("(\\d+)", "4294967296", UNSIGNED_INT, NO_RADIX, null),
                new ParseCase("(\\d+)", ZEROS + "4294967295", UNSIGNED_INT, NO_RADIX, 0xFFFF_FFFFL),
                new ParseCase("(-?\\d+)", "100", LONG, NO_RADIX, 100L),
                new ParseCase("(-?\\d+)", "-100", LONG, NO_RADIX, -100L),
                new ParseCase("(-?\\d+)", String.valueOf(Long.MAX_VALUE), LONG, NO_RADIX, Long.MAX_VALUE),
                new ParseCase("(-?\\d+)", String.valueOf(Long.MIN_VALUE), LONG, NO_RADIX, Long.MIN_VALUE),
                new ParseCase("(-?\\d+)", "9223372036854775808", LONG, NO_RADIX, null),
                new ParseCase("(-?\\d+)", "-9223372036854775809", LONG, NO_RADIX, null),
                new ParseCase("(\\d+)", Long.toUnsignedString(-1L), UNSIGNED_LONG, NO_RADIX, -1L),
                new ParseCase("(\\d+)", "18446744073709551616", UNSIGNED_LONG, NO_RADIX, null),
                new ParseCase("([0-9a-fA-FxX]+)", "123", INT, NO_RADIX, 123L),
                new ParseCase("([0-9a-fA-FxX]+)", "123", LONG, NO_RADIX, 123L),
                new ParseCase("([0-9a-fA-FxX]+)", "123", UNSIGNED_INT, NO_RADIX, 123L),
                new ParseCase("([0-9a-fA-FxX]+)", "123", UNSIGNED_LONG, NO_RADIX, 123L),
                new ParseCase("([0-9a-fA-FxX]+)", "999999999999999999999999", LONG, NO_RADIX, null),
                // Radix 0 reads a C prefix
                new ParseCase("([0-9a-fA-FxX]+)", "0xff", INT, 0, 255L),
                new ParseCase("([0-9a-fA-FxX]+)", "0xff", UNSIGNED_LONG, 0, 255L),
                new ParseCase("([0-9a-fA-FxX]+)", "0x7fffffff", INT, 0, (long) Integer.MAX_VALUE),
                new ParseCase("([0-9a-fA-FxX]+)", "777", INT, 8, 511L),
                new ParseCase("([0-9a-fA-FxX]+)", "000x7fffffff", INT, 0, null),
                // Hexadecimal
                new ParseCase("([0-9a-fA-F]+)[uUlL]*", "dead", INT, 16, 0xDEADL),
                new ParseCase(cRadix, "0xdead", INT, 0, 0xDEADL),
                new ParseCase("([0-9a-fA-F]+)[uUlL]*", "deadU", UNSIGNED_INT, 16, 0xDEADL),
                new ParseCase(cRadix, "0xdeadU", UNSIGNED_INT, 0, 0xDEADL),
                new ParseCase("([0-9a-fA-F]+)[uUlL]*", "7eadbeefL", LONG, 16, 0x7EADBEEFL),
                new ParseCase(cRadix, "0x7eadbeefL", LONG, 0, 0x7EADBEEFL),
                new ParseCase("([0-9a-fA-F]+)[uUlL]*", "12345678deadbeefLL", LONG, 16, 0x12345678DEADBEEFL),
                new ParseCase(cRadix, "0x12345678deadbeefLL", LONG, 0, 0x12345678DEADBEEFL),
                new ParseCase("([0-9a-fA-F]+)[uUlL]*", "cafebabedeadbeefULL", UNSIGNED_LONG, 16, 0xCAFEBABEDEADBEEFL),
                new ParseCase(cRadix, "0xcafebabedeadbeefULL", UNSIGNED_LONG, 0, 0xCAFEBABEDEADBEEFL),
                // Octal
                new ParseCase("([0-7]+)[uUlL]*", "77777", INT, 8, 077777L),
                new ParseCase(cRadix, "077777", INT, 0, 077777L),
                new ParseCase("([0-7]+)[uUlL]*", "37777777777U", UNSIGNED_INT, 8, 037777777777L),
                new ParseCase(cRadix, "037777777777U", UNSIGNED_INT, 0, 037777777777L),
                new ParseCase("([0-7]+)[uUlL]*", "777777777777777777777LL", LONG, 8, Long.MAX_VALUE),
                new ParseCase(cRadix, "0777777777777777777777LL", LONG, 0, Long.MAX_VALUE),
                new ParseCase("([0-7]+)[uUlL]*", "1777777777777777777777ULL", UNSIGNED_LONG, 8, -1L),
                new ParseCase(cRadix, "01777777777777777777777ULL", UNSIGNED_LONG, 0, -1L),
                // Decimal
                new ParseCase("(-?[0-9]+)[uUlL]*", "-1", INT, NO_RADIX, -1L),
                new ParseCase("(-?[0-9a-fA-FxX]+)[uUlL]*", "-1", INT, 0, -1L),
                new ParseCase("(-?[0-9]+)[uUlL]*", "12345U", UNSIGNED_INT, NO_RADIX, 12345L),
                new ParseCase("(-?[0-9a-fA-FxX]+)[uUlL]*", "12345U", UNSIGNED_INT, 0, 12345L),
                new ParseCase("(-?[0-9]+)[uUlL]*", "-10000000L", LONG, NO_RADIX, -10_000_000L),
                new ParseCase("(-?[0-9a-fA-FxX]+)[uUlL]*", "-10000000L", LONG, 0, -10_000_000L),
                new ParseCase("(-?[0-9]+)[uUlL]*", "-100000000000000LL", LONG, NO_RADIX, -100_000_000_000_000L),
                new ParseCase("(-?[0-9a-fA-FxX]+)[uUlL]*", "-100000000000000LL", LONG, 0, -100_000_000_000_000L),
                new ParseCase("(-?[0-9]+)[uUlL]*", "1234567890987654321ULL", UNSIGNED_LONG, NO_RADIX, 1234567890987654321L),
                new ParseCase("(-?[0-9a-fA-FxX]+)[uUlL]*", "1234567890987654321ULL", UNSIGNED_LONG, 0, 1234567890987654321L))) {
            MatchResult result = compile(parseCase.pattern()).matchesResult(utf8Slice(parseCase.text()));
            assertThat(result).as(parseCase.toString()).isNotNull();
            if (parseCase.expected() == null) {
                assertThatThrownBy(() -> parseCase.parse().parse(result, parseCase.radix())).as(parseCase.toString()).isInstanceOf(NumberFormatException.class);
            }
            else {
                assertThat(parseCase.parse().parse(result, parseCase.radix())).as(parseCase.toString()).isEqualTo(parseCase.expected());
            }
        }

        // An empty group is not a number, and parsing stops at the logical slice's end.
        MatchResult emptyCapture = compile("()\\d+").matchesResult(utf8Slice("10"));
        assertThatThrownBy(() -> emptyCapture.parseInt(1)).isInstanceOf(NumberFormatException.class);
        Slice input = Slices.wrappedBuffer(new byte[] {'1', 'x'}).slice(0, 1);
        assertThat(compile("(.*)").matchesResult(input).parseInt(1)).isEqualTo(1);
    }

    @Test
    public void testFullMatchGroupsParse()
    {
        assertThat(compile("x(\\d+)").matchesResult(utf8Slice("x1001")).parseInt(1)).isEqualTo(1001);
        assertThat(compile("(\\d+)x").matchesResult(utf8Slice("1001x")).parseInt(1)).isEqualTo(1001);
    }

    private static Re2 compile(String pattern)
    {
        return Re2.compile(utf8Slice(pattern), Re2.Options.defaults());
    }

    enum Parse
    {
        INT, UNSIGNED_INT, LONG, UNSIGNED_LONG;

        long parse(MatchResult result, int radix)
        {
            return switch (this) {
                case INT -> radix == NO_RADIX ? result.parseInt(1) : result.parseInt(1, radix);
                case UNSIGNED_INT -> radix == NO_RADIX ? result.parseUnsignedInt(1) : result.parseUnsignedInt(1, radix);
                case LONG -> radix == NO_RADIX ? result.parseLong(1) : result.parseLong(1, radix);
                case UNSIGNED_LONG -> radix == NO_RADIX ? result.parseUnsignedLong(1) : result.parseUnsignedLong(1, radix);
            };
        }
    }

    /// Parsing group 1 of `pattern`'s full match of `text` gives `expected`, or fails with a
    /// `NumberFormatException` when `expected` is null.
    private record ParseCase(String pattern, String text, Parse parse, int radix, Long expected) {}
}
