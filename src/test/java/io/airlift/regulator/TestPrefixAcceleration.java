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
import jdk.incubator.vector.ByteVector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.regulator.TestingPatternShapes.shape;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// The prefix scans a program runs before its engines: when each strategy is chosen, which
/// pair of bytes a folded prefix probes and how a folded run behind a variable lead is found,
/// the vector, SWAR, and scalar scan forms against reference searches, and the DFA, NFA,
/// BitState, and public searches that start from them.
public class TestPrefixAcceleration
{
    private static final List<String> LITERALS = List.of(
            "svc1://",
            "svc5://",
            "content-type:",
            "https://",
            "user=",
            "error: ",
            "aab",
            "abab",
            "ab",
            "ba",
            "http",
            "GET /",
            "café=",
            "Sherlock Holmes",
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ");

    private static final ByteFrequencies JSON_RECORDS = TestingByteFrequencies.learnedJsonRecords();

    private static final ByteFrequencies RARE_NON_LETTERS = TestingByteFrequencies.rareNonLetters();

    private static final String PREFIX_TEXT = "Шерлок Холмс";

    private static final byte[] PREFIX = PREFIX_TEXT.getBytes(UTF_8);

    private static final String PATTERN = PREFIX_TEXT + "([0-9]+)";

    @Test
    public void testOtherStrategiesKeepFirstByte()
    {
        // Single-byte, folded, and non-ASCII-led prefixes keep their own scans.
        assertThat(configuredProgram("=".getBytes(UTF_8), false, JSON_RECORDS).prefixAccelProbeOffset()).isZero();
        assertThat(configuredProgram("svc1://".getBytes(UTF_8), true, JSON_RECORDS).prefixAccelProbeOffset()).isZero();
        Prog nonAscii = configuredProgram("év".getBytes(UTF_8), false, JSON_RECORDS);
        assertThat(nonAscii.prefixAccelStrategy(4_096)).isNotEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(nonAscii.prefixAccelProbeOffset()).isZero();
    }

    @Test
    public void testFoldedPrefixProbesRarePair()
    {
        // Latin-1 folds stay in Latin-1, so the folded literal is the prefix, cut to "sherlock ".
        // The default uniform distribution leaves the pair to englishText(), which pairs l with
        // k, where the first and last bytes are s and a space.
        Re2.Options latin1 = Re2.Options.latin1();
        assertFoldedProbePair(Re2.compile(Slices.utf8Slice("(?i)Sherlock Holmes"), latin1), 4, 7);
        // A chosen distribution is used as given; in this one every letter and the space are
        // common and = is rare, so the pair holds the = of "key=value" and its last byte.
        assertFoldedProbePair(Re2.compile(Slices.utf8Slice("(?i)key=value"), latin1.setByteFrequencies(RARE_NON_LETTERS)), 3, 8);
        // Without Unicode, the crate leaves the space unfolded, so the folded prefix ends at
        // "sherlock", whose s and k are less than four times as likely as l and k.
        RustRegexp.Options asciiFolds = RustRegexp.Options.bytes().setUnicode(false).setCaseInsensitive(true);
        assertFoldedProbePair(RustRegexp.compile(Slices.utf8Slice("Sherlock Holmes"), asciiFolds), 0, 7);
        // Java's CASE_INSENSITIVE without UNICODE_CASE also folds ASCII only, so its s and k match
        // no long s or Kelvin sign, and its folded prefix is the same "sherlock".
        assertFoldedProbePair(JavaRegexp.compile(Slices.utf8Slice("Sherlock Holmes"), JavaRegexp.Options.defaults().setCaseInsensitive(true)), 0, 7);
    }

    @Test
    public void testDenseFoldedPairVerifiesInVectorLoop()
    {
        // The folded vector scan verifies candidates inside its vector loop when at least 15% of
        // its vectors are predicted to hold the English probe pair: e and r of "error" in 7.5% of
        // 16-byte vectors but 27% of 64-byte ones, t and e of "the" in 10.4% of 16-byte ones, t
        // and the space of "the " in 16.4% of them, a and h of "at the " in 14.4% of 64-byte
        // ones, and m and u of "timeout" in 2.8% of them.
        assertDenseFoldCaseScan("(?i)error", 16, false);
        assertDenseFoldCaseScan("(?i)error", 64, true);
        assertDenseFoldCaseScan("(?i)the", 16, false);
        assertDenseFoldCaseScan("(?i)the ", 16, true);
        assertDenseFoldCaseScan("(?i)at the ", 64, false);
        assertDenseFoldCaseScan("(?i)timeout", 64, false);
    }

    @Test
    public void testFoldedRunBehindVariableLead()
    {
        // Under Unicode folding, s and k also match the long s and the Kelvin sign, two and three
        // bytes in UTF-8, so no folded prefix reaches past them. The scan instead searches for
        // the run of folded bytes between them with the rarest pair, and steps back by the most
        // bytes its lead can take. In password, ss is s and s or, in Trino, also sharp s.
        List<BiFunction<String, ByteFrequencies, CompiledPattern>> compilers = List.of(
                (pattern, frequencies) -> Re2.compile(Slices.utf8Slice("(?i)" + pattern), Re2.Options.defaults().setByteFrequencies(frequencies)),
                (pattern, frequencies) -> RustRegexp.compile(Slices.utf8Slice(pattern), RustRegexp.Options.defaults().setCaseInsensitive(true).setByteFrequencies(frequencies)),
                (pattern, frequencies) -> JavaRegexp.compile(Slices.utf8Slice(pattern), JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true).setByteFrequencies(frequencies)),
                (pattern, frequencies) -> TrinoRegexp.compile(Slices.utf8Slice("(?i)" + pattern), TrinoRegexp.Options.defaults().setByteFrequencies(frequencies)).re2());
        for (BiFunction<String, ByteFrequencies, CompiledPattern> compiler : compilers) {
            Function<String, CompiledPattern> language = pattern -> compiler.apply(pattern, ByteFrequencies.uniform());
            assertFoldedRun(language.apply("Sherlock Holmes"), " holme", 8, 11, 1, 4);
            assertFoldedRun(language.apply("password"), "word", 4, 6, 0, 3);
            // A run needs four bytes, or three led by a rare letter, so yez, led by y, is scanned
            // for, and tyz, led by t, is not.
            assertFoldedRun(language.apply("ssssssssyez"), "yez", 8, 16, 0, 2);
            assertThat(language.apply("sssssssstyz").forwardProgramForDiagnostics().canPrefixAccel()).isFalse();
            // The first byte must be rated under 1.5%: English rates y at 1.4% and g at 1.6%, and
            // JSON rates g at 0.8%. It must also be a letter, since English rates _ rare.
            assertThat(language.apply("ssssssssgyz").forwardProgramForDiagnostics().canPrefixAccel()).isFalse();
            assertFoldedRun(compiler.apply("ssssssssgyz", ByteFrequencies.json()), "gyz", 8, 16, 0, 2);
            assertThat(language.apply("ssssssss_yz").forwardProgramForDiagnostics().canPrefixAccel()).isFalse();
            // Leads that may differ by eight bytes still qualify; nine do not.
            assertFoldedRun(language.apply("ssssssssxyzw"), "xyzw", 8, 16, 0, 2);
            assertThat(language.apply("sssssssssxyzw").forwardProgramForDiagnostics().canPrefixAccel()).isFalse();
            // A run longer than nine bytes is split, and the lead of its second part counts the
            // nine bytes of the first.
            assertFoldedRun(language.apply("kabcdefghjqvwx"), "qvwx", 10, 12, 0, 3);
        }
        // A lead of fixed width qualifies when there is no prefix. In Latin-1 each character of the
        // lead, the fold class included, takes one byte.
        assertFoldedRun(Re2.compile(Slices.utf8Slice("(?i)\u00E9clair")), "clair", 2, 2, 0, 4);
        assertFoldedRun(Re2.compile(latin1Slice("[\u00C9\u00E9]\u00C0(?i:xyzw)"), Re2.Options.latin1()), "xyzw", 2, 2, 0, 2);
        // A one-byte folded prefix stops the scan wherever its byte is, so a run with a rarer
        // pair displaces it.
        assertFoldedRun(Re2.compile(Slices.utf8Slice("(?i)es the")), " the", 2, 3, 0, 3);
        // A case-sensitive literal ends the runs, and a run must hold an ASCII letter: inner
        // literal search serves these, as it would without the fold class in front.
        for (String pattern : List.of("(?i:k)ey = value", "[\u00C9\u00E9]: \\d+ ERROR", "(?i:k)1234ERROR")) {
            Re2 compiled = Re2.compile(Slices.utf8Slice(pattern));
            assertThat(compiled.forwardProgramForDiagnostics().canPrefixAccel()).as(pattern).isFalse();
            assertThat(compiled.innerLiteralSearchForDiagnostics()).as(pattern).isNotNull();
        }
        // A class ends the runs unless it holds exactly one fold orbit: [A\x{10000}] lacks the a
        // of the orbit of A, and [Aa\x{10000}] holds a character outside it.
        for (String pattern : List.of("[A\\x{10000}](?i:xyzw)", "[Aa\\x{10000}](?i:xyzw)")) {
            assertThat(Re2.compile(Slices.utf8Slice(pattern)).forwardProgramForDiagnostics().canPrefixAccel()).as(pattern).isFalse();
        }
        // In Trino, the s of (?i)Holmes also matches the long s, so the literal has no folded
        // prefix, and every match starts with its run holme. A three-byte run led by a rare letter
        // is scanned for too, as with the wat of (?i)watson and the wor of (?i)works. With 64-byte
        // vectors these runs are left out and the DFA keeps its start bytes. A three-byte run led
        // by a common letter is not scanned for, as with the thi of (?i)this, the elf of (?i)self,
        // the cla of (?i)class, and the pon of (?i)response.
        CompiledPattern holmes = TrinoRegexp.compile(Slices.utf8Slice("(?i)Holmes")).re2();
        CompiledPattern watson = TrinoRegexp.compile(Slices.utf8Slice("(?i)watson")).re2();
        CompiledPattern works = TrinoRegexp.compile(Slices.utf8Slice("(?i)works")).re2();
        if (!VectorSupport.isAvailable() || VectorSupport.preferredByteLanes() < 64) {
            assertFoldedRun(holmes, "holme", 0, 0, 0, 3);
            assertFoldedRun(watson, "wat", 0, 0, 0, 2);
            assertFoldedRun(works, "wor", 0, 0, 0, 2);
        }
        else {
            for (CompiledPattern compiled : List.of(holmes, watson, works)) {
                assertThat(compiled.forwardProgramForDiagnostics().canPrefixAccel()).as(compiled.pattern().toStringUtf8()).isFalse();
            }
        }
        for (String pattern : List.of("(?i)this", "(?i)self", "(?i)class", "(?i)response")) {
            assertThat(TrinoRegexp.compile(Slices.utf8Slice(pattern)).re2().forwardProgramForDiagnostics().canPrefixAccel()).as(pattern).isFalse();
        }
        // In Trino, ffi is also the ffi ligature, the ff ligature and i, or f and the fi ligature.
        // The first character outside ASCII ends the runs, read in the folded literal, where the
        // Kelvin sign and the long s are k and s and take the leads k and s take.
        assertFoldedRun(TrinoRegexp.compile(Slices.utf8Slice("(?i)affidavit")).re2(), "davit", 4, 5, 0, 2);
        assertThat(TrinoRegexp.compile(Slices.utf8Slice("(?i)\u00E9clair")).re2().forwardProgramForDiagnostics().canPrefixAccel()).isFalse();
        assertFoldedRun(TrinoRegexp.compile(Slices.utf8Slice("(?i)\u212Aworld")).re2(), "world", 1, 3, 0, 4);
        assertFoldedRun(TrinoRegexp.compile(Slices.utf8Slice("(?i)\u017Fworld")).re2(), "world", 1, 2, 0, 4);
    }

    @Test
    public void testFoldedRunBehindVariableLeadFindsEveryMatch()
    {
        // The anchored searches of the reference never scan for the run, so they judge every
        // start the unanchored scan skips.
        List<CompiledPattern> patterns = List.of(
                Re2.compile(Slices.utf8Slice("(?i)Sherlock Holmes")),
                RustRegexp.compile(Slices.utf8Slice("Sherlock Holmes"), RustRegexp.Options.defaults().setCaseInsensitive(true)),
                Re2.compile(Slices.utf8Slice("(?i)kiss the sky")),
                RustRegexp.compile(Slices.utf8Slice("kiss the sky"), RustRegexp.Options.defaults().setCaseInsensitive(true)),
                // Trino literals spelled with the Kelvin sign and the long s, whose run lies
                // behind a lead that takes any spelling of k or s.
                TrinoRegexp.compile(Slices.utf8Slice("(?i)\u212Aworld")).re2(),
                TrinoRegexp.compile(Slices.utf8Slice("(?i)\u017Fworld")).re2());
        List<String> texts = new ArrayList<>();
        texts.addAll(foldedRunTexts(List.of("Sherlock Holmes", "\u017Fherloc\u212A HOLME\u017F", "SHERLOCK holmes"), "Xherlock Holmes"));
        texts.addAll(foldedRunTexts(List.of("kiss the sky", "\u212Ai\u017F\u017F THE \u017F\u212Ay", "KISS the SKY"), "kis the sky"));
        texts.addAll(foldedRunTexts(List.of("\u212AWORLD", "kworld", "\u017Fworld", "SWorld"), "xworld"));
        for (CompiledPattern pattern : patterns) {
            assertThat(pattern.forwardProgramForDiagnostics().prefixAccelMaximumLead()).as(pattern.pattern().toStringUtf8()).isPositive();
            RegexpMatcher anchored = pattern.matcher(Slices.EMPTY_SLICE);
            for (String text : texts) {
                Slice input = Slices.utf8Slice(text);
                List<int[]> expected = new ArrayList<>();
                for (int start = 0; start < input.length(); start++) {
                    if (anchored.reset(input, start, input.length()).lookingAt()) {
                        expected.add(new int[] {start, anchored.end()});
                        start = anchored.end() - 1;
                    }
                }
                RegexpMatcher matcher = pattern.matcher(input);
                for (int[] match : expected) {
                    assertThat(matcher.find()).as("%s in %s", pattern.pattern().toStringUtf8(), text).isTrue();
                    assertThat(new int[] {matcher.start(), matcher.end()}).as("%s in %s", pattern.pattern().toStringUtf8(), text).containsExactly(match);
                }
                assertThat(matcher.find()).as("%s in %s", pattern.pattern().toStringUtf8(), text).isFalse();
                assertThat(pattern.count(input)).as("%s in %s", pattern.pattern().toStringUtf8(), text).isEqualTo(expected.size());
            }
        }
    }

    @Test
    public void testFoldedRunBehindVariableLeadScansOncePerMatch()
    {
        // The scan for ` holme` steps back by the widest lead, three bytes before an ASCII
        // match, and the DFA returns to its start state at each of them. A scan from any of
        // them would find the same run, so a count runs the scan once per match and once more to
        // find no further match.
        String text = "filler text, Sherlock Holmes, ".repeat(100);
        for (CompiledPattern pattern : List.of(
                Re2.compile(Slices.utf8Slice("(?i)Sherlock Holmes")),
                TrinoRegexp.compile(Slices.utf8Slice("(?i)Sherlock Holmes")).re2())) {
            Prog program = pattern.forwardProgramForDiagnostics();
            assertThat(program.prefixAccelMaximumLead()).isGreaterThan(program.prefixAccelMinimumLead());
            assertThat(pattern.count(Slices.utf8Slice(text))).isEqualTo(100);
            assertThat(program.getCachedDfa(Dfa.DfaInstance.Kind.FIRST_MATCH).prefixRunScanCount()).isEqualTo(101);
        }
    }

    @Test
    public void testLeadingFoldedRunKeepsFilteredCandidateCursor()
    {
        // Every match of Trino's (?i)think and (?i)Holmes starts with its folded run, and a
        // first-match DFA whose start bytes carry a start literal filter keeps them beside the run.
        // A find loop verifies candidates from them there, as think's do with the Vector API, which
        // yields each match's start without a reverse pass; with 64-byte vectors there is no run
        // and the start bytes serve as before. Holmes's start bytes carry no filter, so its find
        // loop takes the run. The run of (?i)Sherlock Holmes lies behind a lead, so its DFA has no
        // start bytes to verify.
        String filler = "filler text, ".repeat(100);
        Slice text = Slices.utf8Slice(filler + "I THINK " + filler + "Holmes thinks " + filler + "Sherlock HOLMES " + filler);
        assertCandidateCursorFinds(TrinoRegexp.compile(Slices.utf8Slice("(?i)think")).re2(), text, 2, VectorSupport.isAvailable());
        CompiledPattern holmes = TrinoRegexp.compile(Slices.utf8Slice("(?i)Holmes")).re2();
        if (holmes.forwardProgramForDiagnostics().canPrefixAccel()) {
            assertCandidateCursorFinds(holmes, text, 2, false);
        }
        assertCandidateCursorFinds(TrinoRegexp.compile(Slices.utf8Slice("(?i)Sherlock Holmes")).re2(), text, 1, false);

        // Only the first-match DFA whose start bytes carry the filter keeps and charges the start
        // tables; the run takes their place in every other DFA, which would never read them. So
        // think keeps them in its first-match DFA alone, with the Vector API, and Holmes in none.
        // With 64-byte vectors neither word has a run, as above, and the tables serve as before.
        if (!VectorSupport.isAvailable() || VectorSupport.preferredByteLanes() < 64) {
            Map<String, List<Dfa.DfaInstance.Kind>> tableKinds = Map.of(
                    "(?i)think", VectorSupport.isAvailable() ? List.of(Dfa.DfaInstance.Kind.FIRST_MATCH) : List.of(),
                    "(?i)Holmes", List.of());
            for (Map.Entry<String, List<Dfa.DfaInstance.Kind>> entry : tableKinds.entrySet()) {
                Prog program = TrinoRegexp.compile(Slices.utf8Slice(entry.getKey())).re2().forwardProgramForDiagnostics();
                assertThat(program.prefixRunStartsEveryMatch()).as(entry.getKey()).isTrue();
                for (Dfa.DfaInstance.Kind kind : Dfa.DfaInstance.Kind.values()) {
                    assertThat(Dfa.DfaInstance.initializationMemory(program, kind) > Dfa.DfaInstance.minimumMemory(program, kind))
                            .as("%s %s start tables", entry.getKey(), kind)
                            .isEqualTo(entry.getValue().contains(kind));
                }
            }
        }
    }

    @Test
    public void testCompiledProgramsInBothEncodings()
    {
        Re2.Options utf8Json = Re2.Options.defaults().setByteFrequencies(JSON_RECORDS);
        Re2.Options latin1Json = Re2.Options.latin1().setByteFrequencies(JSON_RECORDS);
        Re2 utf8 = Re2.compile(Slices.utf8Slice("svc1://(\\w+)"), utf8Json);
        assertThat(utf8.forwardProgramForDiagnostics().canPrefixAccel()).isTrue();
        assertThat(utf8.forwardProgramForDiagnostics().prefixAccelStrategy(4_096)).isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(utf8.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(1);
        Re2 latin1 = Re2.compile(Slices.utf8Slice("svc1://(\\w+)"), latin1Json);
        assertThat(latin1.forwardProgramForDiagnostics().canPrefixAccel()).isTrue();
        assertThat(latin1.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(1);

        // A Latin-1 pattern is Latin-1 text, so ï is one byte there and two in UTF-8. The sample
        // lacks Latin-1 ï and the trailing UTF-8 byte of ï, though the UTF-8 lead byte it shares
        // with é is common, so the probe moves to the last byte of ï, at a different offset.
        Re2 utf8Accent = Re2.compile(Slices.utf8Slice("naïve=(\\w+)"), utf8Json);
        assertThat(utf8Accent.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(3);
        Re2 latin1Accent = Re2.compile(latin1Slice("naïve=(\\w+)"), latin1Json);
        assertThat(latin1Accent.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(2);

        assertThat(Re2.compile(Slices.utf8Slice("https://(\\S+)"), utf8Json).forwardProgramForDiagnostics().prefixAccelProbeOffset()).isZero();

        // Default options keep first-byte scanning.
        for (Re2.Options options : List.of(Re2.Options.defaults(), Re2.Options.latin1())) {
            Re2 service = Re2.compile(Slices.utf8Slice("svc1://(\\w+)"), options);
            assertThat(service.forwardProgramForDiagnostics().canPrefixAccel()).isTrue();
            assertThat(service.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isZero();
        }

        // A distribution in which punctuation is rare probes the colon.
        for (Re2.Options options : List.of(Re2.Options.defaults(), Re2.Options.latin1())) {
            Re2 url = Re2.compile(Slices.utf8Slice("https://(\\S+)"), options.setByteFrequencies(RARE_NON_LETTERS));
            assertThat(url.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(5);
        }
    }

    @Test
    public void testRangeBoundaries()
    {
        for (String value : LITERALS) {
            byte[] literal = value.getBytes(UTF_8);
            Prog program = configuredProgram(literal, false, JSON_RECORDS);
            for (int backingOffset : new int[] {0, 3}) {
                // An occurrence at the very start of the range puts the probe byte at
                // offset + probe.
                assertMatchAt(program, literal, 64, backingOffset, 0);
                assertMatchAt(program, literal, 64, backingOffset, 1);
                assertMatchAt(program, literal, 64, backingOffset, 64 - literal.length);
                assertMatchAt(program, literal, 64, backingOffset, 64 - literal.length - 1);
                // A haystack exactly as long as the prefix.
                assertMatchAt(program, literal, literal.length, backingOffset, 0);
                assertNoMatch(program, literal.length, backingOffset);
                assertNoMatch(program, literal.length - 1, backingOffset);
            }
        }
    }

    @Test
    public void testOccurrencesOutsideRange()
    {
        for (String value : LITERALS) {
            byte[] literal = value.getBytes(UTF_8);
            Prog program = configuredProgram(literal, false, JSON_RECORDS);
            int probe = program.prefixAccelProbeOffset();
            byte[] data = new byte[64];
            Arrays.fill(data, (byte) '#');
            // An occurrence starting one byte before the range has its probe byte, when that is
            // not the first byte, inside the range; no candidate may start before the range.
            System.arraycopy(literal, 0, data, 7, literal.length);
            assertThat(program.prefixAccel(data, 8, 40)).as(value).isEqualTo(-1);
            // An occurrence ending one byte past the range end.
            assertThat(program.prefixAccel(data, 0, 6 + literal.length)).as(value).isEqualTo(-1);
            assertThat(program.prefixAccel(data, 0, 7 + literal.length)).as(value).isEqualTo(7);
            // A lone probe byte before the range, followed by an occurrence inside it.
            Arrays.fill(data, (byte) '#');
            data[9] = literal[probe];
            System.arraycopy(literal, 0, data, 20, literal.length);
            assertThat(program.prefixAccel(data, 10, 50)).as(value).isEqualTo(20);
        }
    }

    @Test
    public void testOverlappingSelfSimilarLiterals()
    {
        assertThat(search("aab", "aaab", 0)).isEqualTo(1);
        assertThat(search("aab", "aaaaaab", 0)).isEqualTo(4);
        assertThat(search("abab", "ababab", 0)).isZero();
        assertThat(search("abab", "ababab", 1)).isEqualTo(2);
        assertThat(search("abab", "abaabab", 0)).isEqualTo(3);
        assertThat(search("aababc", "aabaababcaababc", 0)).isEqualTo(3);

        // Exact-literal count advances past each match, so overlapping occurrences count once.
        Re2.Options jsonRecords = Re2.Options.defaults().setByteFrequencies(JSON_RECORDS);
        assertThat(Re2.compile(Slices.utf8Slice("abab"), jsonRecords).count(Slices.utf8Slice("abababab"))).isEqualTo(2);
        assertThat(Re2.compile(Slices.utf8Slice("aab"), jsonRecords).count(Slices.utf8Slice("aaabaabxaab"))).isEqualTo(3);
    }

    @Test
    public void testMultipleMatchesInBothEncodings()
    {
        String text = "ts=1 user=alice x user= user=bob user=user=carol svc1://h/ svc1:/ svc1://";
        List<Re2.Options> optionsList = List.of(
                Re2.Options.defaults().setByteFrequencies(JSON_RECORDS),
                Re2.Options.latin1().setByteFrequencies(JSON_RECORDS));
        for (Re2.Options options : optionsList) {
            assertMatches(Re2.compile(Slices.utf8Slice("user=(\\w+)"), options), text, "user=alice", "user=bob", "user=user");
            assertMatches(Re2.compile(Slices.utf8Slice("svc1://"), options), text, "svc1://", "svc1://");
            assertThat(Re2.compile(Slices.utf8Slice("user="), options).count(Slices.utf8Slice(text))).isEqualTo(5);
            assertThat(Re2.compile(Slices.utf8Slice("user=(\\w+)"), options).count(Slices.utf8Slice(text))).isEqualTo(3);
        }

        // The rare-non-letters distribution moves the probe onto é, one byte in Latin-1 and two
        // in UTF-8.
        byte[] latin1Text = "x café=1 cafe=2 café=".getBytes(ISO_8859_1);
        Re2 latin1 = Re2.compile(latin1Slice("café=(\\w*)"), Re2.Options.latin1().setByteFrequencies(RARE_NON_LETTERS));
        assertThat(latin1.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(3);
        assertMatches(latin1, Slices.wrappedBuffer(latin1Text), List.of(new int[] {2, 8}, new int[] {16, 21}));
        byte[] utf8Text = "x café=1 cafe=2 café=".getBytes(UTF_8);
        Re2 utf8 = Re2.compile(Slices.utf8Slice("café=(\\w*)"), Re2.Options.defaults().setByteFrequencies(RARE_NON_LETTERS));
        assertThat(utf8.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(3);
        assertMatches(utf8, Slices.wrappedBuffer(utf8Text), List.of(new int[] {2, 9}, new int[] {17, 23}));
    }

    @Test
    public void testPrefixAccelMatchesReference()
    {
        Random random = new Random(17);
        boolean firstByteProbe = false;
        boolean letterProbe = false;
        boolean asciiNonLetterProbe = false;
        boolean nonAsciiProbe = false;
        for (ByteFrequencies frequencies : List.of(JSON_RECORDS, RARE_NON_LETTERS)) {
            for (String value : LITERALS) {
                byte[] literal = value.getBytes(UTF_8);
                Prog program = configuredProgram(literal, false, frequencies);
                // A first-byte probe and a later probe run separate scan loops.
                int probe = program.prefixAccelProbeOffset();
                firstByteProbe |= probe == 0;
                letterProbe |= probe > 0 && Character.isLetter(literal[probe]);
                asciiNonLetterProbe |= probe > 0 && literal[probe] >= 0 && !Character.isLetter(literal[probe]);
                nonAsciiProbe |= probe > 0 && literal[probe] < 0;
                // Text drawn from the literal's own bytes produces dense partial and overlapping
                // occurrences around the probe.
                byte[] alphabet = (value + "#").getBytes(UTF_8);
                for (int iteration = 0; iteration < 1_000; iteration++) {
                    byte[] data = new byte[random.nextInt(600) + 8];
                    for (int index = 0; index < data.length; index++) {
                        data[index] = random.nextInt(8) == 0 ? (byte) random.nextInt(256) : alphabet[random.nextInt(alphabet.length)];
                    }
                    if (data.length >= literal.length && random.nextBoolean()) {
                        System.arraycopy(literal, 0, data, random.nextInt(data.length - literal.length + 1), literal.length);
                    }
                    int offset = random.nextInt(4);
                    int length = data.length - offset - random.nextInt(4);
                    assertThat(program.prefixAccel(data, offset, length))
                            .as("%s at offset %s length %s", value, offset, length)
                            .isEqualTo(referenceSearch(data, offset, length, literal));
                }
            }
        }
        assertThat(firstByteProbe).isTrue();
        assertThat(letterProbe).isTrue();
        assertThat(asciiNonLetterProbe).isTrue();
        assertThat(nonAsciiProbe).isTrue();
    }

    @Test
    @Timeout(30)
    public void testFirstByteScanStaysLinear()
    {
        // In 16 MiB of the prefix's first byte every position is a candidate that matches half of
        // a long prefix, so a first-byte scan that never hands off to KMP compares about 10^12
        // bytes. The handoff diagnostics start in the budgeted continuation, so only the timeout
        // guards the handoff from the first-byte loop of prefixAccel.
        String half = "a".repeat(50_000);
        byte[] prefix = (half + "b" + half).getBytes(UTF_8);
        byte[] data = new byte[(16 << 20) + prefix.length];
        Arrays.fill(data, (byte) 'a');
        System.arraycopy(prefix, 0, data, data.length - prefix.length, prefix.length);
        Prog program = configuredProgram(prefix, false, ByteFrequencies.uniform());

        // With vector scans disabled, such as with eight preferred byte lanes, the first-byte loop
        // runs here.
        Prog.PrefixAccelStrategy strategy = VectorSupport.isAvailable() ? Prog.PrefixAccelStrategy.FUSED_VECTOR : Prog.PrefixAccelStrategy.REPEATED_BYTE;
        assertThat(program.prefixAccelStrategy(data.length)).isEqualTo(strategy);
        assertThat(program.prefixAccelProbeOffset()).isZero();
        assertThat(program.prefixAccel(data, 0, data.length)).isEqualTo(data.length - prefix.length);
    }

    @Test
    public void testPublicFindMatchesReference()
    {
        Random random = new Random(29);
        List<Re2.Options> optionsList = List.of(
                Re2.Options.defaults(),
                Re2.Options.latin1(),
                Re2.Options.defaults().setByteFrequencies(RARE_NON_LETTERS),
                Re2.Options.latin1().setByteFrequencies(RARE_NON_LETTERS));
        boolean asciiNonLetterProbe = false;
        boolean nonAsciiProbe = false;
        boolean trinoProbe = false;
        for (String value : List.of("svc1://", "content-type:", "user=", "error: ", "café=", "aab", "abab", "http")) {
            for (Re2.Options options : optionsList) {
                Re2 pattern = Re2.compile(Slices.utf8Slice(Re2.quote(Slices.utf8Slice(value)).toStringUtf8() + "[0-9]*"), options);
                byte[] literal = value.getBytes(UTF_8);
                int probe = pattern.forwardProgramForDiagnostics().prefixAccelProbeOffset();
                asciiNonLetterProbe |= probe > 0 && literal[probe] >= 0 && !Character.isLetter(literal[probe]);
                nonAsciiProbe |= probe > 0 && literal[probe] < 0;
                // A Trino pattern of the bare literal plans the exact-literal search.
                TrinoRegexp trino = TrinoRegexp.compile(Slices.utf8Slice(value), TrinoRegexp.Options.defaults().setByteFrequencies(options.byteFrequencies()));
                assertThat(trino.re2().hasExactLiteralSpan()).isTrue();
                assertThat(shape(trino.re2())).isEqualTo(CompiledPattern.Shape.EXACT_LITERAL);
                assertThat(trino.re2().forwardProgramForDiagnostics().prefixAccelProbeOffset()).as(value).isEqualTo(probe);
                assertThat(trino.re2().exactLiteralSpanUsesPrefixScan(63)).as(value).isEqualTo(probe > 0);
                assertThat(trino.re2().exactLiteralSpanUsesPrefixScan(64)).as(value).isTrue();
                trinoProbe |= probe > 0;
                byte[] alphabet = (value + "0123").getBytes(UTF_8);
                for (int iteration = 0; iteration < 200; iteration++) {
                    byte[] data = new byte[random.nextInt(300)];
                    for (int index = 0; index < data.length; index++) {
                        data[index] = alphabet[random.nextInt(alphabet.length)];
                    }
                    if (data.length >= literal.length && random.nextBoolean()) {
                        System.arraycopy(literal, 0, data, random.nextInt(data.length - literal.length + 1), literal.length);
                    }
                    Slice input = Slices.wrappedBuffer(data);
                    List<int[]> expected = referenceMatches(data, literal, true);
                    assertMatches(pattern, input, expected);
                    assertThat(pattern.count(input)).isEqualTo(expected.size());
                    List<int[]> literalMatches = referenceMatches(data, literal, false);
                    assertThat(trino.count(input)).isEqualTo(literalMatches.size());
                    assertThat(trino.replace(input, Slices.EMPTY_SLICE)).isEqualTo(withoutMatches(data, literalMatches));
                }
            }
        }
        assertThat(asciiNonLetterProbe).isTrue();
        assertThat(nonAsciiProbe).isTrue();
        assertThat(trinoProbe).isTrue();
    }

    @Test
    public void testLogLiteralProbes()
    {
        // Literal-led patterns over application and access log lines, where common letters stop a
        // first-byte scan every few bytes, each compiled with the distribution learned from lines
        // without any of the literals. SERVICE and TOKEN probe a rarer letter than their first
        // byte; the rest keep it: USER and ERROR have no later byte four times rarer, GET, URL, and
        // HTTPS begin with their rarest byte, and HTTPS searches lines dense with slashes, the
        // byte a punctuation probe would choose. The RE2 and Trino results, the DFA's prefix
        // scan, and the Trino plan's leading-literal probe agree on every line shape.
        ByteFrequencies frequencies = logBackgroundFrequencies();
        for (LogWorkload workload : LogWorkload.values()) {
            Slice expression = Slices.utf8Slice(workload.expression);
            Re2 re2 = Re2.compile(expression, Re2.Options.defaults().setByteFrequencies(frequencies));
            Prog program = re2.forwardProgramForDiagnostics();
            TrinoRegexp trino = TrinoRegexp.compile(expression, TrinoRegexp.Options.defaults().setByteFrequencies(frequencies));
            assertThat(trino.re2().usesScanPlanForDiagnostics()).as(workload.name()).isTrue();
            ParseResult parsed = TrinoRegexpParser.parse(expression, Regexp.LIKE_PERL);
            ScanPlan plan = ScanPlan.analyze(parsed.regexp(), parsed.capturingGroupCount(), false, parsed.caseFolding(), frequencies);
            assertThat(plan.leadingLiteralProbeOffsetForDiagnostics()).as(workload.name()).isEqualTo(workload.probeOffset);
            for (boolean everyLine : new boolean[] {false, true}) {
                String description = workload + (everyLine ? " every line" : " late match");
                Slice input = logLines(workload, everyLine, 65_536);
                long lines = input.toStringUtf8().chars().filter(character -> character == '\n').count();
                long expectedCount = everyLine ? lines : 1;
                Prog.PrefixAccelStrategy expectedStrategy = workload.probeOffset == 0 && program.usesVectorForSingleBytePrefix(input.length())
                        ? Prog.PrefixAccelStrategy.FUSED_VECTOR
                        : Prog.PrefixAccelStrategy.REPEATED_BYTE;
                assertThat(program.canPrefixAccel()).as(description).isTrue();
                assertThat(program.prefixAccelStrategy(input.length())).as(description).isEqualTo(expectedStrategy);
                assertThat(program.prefixAccelProbeOffset()).as(description).isEqualTo(workload.probeOffset);
                assertThat(re2.find(input)).as(description).isTrue();
                assertThat(re2.count(input)).as(description).isEqualTo(expectedCount);
                assertThat(trino.contains(input)).as(description).isTrue();
                assertThat(trino.count(input)).as(description).isEqualTo(expectedCount);
                assertThat(Dfa.search(program, input, false, Prog.MatchKind.FIRST_MATCH, true)).as(description).isPositive();
            }
        }

        // An input under 1 KiB keeps the repeated first-byte scan even with the Vector API.
        Re2 user = Re2.compile(Slices.utf8Slice(LogWorkload.USER.expression), Re2.Options.defaults().setByteFrequencies(frequencies));
        Slice shortInput = logLines(LogWorkload.USER, true, 128);
        assertThat(user.forwardProgramForDiagnostics().prefixAccelStrategy(128)).isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(user.count(shortInput)).isEqualTo(shortInput.toStringUtf8().chars().filter(character -> character == '\n').count());
    }

    @Test
    public void testExactStrategyCutoff()
    {
        Prog program = configuredProgram(PREFIX, false);

        Prog.PrefixAccelStrategy expectedStrategy = VectorSupport.isAvailable() ? Prog.PrefixAccelStrategy.FUSED_VECTOR : Prog.PrefixAccelStrategy.FUSED_SWAR;
        assertThat(program.prefixAccelStrategy(64)).isEqualTo(Prog.PrefixAccelStrategy.FUSED_SWAR);
        assertThat(program.prefixAccelStrategy(1_023)).isEqualTo(Prog.PrefixAccelStrategy.FUSED_SWAR);
        assertThat(program.prefixAccelStrategy(1_024)).isEqualTo(expectedStrategy);
        assertThat(program.prefixAccelStrategy(1_025)).isEqualTo(expectedStrategy);

        // An ASCII prefix scans for a repeated byte below the cutoff.
        Prog asciiProgram = configuredProgram("Sherlock Holmes".getBytes(UTF_8), false);
        assertThat(asciiProgram.prefixAccelStrategy(1_023)).isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(asciiProgram.prefixAccelStrategy(1_024)).isEqualTo(VectorSupport.isAvailable() ? Prog.PrefixAccelStrategy.FUSED_VECTOR : Prog.PrefixAccelStrategy.REPEATED_BYTE);

        for (int length : new int[] {1_023, 1_024, 1_025}) {
            assertMatchAt(program, PREFIX, length, 7, 0);
            assertMatchAt(program, PREFIX, length, 7, length - PREFIX.length);
            assertNoMatch(program, length, 7);
        }
    }

    @Test
    public void testSingleByteStrategyCutoff()
    {
        Prog program = configuredProgram(new byte[] {'A'}, false);

        assertThat(program.usesVectorForSingleBytePrefix(1_023)).isFalse();
        assertThat(program.usesVectorForSingleBytePrefix(1_024)).isEqualTo(VectorSupport.isAvailable());
        assertThat(program.usesVectorForSingleBytePrefix(1_025)).isEqualTo(VectorSupport.isAvailable());
    }

    @Test
    public void testFoldCaseStrategyCutoff()
    {
        Prog program = configuredProgram("sherlock".getBytes(UTF_8), true);

        assertThat(program.usesVectorForFoldCasePrefix(1_023)).isFalse();
        assertThat(program.usesVectorForFoldCasePrefix(1_024)).isEqualTo(VectorSupport.isAvailable());
        assertThat(program.usesVectorForFoldCasePrefix(1_025)).isEqualTo(VectorSupport.isAvailable());
        // A single folded byte takes the single-byte search, not the pair scans: SWAR below the
        // cutoff and the vector byte-set search from it. Each case of a letter, and a non-letter,
        // is found at position 70 and at the search's last byte, which in 1,087 bytes lies in the
        // scalar tail at every vector width. A NUL, and a non-letter's other case bit, planted
        // before each must not match.
        assertThat(configuredProgram(new byte[] {'s'}, true).usesVectorForFoldCasePrefix(4_096)).isFalse();
        for (String prefix : List.of("q", "@")) {
            Prog oneByte = configuredProgram(prefix.getBytes(UTF_8), true);
            String otherCase = prefix.toUpperCase(Locale.ROOT);
            boolean letter = !otherCase.equals(prefix);
            List<String> values = letter ? List.of(prefix, otherCase) : List.of(prefix);
            byte[] decoys = letter ? new byte[] {0} : new byte[] {0, (byte) (prefix.charAt(0) ^ 0x20)};
            for (int length : new int[] {1_023, 1_024, 1_087}) {
                for (String value : values) {
                    assertMatchAt(oneByte, value.getBytes(UTF_8), decoys, length, 7, 70);
                    assertMatchAt(oneByte, value.getBytes(UTF_8), decoys, length, 7, length - 1);
                }
                assertNoMatch(oneByte, decoys, length, 7, 70, length - 1);
            }
        }
    }

    @Test
    public void testVectorLaneAndTailBoundaries()
    {
        // Occurrences at and straddling the edges of 16, 32, and 64-byte blocks, which cover every
        // preferred vector width the scan uses, and at the end of the text, for a prefix that pairs
        // a continuation byte, one that pairs adjacent bytes, and one that pairs its first and last.
        for (byte[] prefix : List.of(PREFIX, "aeaeaeaeae".getBytes(UTF_8), "Sherlock Holmes".getBytes(UTF_8))) {
            Prog program = configuredProgram(prefix, false);
            int length = 1_024 + (2 * 64) + prefix.length;
            for (int blockSize : new int[] {16, 32, 64}) {
                for (int position : new int[] {
                        blockSize - 1,
                        blockSize,
                        blockSize + 1,
                        blockSize - (prefix.length / 2),
                        (2 * blockSize) - 1,
                        2 * blockSize,
                        length - prefix.length,
                }) {
                    assertMatchAt(program, prefix, length, blockSize - 1, position);
                }
            }
        }
    }

    @Test
    public void testPeriodicPrefixPairsAdjacentBytes()
    {
        // A periodic prefix pairs the first two adjacent bytes that differ.
        assertThat(configuredProgram("aeaeaeaeae".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(0, 1);
        assertThat(configuredProgram("abab".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(0, 1);
        assertThat(configuredProgram("aabaab".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(1, 2);
        // A periodic prefix led by a multibyte character starts at that character's last byte.
        assertThat(configuredProgram("éé".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(1, 2);
        // Other prefixes keep the pair with the last byte: a period longer than half the prefix,
        // no period, and one repeated byte, which has no adjacent bytes that differ.
        assertThat(configuredProgram("abcab".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(0, 4);
        assertThat(configuredProgram("Sherlock Holmes".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(0, 14);
        assertThat(configuredProgram("aaaa".getBytes(UTF_8), false).fusedProbeOffsetsForDiagnostics()).containsExactly(0, 3);
        assertThat(configuredProgram(PREFIX, false).fusedProbeOffsetsForDiagnostics()).containsExactly(1, PREFIX.length - 1);
    }

    @Test
    public void testLongSearchesMatchReference()
    {
        // Text drawn from each prefix's own bytes holds dense candidates that fail at every
        // length. The prefix scan and the literal search behind a leading assertion share the pair
        // choice.
        Random random = new Random(41);
        for (String value : List.of("aeaeaeaeae", "aabaab", "abcab", "aaaa", "ab", "abc", "éé", "Sherlock Holmes", "Шерлок", "Шx")) {
            byte[] prefix = value.getBytes(UTF_8);
            Prog program = configuredProgram(prefix, false);
            LiteralSearchKernel literalSearch = new LiteralSearchKernel(Slices.wrappedBuffer(prefix));
            byte[] alphabet = (value + "x").getBytes(UTF_8);
            for (int iteration = 0; iteration < 200; iteration++) {
                byte[] data = new byte[1_030 + random.nextInt(1_024)];
                for (int index = 0; index < data.length; index++) {
                    data[index] = alphabet[random.nextInt(alphabet.length)];
                }
                if (random.nextBoolean()) {
                    System.arraycopy(prefix, 0, data, random.nextInt(data.length - prefix.length + 1), prefix.length);
                }
                int offset = random.nextInt(4);
                int length = data.length - offset - random.nextInt(4);
                int expected = referenceSearch(data, offset, length, prefix);
                assertThat(program.prefixAccel(data, offset, length)).as("%s iteration %s at offset %s length %s", value, iteration, offset, length).isEqualTo(expected);
                assertThat(Prog.findLiteral(data, offset, length, prefix, literalSearch)).as("%s iteration %s at offset %s length %s", value, iteration, offset, length).isEqualTo(expected);
                if (VectorSupport.isAvailable()) {
                    int[] pair = program.fusedProbeOffsetsForDiagnostics();
                    assertPrefixScans(data, offset, length, prefix, pair[0], pair[1], literalSearch, expected);
                }
            }
        }
    }

    @Test
    public void testPrefixScanFormsAtEveryStart()
    {
        // Each form of the vector scan alone finds the prefix at every start in windows that fill
        // arrays of PREFIX.length to PREFIX.length + 192 bytes, three 64-byte vectors past the
        // prefix, so the match lands in every lane of a full vector and at each offset of the
        // scalar tail, and a scan that reads past the window fails. Around it, every third byte is
        // the primary pair byte and every third the secondary one, placed so that no start has
        // both.
        assumeTrue(VectorSupport.isAvailable(), "requires the vector scanners");
        LiteralSearchKernel literalSearch = new LiteralSearchKernel(Slices.wrappedBuffer(PREFIX));
        int pairOffset = Prog.pairOffset(PREFIX);
        int backOffset = PREFIX.length - 1;
        assertThat((backOffset - pairOffset) % 3).isZero();
        for (int end = PREFIX.length; end <= (3 * 64) + PREFIX.length; end++) {
            byte[] filler = new byte[end];
            for (int index = 0; index < end; index++) {
                filler[index] = switch (index % 3) {
                    case 0 -> PREFIX[pairOffset];
                    case 1 -> PREFIX[backOffset];
                    default -> (byte) 'x';
                };
            }
            assertPrefixScans(filler, 0, end, PREFIX, pairOffset, backOffset, literalSearch, -1);
            for (int start = 0; start <= end - PREFIX.length; start++) {
                byte[] data = filler.clone();
                System.arraycopy(PREFIX, 0, data, start, PREFIX.length);
                assertPrefixScans(data, 0, end, PREFIX, pairOffset, backOffset, literalSearch, start);
            }
        }
    }

    @Test
    public void testDenseFalseCandidatesBeforeFinalMatch()
    {
        Prog program = configuredProgram(PREFIX, false);
        int length = 2_048;
        byte[] data = new byte[length];
        Arrays.fill(data, (byte) 'x');
        // Each start holds the bytes the pair scans test and the lead byte before them, so every
        // one is a candidate that fails at the prefix's third byte. Starts four bytes apart keep
        // each start's last byte clear of the next start's copy.
        int pairOffset = Prog.pairOffset(PREFIX);
        int backOffset = PREFIX.length - 1;
        for (int position = 0; position <= length - PREFIX.length; position += 4) {
            System.arraycopy(PREFIX, 0, data, position, pairOffset + 1);
            data[position + backOffset] = PREFIX[backOffset];
        }
        int matchPosition = length - PREFIX.length;
        System.arraycopy(PREFIX, 0, data, matchPosition, PREFIX.length);

        assertThat(program.prefixAccel(data, 0, data.length)).isEqualTo(matchPosition);
    }

    @Test
    public void testRepeatedEndpointAndLongPrefixBoundaries()
    {
        byte[] repeatedEndpointPrefix = {(byte) 0xC3, 1, 2, (byte) 0xC3};
        assertMatchAt(configuredProgram(repeatedEndpointPrefix, false), repeatedEndpointPrefix, 1_025, 1, 1_021);

        byte[] longPrefix = new byte[1_030];
        Arrays.fill(longPrefix, (byte) 0xA5);
        Prog program = configuredProgram(longPrefix, false);
        assertThat(program.prefixAccel(new byte[1_029], 0, 1_029)).isEqualTo(-1);
        assertThat(program.prefixAccel(longPrefix.clone(), 0, longPrefix.length)).isZero();
    }

    @Test
    public void testExpectedCandidateMaskForm()
    {
        // The arm64 CI build, whose runner has SVE with 16-byte vectors, sets this property, so
        // CI fails if VectorSupport there stops selecting the SVE form.
        String expected = System.getProperty("regulator.expectSve128");
        assumeTrue(expected != null, "requires regulator.expectSve128");
        assertThat(VectorSupport.SVE_128)
                .as("SVE_128 on %s with %s preferred byte lanes", System.getProperty("os.arch"), ByteVector.SPECIES_PREFERRED.length())
                .isEqualTo(Boolean.parseBoolean(expected));
    }

    @Test
    public void testMultibyteLeadPairsCharacterLastByte()
    {
        assertThat(Prog.pairOffset("Шерлок".getBytes(UTF_8))).isEqualTo(1);
        assertThat(Prog.pairOffset("福尔摩斯".getBytes(UTF_8))).isEqualTo(2);
        assertThat(Prog.pairOffset("😀x".getBytes(UTF_8))).isEqualTo(3);
        assertThat(Prog.pairOffset("Holmes".getBytes(UTF_8))).isZero();
        // The character must end before the last byte, its bytes after the lead must be
        // continuation bytes, and the first byte must be a lead byte.
        assertThat(Prog.pairOffset("Ш".getBytes(UTF_8))).isZero();
        assertThat(Prog.pairOffset(new byte[] {(byte) 0xC3, 1, 2, (byte) 0xC3})).isZero();
        assertThat(Prog.pairOffset(new byte[] {(byte) 0xA5, (byte) 0xA5, (byte) 0xA5})).isZero();

        // Lead bytes everywhere, and decoys that share the pair's two bytes but not the lead, which
        // only the comparison from each candidate's start rejects. 256 bytes runs the SWAR scan
        // and 4,096 the vector scan when it is available.
        byte[] prefix = "Шерлок".getBytes(UTF_8);
        Prog program = configuredProgram(prefix, false);
        for (int length : new int[] {256, 4_096}) {
            byte[] data = new byte[length + 5];
            for (int position = 0; position + 1 < data.length; position += 2) {
                data[position] = (byte) 0xD0;
                data[position + 1] = (byte) 0xB0;
            }
            for (int position = 0; position + prefix.length < length - 64; position += 37) {
                System.arraycopy(prefix, 0, data, position, prefix.length);
                data[position] = (byte) 0xD1;
            }
            int matchPosition = length - prefix.length;
            System.arraycopy(prefix, 0, data, matchPosition, prefix.length);
            assertThat(program.prefixAccel(data, 0, length)).isEqualTo(matchPosition);
            assertThat(program.prefixAccel(data, 0, length - 1)).isEqualTo(-1);
        }

        // The literal ends in its lead byte, so in a run of that byte a first-byte pair would find
        // a failing candidate at every byte and hand off to KMP at 64. The character's last byte,
        // 0xA8, never occurs there, so neither scan hands off.
        Prog leadRun = configuredProgram(new byte[] {(byte) 0xD0, (byte) 0xA8, (byte) 0xD0}, false);
        byte[] leads = new byte[4_096];
        Arrays.fill(leads, (byte) 0xD0);
        for (int length : new int[] {256, 4_096}) {
            assertThat(leadRun.prefixAccelKmpHandoffForDiagnostics(leads, 0, length)).isEqualTo(-1);
        }
    }

    @Test
    public void testIneligiblePrefixesStayOnExistingRoutes()
    {
        assertThat(configuredProgram(PREFIX, true).prefixAccelStrategy(4_096))
                .isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(configuredProgram(new byte[] {(byte) 0xD0}, false).prefixAccelStrategy(4_096))
                .isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
    }

    /// Asserts where, relative to the window, the scan of a window holding `lead` followed by
    /// `a`×`halfLength` `b` `a`×`halfLength` continues with KMP, and that it finds that prefix
    /// after the lead. The window starts `backingOffset` bytes into its array and is followed by
    /// five more bytes. Each `a` stands for 0xA5, a non-ASCII first byte that selects the fused
    /// scans.
    @Test
    public void testCandidateWorkBound()
    {
        // In a run of the prefix's first byte every position is a candidate that matches half the
        // prefix before it fails, so the first candidate passes LiteralSearchKernel's comparison
        // budget, and KMP finds the match after the run's candidates. Under 1 KiB, the first-byte
        // scan serves a probe at the prefix's first byte.
        String half = "a".repeat(100);
        assertCandidateWorkBound(half + "b" + half, "a".repeat(822), ByteFrequencies.uniform(), 0);
        // A probe moved to the rare '=' meets a candidate at every other position, in text that
        // alternates 'a' with '='.
        String alternating = "a=".repeat(250);
        assertCandidateWorkBound(alternating + "b=" + alternating, "a=".repeat((1 << 20) / 2), RARE_NON_LETTERS, 1);

        // The fused pair scans hand off the same way, with a vector loop from 1 KiB.
        Prog.PrefixAccelStrategy vectorStrategy = VectorSupport.isAvailable() ? Prog.PrefixAccelStrategy.FUSED_VECTOR : Prog.PrefixAccelStrategy.FUSED_SWAR;
        assertCandidateWorkBound(500, "a".repeat(1 << 20), 0, vectorStrategy, 1);
        assertCandidateWorkBound(100, "a".repeat(822), 0, Prog.PrefixAccelStrategy.FUSED_SWAR, 1);
        // From a window inside the array, KMP searches to the window's end, where the match ends.
        assertCandidateWorkBound(100, "a".repeat(822), 3, Prog.PrefixAccelStrategy.FUSED_SWAR, 1);
        // Failed candidates in the SWAR word loop and the vector loop carry their charges into
        // the scalar tail, where the budget runs out one candidate sooner than a fresh one would.
        // The vector row's 1,039 candidates leave a tail of at least 15 at every vector width, and
        // its run of 13 sits 200 bytes before the tail's run, which supplies their last bytes.
        assertCandidateWorkBound(50, "a".repeat(7) + "x".repeat(9) + "a".repeat(6), 0, Prog.PrefixAccelStrategy.FUSED_SWAR, 17);
        assertCandidateWorkBound(100, "x".repeat(824) + "a".repeat(13) + "x".repeat(187) + "a".repeat(14), 0, vectorStrategy, 1_034);
    }

    @Test
    public void testDfaResumesAfterRejectedCandidate()
    {
        SearchCase searchCase = createSearchCase();
        Prog program = compile(PATTERN);

        assertThat(program.canPrefixAccel()).isTrue();
        assertThat(program.prefixAccelStrategy(searchCase.text().length()))
                .isEqualTo(VectorSupport.isAvailable() ? Prog.PrefixAccelStrategy.FUSED_VECTOR : Prog.PrefixAccelStrategy.FUSED_SWAR);
        assertThat(Dfa.search(program, searchCase.text(), false, Prog.MatchKind.FIRST_MATCH, true))
                .isEqualTo(searchCase.matchEnd());
        assertThat(Dfa.search(program, searchCase.text(), false, Prog.MatchKind.LONGEST_MATCH, true))
                .isEqualTo(searchCase.matchEnd());
    }

    @Test
    public void testNfaWithAndWithoutCaptures()
    {
        SearchCase searchCase = createSearchCase();
        Prog program = compile(PATTERN);

        assertThat(Nfa.search(program, searchCase.text(), false, Prog.MatchKind.FIRST_MATCH, null)).isTrue();

        int[] groups = new int[4];
        assertThat(Nfa.search(program, searchCase.text(), false, Prog.MatchKind.FIRST_MATCH, groups)).isTrue();
        assertThat(groups).containsExactly(
                searchCase.matchStart(),
                searchCase.matchEnd(),
                searchCase.captureStart(),
                searchCase.matchEnd());
    }

    @Test
    public void testBitStateWithCaptures()
    {
        SearchCase searchCase = createSearchCase();
        Prog program = compile(PATTERN);
        assertThat(program.canBitState()).isTrue();

        int[] groups = new int[4];
        assertThat(BitState.search(program, searchCase.text(), false, Prog.MatchKind.FIRST_MATCH, groups)).isTrue();
        assertThat(groups).containsExactly(
                searchCase.matchStart(),
                searchCase.matchEnd(),
                searchCase.captureStart(),
                searchCase.matchEnd());
    }

    @Test
    public void testDfaCountWithRejectedCandidatesAndBackingOffset()
    {
        Prog program = compile(PATTERN);
        String body = "x".repeat(1_100) + PREFIX_TEXT + "x " + PREFIX_TEXT + "12 " + PREFIX_TEXT + "345";
        byte[] bodyBytes = body.getBytes(UTF_8);
        byte[] backing = new byte[bodyBytes.length + 11];
        System.arraycopy(bodyBytes, 0, backing, 7, bodyBytes.length);
        Slice text = Slices.wrappedBuffer(backing, 7, bodyBytes.length);

        assertThat(Dfa.countMatches(program, text, Prog.MatchKind.FIRST_MATCH)).isEqualTo(2);
        assertThat(Dfa.countMatches(program, text, Prog.MatchKind.LONGEST_MATCH)).isEqualTo(2);
    }

    @Test
    public void testPeriodicLiteralPairsAdjacentBytesInEveryLanguage()
    {
        // rebar's folly/literal-never-match-frequent literal. Every language plans it as an exact
        // literal on the prefix scan, which pairs its adjacent a and e. Each near miss holds four
        // candidates, the first failing at the literal's ninth byte, and the occurrence followed by
        // "aeae" overlaps two more.
        Slice literal = Slices.utf8Slice("aeaeaeaeae");
        Slice text = Slices.utf8Slice("aeaeaeaexe ".repeat(200) + "aeaeaeaeae" + " ae".repeat(50) + "aeaeaeaeaeaeae");
        for (Map.Entry<String, ? extends CompiledPattern> compiled : List.of(
                Map.entry("RE2", Re2.compile(literal)),
                Map.entry("Java", JavaRegexp.compile(literal)),
                Map.entry("Rust", RustRegexp.compile(literal)),
                Map.entry("Rust bytes", RustRegexp.compile(literal, RustRegexp.Options.bytes())),
                Map.entry("Trino", TrinoRegexp.compile(literal).re2()))) {
            CompiledPattern pattern = compiled.getValue();
            assertThat(pattern.forwardProgramForDiagnostics().fusedProbeOffsetsForDiagnostics()).as(compiled.getKey()).containsExactly(0, 1);
            assertThat(pattern.count(text)).as(compiled.getKey()).isEqualTo(2);
        }
    }

    @Test
    public void testSharedShortPrefixEnginesAndCaptures()
    {
        // The prefix "fn " is followed by neither alternative before the match. The DFA, the Pike
        // VM, and BitState skip from it to the match, and the Pike VM and BitState capture the
        // alternative's group.
        String pattern = "fn is_(\\w+)|fn as_(\\w+)";
        Prog program = compile(pattern);
        String lead = "fn new() fx is_ fn ais_ ".repeat(50);
        Slice text = Slices.utf8Slice(lead + "fn as_x1 fn is_y");
        int matchStart = lead.length();

        assertThat(Dfa.search(program, text, false, Prog.MatchKind.FIRST_MATCH, true)).isEqualTo(matchStart + 8);
        assertThat(Dfa.search(program, text, false, Prog.MatchKind.LONGEST_MATCH, true)).isEqualTo(matchStart + 8);
        assertThat(Dfa.countMatches(program, text, Prog.MatchKind.FIRST_MATCH)).isEqualTo(2);
        int[] expectedGroups = {matchStart, matchStart + 8, -1, -1, matchStart + 6, matchStart + 8};
        int[] groups = new int[6];
        assertThat(Nfa.search(program, text, false, Prog.MatchKind.FIRST_MATCH, groups)).isTrue();
        assertThat(groups).containsExactly(expectedGroups);
        groups = new int[6];
        assertThat(BitState.search(program, text, false, Prog.MatchKind.FIRST_MATCH, groups)).isTrue();
        assertThat(groups).containsExactly(expectedGroups);
    }

    @Test
    public void testSharedShortPrefixMatchesJdkInEveryLanguage()
    {
        // Text of the literals, their prefixes and pair-sharing decoys, and filler, in windows
        // inside a larger array. Each language's matcher finds the JDK's matches and groups, and
        // the DFA's count finds as many matches. The JDK is the oracle because an unanchored NFA
        // search over these windows calls the same prefix scan.
        List<String> fragments = List.of("fn is_", "fn as_", "fn is", "fn as", "fn ", "fx is_", "fn i_s_", "f", "_", "s_", "x", "1", " ", "\n");
        Random random = new Random(11);
        for (String pattern : List.of("fn is_(\\w+)|fn as_(\\w+)", "fn (is)e|fn (as)", "fn is_|fn as_|fn os_x\\d+")) {
            Prog program = compile(pattern);
            Pattern oracle = Pattern.compile(pattern);
            List<CompiledPattern> languages = List.of(
                    Re2.compile(Slices.utf8Slice(pattern), Re2.Options.defaults()),
                    JavaRegexp.compile(Slices.utf8Slice(pattern)),
                    RustRegexp.compile(Slices.utf8Slice(pattern)),
                    TrinoRegexp.compile(Slices.utf8Slice(pattern)).re2());
            for (int trial = 0; trial < 20; trial++) {
                StringBuilder body = new StringBuilder();
                int length = 1_024 + random.nextInt(4 * 1_024);
                while (body.length() < length) {
                    body.append(fragments.get(random.nextInt(fragments.size())));
                }
                byte[] bodyBytes = body.toString().getBytes(US_ASCII);
                int backingOffset = random.nextInt(8);
                byte[] backing = new byte[backingOffset + bodyBytes.length + 8];
                Arrays.fill(backing, (byte) '_');
                System.arraycopy(bodyBytes, 0, backing, backingOffset, bodyBytes.length);
                Slice text = Slices.wrappedBuffer(backing, backingOffset, bodyBytes.length);

                List<List<Integer>> expected = new ArrayList<>();
                Matcher oracleMatcher = oracle.matcher(body);
                while (oracleMatcher.find()) {
                    List<Integer> spans = new ArrayList<>();
                    for (int group = 0; group <= oracleMatcher.groupCount(); group++) {
                        spans.add(oracleMatcher.start(group));
                        spans.add(oracleMatcher.end(group));
                    }
                    expected.add(spans);
                }
                assertThat(Dfa.countMatches(program, text, Prog.MatchKind.FIRST_MATCH)).as(pattern).isEqualTo(expected.size());
                for (CompiledPattern language : languages) {
                    RegexpMatcher matcher = language.matcher(text);
                    List<List<Integer>> actual = new ArrayList<>();
                    while (matcher.find()) {
                        List<Integer> spans = new ArrayList<>();
                        for (int group = 0; group <= matcher.groupCount(); group++) {
                            spans.add(matcher.start(group));
                            spans.add(matcher.end(group));
                        }
                        actual.add(spans);
                    }
                    assertThat(actual).as("%s %s", language.getClass().getSimpleName(), pattern).isEqualTo(expected);
                }
            }
        }
    }

    @Test
    public void testFusedPrefixAccelMatchesReference()
    {
        Random random = new Random(2);
        for (String prefix : List.of("Шерлок Холмс", "夏洛克·福尔摩斯", "Sherlock Holmes", "aqj")) {
            byte[] literal = prefix.getBytes(UTF_8);
            Prog program = configuredProgram(literal, false);

            for (int iteration = 0; iteration < 1_000; iteration++) {
                // Half the bytes come from the literal, so pair candidates are dense.
                byte[] data = new byte[random.nextInt(2049) + literal.length + 8];
                for (int index = 0; index < data.length; index++) {
                    data[index] = random.nextBoolean() ? literal[random.nextInt(literal.length)] : (byte) random.nextInt(256);
                }
                if (random.nextBoolean()) {
                    int insertionPosition = random.nextInt(data.length - literal.length + 1);
                    System.arraycopy(literal, 0, data, insertionPosition, literal.length);
                }

                int offset = random.nextInt(4);
                int length = data.length - offset - random.nextInt(4);
                assertThat(program.prefixAccel(data, offset, length))
                        .isEqualTo(referenceSearch(data, offset, length, literal));
            }
        }
    }

    @Test
    public void testFoldCasePrefixAccelCandidateScanMatchesReference()
    {
        Random random = new Random(1);
        // Spaces, digits, punctuation, and non-ASCII bytes compare exactly, including as the
        // first or last byte; setting bit 0x20 must not alias '@' with '`'. "Sherlock Holmes" is
        // cut to nine bytes and ends with a space. Short windows scan a pair at the prefix's first
        // and last bytes, like that of "ab", with fixed offsets, and a pair inside it, like the l
        // and k of "Sherlock Holmes", with the configured ones.
        boolean endPairs = false;
        boolean innerPairs = false;
        for (String prefix : List.of("ab", "aaaa", "abababa", "Sherlock Holmes", "ABCDEFGHIJKLMNO", "sherlock2", "1 x", "€uro", "@_`{")) {
            byte[] literal = prefix.getBytes(UTF_8);
            Prog program = configuredProgram(literal, true);
            assertThat(program.canPrefixAccel()).as(prefix).isTrue();
            int acceleratedPrefixLength = Math.min(literal.length, 9);
            boolean endPair = program.prefixAccelFoldCaseFirstOffset() == 0 && program.prefixAccelFoldCaseSecondOffset() == acceleratedPrefixLength - 1;
            // Compare the same bytes with a folded-start-run scanner when the run has at least
            // three bytes.
            Prog.FoldedStartRun run = acceleratedPrefixLength < 3 ? null : Prog.FoldedStartRun.create(Arrays.copyOf(literal, acceleratedPrefixLength), 0, 0, ByteFrequencies.uniform());
            endPairs |= endPair;
            innerPairs |= !endPair;

            // Lengths on both sides of the vector cutoff. Half the texts are drawn mostly from the
            // prefix's bytes in either case, so many candidate positions fail the complete prefix
            // comparison; the rest are random bytes, so short prefixes also scan to the end.
            for (int iteration = 0; iteration < 400; iteration++) {
                byte[] data = new byte[6 + random.nextInt(2_600)];
                boolean dense = random.nextBoolean();
                for (int index = 0; index < data.length; index++) {
                    data[index] = dense && random.nextInt(8) != 0 ? randomCase(random, literal[random.nextInt(literal.length)]) : (byte) random.nextInt(256);
                }
                if (data.length >= literal.length && random.nextBoolean()) {
                    // Bias half the insertions toward the end.
                    int lastStart = data.length - literal.length;
                    int insertionPosition = random.nextBoolean() ? random.nextInt(lastStart + 1) : lastStart - random.nextInt(Math.min(lastStart, 80) + 1);
                    for (int index = 0; index < literal.length; index++) {
                        data[insertionPosition + index] = randomCase(random, literal[index]);
                    }
                }

                int offset = random.nextInt(4);
                int length = data.length - offset - random.nextInt(4);
                int expected = referenceFoldCaseSearch(data, offset, length, literal, acceleratedPrefixLength);
                assertThat(program.prefixAccel(data, offset, length))
                        .as("%s at offset %s length %s", prefix, offset, length)
                        .isEqualTo(expected);
                if (run != null) {
                    assertThat(run.find(data, offset, length))
                            .as("folded start run %s at offset %s length %s", prefix, offset, length)
                            .isEqualTo(expected);
                }

                // Every pair scan finds the same start whichever two prefix bytes it probes.
                int firstOffset = random.nextInt(acceleratedPrefixLength - 1);
                int secondOffset = firstOffset + 1 + random.nextInt(acceleratedPrefixLength - firstOffset - 1);
                assertThat(findFoldCaseSwar(program, data, offset, length, literal, firstOffset, secondOffset))
                        .as("SWAR %s probing %s and %s at offset %s length %s", prefix, firstOffset, secondOffset, offset, length)
                        .isEqualTo(expected);
                if (VectorSupport.isAvailable()) {
                    assertThat(VectorPrefixScanner.findFoldCase(data, offset, length, literal, acceleratedPrefixLength, firstOffset, secondOffset))
                            .as("vector %s probing %s and %s at offset %s length %s", prefix, firstOffset, secondOffset, offset, length)
                            .isEqualTo(expected);
                    assertThat(VectorPrefixScanner.findFoldCaseDense(data, offset, length, literal, acceleratedPrefixLength, firstOffset, secondOffset))
                            .as("dense vector %s probing %s and %s at offset %s length %s", prefix, firstOffset, secondOffset, offset, length)
                            .isEqualTo(expected);
                    assertThat(VectorPrefixScanner.findFoldCaseSve(data, offset, length, literal, acceleratedPrefixLength, firstOffset, secondOffset))
                            .as("SVE vector %s probing %s and %s at offset %s length %s", prefix, firstOffset, secondOffset, offset, length)
                            .isEqualTo(expected);
                    assertThat(VectorPrefixScanner.findFoldCaseDenseSve(data, offset, length, literal, acceleratedPrefixLength, firstOffset, secondOffset))
                            .as("SVE dense vector %s probing %s and %s at offset %s length %s", prefix, firstOffset, secondOffset, offset, length)
                            .isEqualTo(expected);
                }
            }
        }
        assertThat(endPairs).isTrue();
        assertThat(innerPairs).isTrue();
    }

    @Test
    public void testFoldCaseSwarComparesEveryByte()
    {
        // Every byte a folded prefix can hold, at its first, third, and last offset in a short and
        // a nine-byte prefix, against every data byte. Both SWAR kernels search 11 starts, the
        // first eight in one word and the rest after it, with the planted start in each part. The
        // end pair probes the first and last offsets but not the third; the configured pair
        // probes the tested offset in one search and not in the other. The prefix's other bytes
        // are distinct letters and the filler is a dot, so no other start can match. Under a flat
        // distribution no pair is less than a quarter as likely as the ends, so the folded pair
        // is the end pair the end pair kernel probes.
        long[] flatCounts = new long[256];
        Arrays.fill(flatCounts, 1);
        ByteFrequencies flat = ByteFrequencies.fromCounts(flatCounts);
        for (String template : List.of("bcdfg", "bcdfghjkm")) {
            int size = template.length();
            for (int index : new int[] {0, 2, size - 1}) {
                int probedOffset = index == 0 ? 3 : 1;
                for (int prefixByte = 0; prefixByte < 256; prefixByte++) {
                    byte[] prefix = template.getBytes(US_ASCII);
                    prefix[index] = (byte) prefixByte;
                    Prog program = configuredProgram(prefix, true, flat);
                    assertThat(program.prefixAccelFoldCaseFirstOffset()).isZero();
                    assertThat(program.prefixAccelFoldCaseSecondOffset()).isEqualTo(size - 1);
                    for (int dataByte = 0; dataByte < 256; dataByte++) {
                        boolean folds = asciiLower(dataByte) == asciiLower(prefixByte);
                        for (int start : new int[] {3, 10}) {
                            byte[] data = new byte[size + 10];
                            Arrays.fill(data, (byte) '.');
                            System.arraycopy(prefix, 0, data, start, size);
                            data[start + index] = (byte) dataByte;
                            int expected = folds ? start : -1;
                            Object[] description = {template, prefixByte, index, dataByte, start};
                            assertThat(program.prefixAccelFoldCaseFrontAndBackSWAR(data, 0, data.length))
                                    .as("end pair: %s with byte %s at %s against byte %s at start %s", description)
                                    .isEqualTo(expected);
                            assertThat(findFoldCaseSwar(program, data, 0, data.length, prefix, Math.min(index, probedOffset), Math.max(index, probedOffset)))
                                    .as("probed: %s with byte %s at %s against byte %s at start %s", description)
                                    .isEqualTo(expected);
                            assertThat(findFoldCaseSwar(program, data, 0, data.length, prefix, 1, 3))
                                    .as("not probed: %s with byte %s at %s against byte %s at start %s", description)
                                    .isEqualTo(expected);
                        }
                    }
                }
            }
        }
    }

    private static void assertFoldedProbePair(CompiledPattern pattern, int firstOffset, int secondOffset)
    {
        Prog program = pattern.forwardProgramForDiagnostics();
        assertThat(program.usesFoldCasePrefixCandidateScan()).isTrue();
        assertThat(program.prefixAccelFoldCaseFirstOffset()).isEqualTo(firstOffset);
        assertThat(program.prefixAccelFoldCaseSecondOffset()).isEqualTo(secondOffset);
        // A folded prefix starts every match.
        assertThat(program.prefixAccelMaximumLead()).isZero();
    }

    private static void assertCandidateCursorFinds(CompiledPattern pattern, Slice text, int matches, boolean candidateCursor)
    {
        String description = pattern.pattern().toStringUtf8();
        RegexpMatcher matcher = pattern.matcher(text);
        int found = 0;
        while (matcher.find()) {
            found++;
        }
        assertThat(found).as(description).isEqualTo(matches);
        assertThat(matcher.candidateStartRouteCountForDiagnostics()).as(description).isEqualTo(candidateCursor ? matches : 0);
    }

    private static void assertDenseFoldCaseScan(String pattern, int lanes, boolean dense)
    {
        Prog program = Re2.compile(Slices.utf8Slice(pattern)).forwardProgramForDiagnostics();
        byte[] folded = program.prefixAccelFoldCaseBytesForDiagnostics();
        ByteFrequencies english = ByteFrequencies.englishText();
        double probability = english.foldedProbePairProbability(folded, english.foldedProbePair(folded, folded.length));
        assertThat(Prog.usesDenseFoldCaseScan(probability, lanes)).as("%s at %s lanes", pattern, lanes).isEqualTo(dense);
        // The compiled program takes the kernel the rule chooses for this JVM's vectors.
        assertThat(program.prefixAccelFoldCaseDense())
                .as(pattern)
                .isEqualTo(VectorSupport.isAvailable() && Prog.usesDenseFoldCaseScan(probability, VectorSupport.preferredByteLanes()));
    }

    private static void assertFoldedRun(CompiledPattern pattern, String run, int minimumLead, int maximumLead, int firstOffset, int secondOffset)
    {
        assertFoldedRun(pattern.pattern().toStringUtf8(), pattern.forwardProgramForDiagnostics(), run, minimumLead, maximumLead, firstOffset, secondOffset);
    }

    private static void assertFoldedRun(String description, Prog program, String run, int minimumLead, int maximumLead, int firstOffset, int secondOffset)
    {
        assertThat(program.usesFoldCasePrefixCandidateScan()).as(description).isTrue();
        assertThat(program.prefixAccelFoldCaseBytesForDiagnostics()).as(description).isEqualTo(run.getBytes(UTF_8));
        assertThat(program.prefixAccelMinimumLead()).as(description).isEqualTo(minimumLead);
        assertThat(program.prefixAccelMaximumLead()).as(description).isEqualTo(maximumLead);
        assertThat(program.prefixAccelFoldCaseFirstOffset()).as(description).isEqualTo(firstOffset);
        assertThat(program.prefixAccelFoldCaseSecondOffset()).as(description).isEqualTo(secondOffset);
    }

    // Whole log lines of the workload's format totalling at least `length` bytes. The workload's
    // literal occurs once per line, or only in the last line, and nowhere else.
    private static Slice logLines(LogWorkload workload, boolean everyLine, int length)
    {
        StringBuilder text = new StringBuilder(length + 256);
        for (int line = 0; text.length() < length; line++) {
            String plain = workload.line(line, "");
            boolean last = text.length() + plain.length() >= length;
            text.append(everyLine || last ? workload.line(line, " " + workload.occurrence(line)) : plain);
        }
        return Slices.wrappedBuffer(text.toString().getBytes(UTF_8));
    }

    // The distribution learned from 1,000 lines of each format without any workload's literal.
    private static ByteFrequencies logBackgroundFrequencies()
    {
        ByteFrequencies.Builder builder = ByteFrequencies.builder();
        for (int line = 0; line < 1_000; line++) {
            builder.add(Slices.utf8Slice(applicationLogLine(line, "")));
            builder.add(Slices.utf8Slice(accessLogLine(line, "")));
        }
        return builder.build();
    }

    private static String applicationLogLine(int line, String target)
    {
        String level = switch (line % 3) {
            case 0 -> "INFO ";
            case 1 -> "WARN ";
            default -> "DEBUG";
        };
        String message = switch (line % 4) {
            case 0 -> "session started for customer " + (line * 7919 % 100_000) + " in region us-east-" + (line % 4);
            case 1 -> "retrying request " + line + ", server responded slowly after " + (line % 900) + " ms";
            case 2 -> "cache miss for key order-" + (line * 31 % 10_000) + ", fetching from store replica " + (line % 3);
            default -> "processed " + (line % 50) + " messages, queue depth " + (line % 200) + ", errors=0";
        };
        return String.format(Locale.ROOT, "2026-10-05 12:%02d:%02d.%03d %s [worker-%d] %s%s\n", line / 60 % 60, line % 60, line * 37 % 1000, level, line % 16, message, target);
    }

    // An access log line with about a dozen slashes and no lowercase h.
    private static String accessLogLine(int line, String target)
    {
        String method = switch (line % 3) {
            case 0 -> "POST";
            case 1 -> "PUT";
            default -> "DELETE";
        };
        return String.format(
                Locale.ROOT,
                "10.%d.%d.%d - - [05/Oct/2026:12:%02d:%02d +0000] \"%s /api/v2/accounts/%d/orders/%d/items?page=%d HTTP/1.1\" %d %d \"-\" \"curl/8.%d.0\"%s\n",
                line % 4,
                line * 7 % 256,
                line * 13 % 256,
                line / 60 % 60,
                line % 60,
                method,
                line * 7919 % 100_000,
                line * 31 % 10_000,
                line % 9,
                line % 5 == 0 ? 201 : 200,
                512 + line * 37 % 4096,
                line % 7,
                target);
    }

    private enum LogWorkload
    {
        SERVICE("svc1://([^/ ]+)/", 1),
        TOKEN("token=(\\w+)", 2),
        USER("user=(\\w+)", 0),
        ERROR("error: (\\d+)", 0),
        GET("GET /(\\S+)", 0),
        URL("https?://([^/ ]+)/", 0),
        HTTPS("https://([^/ ]+)/", 0);

        private final String expression;
        private final int probeOffset;

        LogWorkload(String expression, int probeOffset)
        {
            this.expression = expression;
            this.probeOffset = probeOffset;
        }

        String line(int line, String target)
        {
            return this == HTTPS ? accessLogLine(line, target) : applicationLogLine(line, target);
        }

        String occurrence(int line)
        {
            return switch (this) {
                case SERVICE -> "svc1://shard-" + (line % 8) + ".internal/orders";
                case TOKEN -> "token=tk" + line;
                case USER -> "user=account" + line;
                case ERROR -> "error: " + (500 + line % 100);
                case GET -> "GET /orders/" + line + ".json";
                case URL -> "https://host" + (line % 10) + ".example/path";
                case HTTPS -> "https://cdn" + (line % 10) + ".example/assets/app.js";
            };
        }
    }

    /// Texts that hold each spelling of a case-insensitive literal whose prefix scan searches for
    /// a run behind a lead of varying width, with `nearMiss`, which holds the run behind a lead
    /// no match takes, and the spelling without its first character, which holds the run but no
    /// match: alone, back to back, and at the start, middle, and end of texts long enough for the
    /// vector scan.
    static List<String> foldedRunTexts(List<String> spellings, String nearMiss)
    {
        String filler = "filler text, ".repeat(100);
        List<String> texts = new ArrayList<>();
        for (String spelling : spellings) {
            String shortLead = spelling.substring(spelling.offsetByCodePoints(0, 1));
            texts.add(spelling);
            texts.add(shortLead);
            texts.add(nearMiss + spelling + spelling + shortLead);
            texts.add(shortLead + " " + nearMiss + " " + spelling);
            texts.add(spelling + filler + nearMiss + filler + spelling + filler + shortLead);
            texts.add(shortLead + filler + spelling + nearMiss + spelling);
        }
        return texts;
    }

    private static int search(String literal, String text, int offset)
    {
        byte[] data = text.getBytes(UTF_8);
        return configuredProgram(literal.getBytes(UTF_8), false, JSON_RECORDS).prefixAccel(data, offset, data.length - offset);
    }

    private static void assertMatches(Re2 pattern, String text, String... expected)
    {
        RegexpMatcher matcher = pattern.matcher(Slices.utf8Slice(text));
        List<String> actual = new ArrayList<>();
        while (matcher.find()) {
            actual.add(matcher.group().toStringUtf8());
        }
        assertThat(actual).containsExactly(expected);
    }

    private static void assertMatches(Re2 pattern, Slice input, List<int[]> expected)
    {
        RegexpMatcher matcher = pattern.matcher(input);
        for (int[] match : expected) {
            assertThat(matcher.find()).isTrue();
            assertThat(new int[] {matcher.start(), matcher.end()}).containsExactly(match);
        }
        assertThat(matcher.find()).isFalse();
    }

    /// Matches of `literal`, each extended by the longest following run of ASCII digits when
    /// `digitRun` is set, in order and without overlap.
    private static List<int[]> referenceMatches(byte[] data, byte[] literal, boolean digitRun)
    {
        List<int[]> matches = new ArrayList<>();
        int position = 0;
        while ((position = referenceSearch(data, position, data.length - position, literal)) >= 0) {
            int end = position + literal.length;
            while (digitRun && end < data.length && data[end] >= '0' && data[end] <= '9') {
                end++;
            }
            matches.add(new int[] {position, end});
            position = end;
        }
        return matches;
    }

    private static Slice withoutMatches(byte[] data, List<int[]> matches)
    {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int position = 0;
        for (int[] match : matches) {
            output.write(data, position, match[0] - position);
            position = match[1];
        }
        output.write(data, position, data.length - position);
        return Slices.wrappedBuffer(output.toByteArray());
    }

    private static void assertCandidateWorkBound(String literal, String fill, ByteFrequencies frequencies, int probeOffset)
    {
        byte[] prefix = literal.getBytes(UTF_8);
        byte[] data = (fill + literal).getBytes(UTF_8);
        Prog program = configuredProgram(prefix, false, frequencies);

        assertThat(program.prefixAccelStrategy(data.length)).isEqualTo(Prog.PrefixAccelStrategy.REPEATED_BYTE);
        assertThat(program.prefixAccelProbeOffset()).isEqualTo(probeOffset);
        assertThat(program.prefixAccelKmpHandoffForDiagnostics(data, 0, data.length)).isEqualTo(1);
        assertThat(program.prefixAccel(data, 0, data.length)).isEqualTo(data.length - prefix.length);
    }

    private static void assertCandidateWorkBound(int halfLength, String lead, int backingOffset, Prog.PrefixAccelStrategy strategy, int kmpHandoff)
    {
        String prefix = "a".repeat(halfLength) + "b" + "a".repeat(halfLength);
        int length = lead.length() + prefix.length();
        byte[] data = withA5(("x".repeat(backingOffset) + lead + prefix + "x".repeat(5)).getBytes(US_ASCII));
        byte[] prefixBytes = withA5(prefix.getBytes(US_ASCII));
        Prog program = configuredProgram(prefixBytes, false);

        assertThat(program.prefixAccelStrategy(length)).isEqualTo(strategy);
        assertThat(program.prefixAccelKmpHandoffForDiagnostics(data, backingOffset, length)).isEqualTo(backingOffset + kmpHandoff);
        assertThat(program.prefixAccel(data, backingOffset, length)).isEqualTo(backingOffset + lead.length());
        if (strategy == Prog.PrefixAccelStrategy.FUSED_VECTOR) {
            // Both forms of the vector scan hand off to KMP at the same position.
            int[] pair = program.fusedProbeOffsetsForDiagnostics();
            assertThat(VectorPrefixScanner.findPair(data, backingOffset, length, prefixBytes, pair[0], pair[1])).as("findPair").isEqualTo(-2 - (backingOffset + kmpHandoff));
            assertThat(VectorPrefixScanner.findPairMasked(data, backingOffset, length, prefixBytes, pair[0], pair[1])).as("findPairMasked").isEqualTo(-2 - (backingOffset + kmpHandoff));
        }
    }

    private static Slice latin1Slice(String value)
    {
        return Slices.wrappedBuffer(value.getBytes(ISO_8859_1));
    }

    private static Prog configuredProgram(byte[] prefix, boolean foldCase, ByteFrequencies frequencies)
    {
        Prog program = new Prog();
        program.configurePrefixAccel(Slices.wrappedBuffer(prefix), foldCase, frequencies);
        return program;
    }

    private static Prog configuredProgram(byte[] prefix, boolean foldCase)
    {
        Prog program = new Prog();
        program.configurePrefixAccel(Slices.wrappedBuffer(prefix), foldCase);
        return program;
    }

    // Both forms of the vector prefix scan run on every platform, though find picks the masked
    // form only on x86 with 64-byte vectors. They return the same result, KMP handoffs included,
    // and the search they hand off finds the expected match.
    private static void assertPrefixScans(byte[] data, int offset, int length, byte[] prefix, int primaryOffset, int secondaryOffset, LiteralSearchKernel literalSearch, int expected)
    {
        String description = "%s probing %s and %s at offset %s length %s".formatted(new String(prefix, UTF_8), primaryOffset, secondaryOffset, offset, length);
        int found = VectorPrefixScanner.findPair(data, offset, length, prefix, primaryOffset, secondaryOffset);
        assertThat(VectorPrefixScanner.findPairMasked(data, offset, length, prefix, primaryOffset, secondaryOffset)).as("masked " + description).isEqualTo(found);
        assertThat(found < -1 ? literalSearch.findKmp(data, -2 - found, offset + length) : found).as(description).isEqualTo(expected);
    }

    private static byte[] withA5(byte[] bytes)
    {
        for (int index = 0; index < bytes.length; index++) {
            if (bytes[index] == 'a') {
                bytes[index] = (byte) 0xA5;
            }
        }
        return bytes;
    }

    private static void assertMatchAt(Prog program, byte[] prefix, int length, int backingOffset, int matchPosition)
    {
        assertMatchAt(program, prefix, new byte[0], length, backingOffset, matchPosition);
    }

    /// Asserts the match with `decoys` planted just before it.
    private static void assertMatchAt(Prog program, byte[] prefix, byte[] decoys, int length, int backingOffset, int matchPosition)
    {
        byte[] data = new byte[backingOffset + length + 5];
        Arrays.fill(data, (byte) 'x');
        System.arraycopy(decoys, 0, data, backingOffset + matchPosition - decoys.length, decoys.length);
        System.arraycopy(prefix, 0, data, backingOffset + matchPosition, prefix.length);
        assertThat(program.prefixAccel(data, backingOffset, length)).isEqualTo(backingOffset + matchPosition);
        assertThat(Prog.findLiteral(data, backingOffset, length, prefix, new LiteralSearchKernel(Slices.wrappedBuffer(prefix)))).isEqualTo(backingOffset + matchPosition);
    }

    private static int referenceSearch(byte[] data, int offset, int length, byte[] prefix)
    {
        int lastStart = offset + length - prefix.length;
        for (int position = offset; position <= lastStart; position++) {
            if (Arrays.equals(data, position, position + prefix.length, prefix, 0, prefix.length)) {
                return position;
            }
        }
        return -1;
    }

    private static void assertNoMatch(Prog program, int length, int backingOffset)
    {
        assertNoMatch(program, new byte[0], length, backingOffset);
    }

    /// Asserts no match with `decoys` planted just before each of `matchPositions`.
    private static void assertNoMatch(Prog program, byte[] decoys, int length, int backingOffset, int... matchPositions)
    {
        byte[] data = new byte[backingOffset + length + 5];
        Arrays.fill(data, (byte) 'x');
        for (int matchPosition : matchPositions) {
            System.arraycopy(decoys, 0, data, backingOffset + matchPosition - decoys.length, decoys.length);
        }
        assertThat(program.prefixAccel(data, backingOffset, length)).isEqualTo(-1);
    }

    private static SearchCase createSearchCase()
    {
        String rejectedCandidate = PREFIX_TEXT + "x";
        String prefix = "x".repeat(1_100) + rejectedCandidate + " ";
        String match = PREFIX_TEXT + "123";
        Slice text = Slices.utf8Slice(prefix + match);
        int matchStart = prefix.getBytes(UTF_8).length;
        int captureStart = matchStart + PREFIX_TEXT.getBytes(UTF_8).length;
        return new SearchCase(text, matchStart, captureStart, text.length());
    }

    private static Prog compile(String pattern)
    {
        ParseResult parsed = RegexpParser.parse(Slices.utf8Slice(pattern), Regexp.LIKE_PERL);
        return Compiler.compile(parsed.regexp(), false, 0);
    }

    private record SearchCase(Slice text, int matchStart, int captureStart, int matchEnd) {}

    // Scans with findFoldCaseSwar probing any two offsets of the program's folded prefix.
    private static int findFoldCaseSwar(Prog program, byte[] data, int offset, int length, byte[] prefix, int firstOffset, int secondOffset)
    {
        return program.findFoldCaseSwar(
                data,
                offset,
                length,
                firstOffset,
                secondOffset,
                Prog.foldCaseLowerBroadcast(prefix[firstOffset]),
                Prog.foldCaseBitBroadcast(prefix[firstOffset]),
                Prog.foldCaseLowerBroadcast(prefix[secondOffset]),
                Prog.foldCaseBitBroadcast(prefix[secondOffset]));
    }

    private static int asciiLower(int value)
    {
        return value >= 'A' && value <= 'Z' ? value + ('a' - 'A') : value;
    }

    private static byte randomCase(Random random, byte value)
    {
        if (random.nextBoolean() && value >= 'a' && value <= 'z') {
            return (byte) (value - ('a' - 'A'));
        }
        if (random.nextBoolean() && value >= 'A' && value <= 'Z') {
            return (byte) (value + ('a' - 'A'));
        }
        return value;
    }

    private static int referenceFoldCaseSearch(byte[] data, int offset, int length, byte[] prefix, int prefixLength)
    {
        int end = offset + length - prefixLength;
        for (int position = offset; position <= end; position++) {
            boolean matches = true;
            for (int index = 0; index < prefixLength; index++) {
                int actual = data[position + index] & 0xFF;
                int expected = prefix[index] & 0xFF;
                if (actual >= 'A' && actual <= 'Z') {
                    actual += 'a' - 'A';
                }
                if (expected >= 'A' && expected <= 'Z') {
                    expected += 'a' - 'A';
                }
                if (actual != expected) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return position;
            }
        }
        return -1;
    }
}
