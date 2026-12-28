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

import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Ported from upstream RE2: re2/testing/compile_test.cc.
public class TestUpstreamCompile
{
    @Test
    public void testSubsetOfUpstreamCompileTest()
    {
        // Sourced from upstream re2/testing/compile_test.cc (subset).
        var cases = GoldenJsonl.readObjects("io/airlift/regulator/prog/upstream_compile_dump.jsonl");
        assertThat(readPatterns("io/airlift/regulator/prog/upstream_compile_dump_patterns.txt"))
                .as("patterns list")
                .isEqualTo(cases.stream().map(c -> c.getString("pattern")).toList());

        int flags = Regexp.PERL_EXTENSIONS | Regexp.LATIN1;

        for (GoldenJsonl.JsonObject obj : cases) {
            assertThat(obj.getBoolean("ok")).as("ok: %s", obj).isTrue();
            String pattern = obj.getString("pattern");
            String expectedDump = obj.getString("dump");
            String flagsValue = obj.getString("flags");
            assertThat(Integer.decode(flagsValue)).as("flags: %s", pattern).isEqualTo(flags);
            ParseResult parsed = RegexpParser.parse(Slices.wrappedBuffer(pattern.getBytes(StandardCharsets.UTF_8)), flags);

            Prog prog = Compiler.compile(parsed.regexp());
            assertThat(prog).as("compile: %s", pattern).isNotNull();

            assertThat(prog.dump()).as("dump: %s", pattern).isEqualTo(expectedDump);

            // Upstream compile_test.cc also asserts that a tiny memory budget fails.
            assertThatThrownBy(() -> Compiler.compile(parsed.regexp(), false, 1))
                    .as("compile with maxMemory=1: %s", pattern)
                    .isInstanceOf(RegexpCompileMemoryLimitException.class);
        }
    }

    @Test
    public void testUpstreamCompileByteMaps()
    {
        // From upstream re2/testing/compile_test.cc (Latin1Ranges, UTF8Ranges, OtherByteMapTests).
        var cases = GoldenJsonl.readObjects("io/airlift/regulator/prog/upstream_compile_bytemap.jsonl");
        for (GoldenJsonl.JsonObject obj : cases) {
            assertThat(obj.getBoolean("ok")).as("ok: %s", obj).isTrue();
            String pattern = obj.getString("pattern");
            String expected = obj.getString("bytemap");
            int flags = Integer.decode(obj.getString("flags"));

            ParseResult parsed = RegexpParser.parse(Slices.wrappedBuffer(pattern.getBytes(StandardCharsets.UTF_8)), flags);

            Prog prog = Compiler.compile(parsed.regexp(), false, 0);
            assertThat(prog).as("compile: %s", pattern).isNotNull();

            Prog reverseProg = Compiler.compile(parsed.regexp(), true, 0);
            assertThat(reverseProg).as("reverse compile: %s", pattern).isNotNull();
            assertThat(reverseProg.dumpByteMap()).as("reverse bytemap: %s", pattern).isEqualTo(prog.dumpByteMap());

            assertThat(prog.dumpByteMap()).as("bytemap: %s", pattern).isEqualTo(expected);
        }
    }

    @Test
    public void testBug26705922()
    {
        // From upstream re2/testing/compile_test.cc TestCompile.Bug26705922.
        String pattern;

        pattern = "[\\x{10000}\\x{10010}]";
        assertThat(compile(pattern, Regexp.LIKE_PERL, false).dump()).isEqualTo(
                "3. byte [f0-f0] 0 -> 4\n" +
                        "4. byte [90-90] 0 -> 5\n" +
                        "5. byte [80-80] 0 -> 6\n" +
                        "6+ byte [80-80] 0 -> 8\n" +
                        "7. byte [90-90] 0 -> 8\n" +
                        "8. match! 0\n");
        assertThat(compile(pattern, Regexp.LIKE_PERL, true).dump()).isEqualTo(
                "3+ byte [80-80] 0 -> 5\n" +
                        "4. byte [90-90] 0 -> 5\n" +
                        "5. byte [80-80] 0 -> 6\n" +
                        "6. byte [90-90] 0 -> 7\n" +
                        "7. byte [f0-f0] 0 -> 8\n" +
                        "8. match! 0\n");

        pattern = "[\\x{8000}-\\x{10FFF}]";
        assertThat(compile(pattern, Regexp.LIKE_PERL, false).dump()).isEqualTo(
                "3+ byte [e8-ef] 0 -> 5\n" +
                        "4. byte [f0-f0] 0 -> 8\n" +
                        "5. byte [80-bf] 0 -> 6\n" +
                        "6. byte [80-bf] 0 -> 7\n" +
                        "7. match! 0\n" +
                        "8. byte [90-90] 0 -> 5\n");
        assertThat(compile(pattern, Regexp.LIKE_PERL, true).dump()).isEqualTo(
                "3. byte [80-bf] 0 -> 4\n" +
                        "4. byte [80-bf] 0 -> 5\n" +
                        "5+ byte [e8-ef] 0 -> 7\n" +
                        "6. byte [90-90] 0 -> 8\n" +
                        "7. match! 0\n" +
                        "8. byte [f0-f0] 0 -> 7\n");

        pattern = "[\\x{80}-\\x{10FFFF}]";
        assertThat(compile(pattern, Regexp.LIKE_PERL, false).dump()).isEqualTo(
                "3+ byte [c2-df] 0 -> 6\n" +
                        "4+ byte [e0-ef] 0 -> 8\n" +
                        "5. byte [f0-f4] 0 -> 9\n" +
                        "6. byte [80-bf] 0 -> 7\n" +
                        "7. match! 0\n" +
                        "8. byte [80-bf] 0 -> 6\n" +
                        "9. byte [80-bf] 0 -> 8\n");
        assertThat(compile(pattern, Regexp.LIKE_PERL, true).dump()).isEqualTo(
                "3. byte [80-bf] 0 -> 4\n" +
                        "4+ byte [c2-df] 0 -> 6\n" +
                        "5. byte [80-bf] 0 -> 7\n" +
                        "6. match! 0\n" +
                        "7+ byte [e0-ef] 0 -> 6\n" +
                        "8. byte [80-bf] 0 -> 9\n" +
                        "9. byte [f0-f4] 0 -> 6\n");
    }

    @Test
    public void testBug35237384()
    {
        // From upstream re2/testing/compile_test.cc TestCompile.Bug35237384.
        int flags = Regexp.LATIN1 | Regexp.NEVER_CAPTURE;

        assertThat(compile("a**{3,}", flags, false).dump()).isEqualTo(
                "3+ byte [61-61] 1 -> 3\n" +
                        "4. nop -> 5\n" +
                        "5+ byte [61-61] 1 -> 5\n" +
                        "6. nop -> 7\n" +
                        "7+ byte [61-61] 1 -> 7\n" +
                        "8. match! 0\n");

        assertThat(compile("(a*|b*)*{3,}", flags, false).dump()).isEqualTo(
                "3+ nop -> 28\n" +
                        "4. nop -> 30\n" +
                        "5+ byte [61-61] 1 -> 5\n" +
                        "6. nop -> 32\n" +
                        "7+ byte [61-61] 1 -> 7\n" +
                        "8. nop -> 26\n" +
                        "9+ byte [61-61] 1 -> 9\n" +
                        "10. nop -> 20\n" +
                        "11+ byte [62-62] 1 -> 11\n" +
                        "12. nop -> 20\n" +
                        "13+ byte [62-62] 1 -> 13\n" +
                        "14. nop -> 26\n" +
                        "15+ byte [62-62] 1 -> 15\n" +
                        "16. nop -> 32\n" +
                        "17+ nop -> 9\n" +
                        "18. nop -> 11\n" +
                        "19. match! 0\n" +
                        "20+ nop -> 17\n" +
                        "21. nop -> 19\n" +
                        "22+ nop -> 7\n" +
                        "23. nop -> 13\n" +
                        "24+ nop -> 17\n" +
                        "25. nop -> 19\n" +
                        "26+ nop -> 22\n" +
                        "27. nop -> 24\n" +
                        "28+ nop -> 5\n" +
                        "29. nop -> 15\n" +
                        "30+ nop -> 22\n" +
                        "31. nop -> 24\n" +
                        "32+ nop -> 28\n" +
                        "33. nop -> 30\n");

        assertThat(compile("((|S.+)+|(|S.+)+|){2}", flags, false).dump()).isEqualTo(
                "3+ nop -> 36\n" +
                        "4+ nop -> 31\n" +
                        "5. nop -> 33\n" +
                        "6+ byte [00-09] 0 -> 8\n" +
                        "7. byte [0b-ff] 0 -> 8\n" +
                        "8+ nop -> 6\n" +
                        "9+ nop -> 29\n" +
                        "10. nop -> 28\n" +
                        "11+ byte [00-09] 0 -> 13\n" +
                        "12. byte [0b-ff] 0 -> 13\n" +
                        "13+ nop -> 11\n" +
                        "14+ nop -> 26\n" +
                        "15. nop -> 28\n" +
                        "16+ byte [00-09] 0 -> 18\n" +
                        "17. byte [0b-ff] 0 -> 18\n" +
                        "18+ nop -> 16\n" +
                        "19+ nop -> 36\n" +
                        "20. nop -> 33\n" +
                        "21+ byte [00-09] 0 -> 23\n" +
                        "22. byte [0b-ff] 0 -> 23\n" +
                        "23+ nop -> 21\n" +
                        "24+ nop -> 31\n" +
                        "25. nop -> 33\n" +
                        "26+ nop -> 28\n" +
                        "27. byte [53-53] 0 -> 11\n" +
                        "28. match! 0\n" +
                        "29+ nop -> 28\n" +
                        "30. byte [53-53] 0 -> 6\n" +
                        "31+ nop -> 33\n" +
                        "32. byte [53-53] 0 -> 21\n" +
                        "33+ nop -> 29\n" +
                        "34+ nop -> 26\n" +
                        "35. nop -> 28\n" +
                        "36+ nop -> 33\n" +
                        "37. byte [53-53] 0 -> 16\n");
    }

    // Adapted from upstream RE2 compiler anchor behavior.
    @Test
    public void testBeginEndTextAnchorsAreRecordedAndRemoved()
    {
        // In LikePerl mode, ^ and $ are BEGIN_TEXT/END_TEXT (one-line mode).
        Regexp re = parse("^a$", Regexp.LIKE_PERL | Regexp.LATIN1);

        Prog prog = Compiler.compile(re, false, 0);
        assertThat(prog).isNotNull();
        assertThat(prog.anchorStart()).isTrue();
        assertThat(prog.anchorEnd()).isTrue();
        assertThat(prog.startUnanchored()).isEqualTo(prog.start());
    }

    @Test
    public void testReverseProgramSwapsAnchorFlags()
    {
        Regexp re = parse("^a", Regexp.LIKE_PERL | Regexp.LATIN1);

        Prog forward = Compiler.compile(re, false, 0);
        assertThat(forward).isNotNull();
        assertThat(forward.reversed()).isFalse();
        assertThat(forward.anchorStart()).isTrue();
        assertThat(forward.anchorEnd()).isFalse();

        Prog reverse = Compiler.compile(re, true, 0);
        assertThat(reverse).isNotNull();
        assertThat(reverse.reversed()).isTrue();
        assertThat(reverse.anchorStart()).isFalse();
        assertThat(reverse.anchorEnd()).isTrue();
    }

    private static List<String> readPatterns(String resourcePath)
    {
        InputStream stream = TestUpstreamCompile.class.getClassLoader().getResourceAsStream(resourcePath);
        if (stream == null) {
            throw new IllegalArgumentException("resource not found: " + resourcePath);
        }

        List<String> patterns = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty() && line.charAt(0) == '#') {
                    continue;
                }
                patterns.add(line);
            }
        }
        catch (IOException e) {
            throw new IllegalStateException("failed to read resource: " + resourcePath, e);
        }
        return patterns;
    }

    private static Prog compile(String pattern, int flags, boolean reversed)
    {
        Prog prog = Compiler.compile(parse(pattern, flags), reversed, 0);
        assertThat(prog).as("compile: %s (reversed=%s)", pattern, reversed).isNotNull();
        return prog;
    }

    private static Regexp parse(String pattern, int flags)
    {
        return RegexpParser.parse(Slices.wrappedBuffer(pattern.getBytes(StandardCharsets.UTF_8)), flags).regexp();
    }
}
