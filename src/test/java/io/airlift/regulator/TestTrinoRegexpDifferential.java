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

import io.airlift.joni.NameEntry;
import io.airlift.joni.Regex;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.airlift.regulator.TestingTrinoJoni.joniMatches;
import static io.airlift.regulator.TestingTrinoJoni.joniPattern;
import static io.airlift.regulator.TestingTrinoJoni.verifyOperations;
import static io.airlift.slice.Slices.utf8Slice;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/// Differential tests of particular [TrinoRegexp] routes against Trino's pinned Joni,
/// `io.airlift:joni:2.1.5.3`, each with inputs built to reach the route's boundaries.
/// [TestTrinoRegexpFuzz] compares random patterns.
public class TestTrinoRegexpDifferential
{
    @Test
    public void testLeadingAssertionLiteralMatchesJoni()
    {
        // The candidate cursor verifies each occurrence of the literal behind a multiline ^ from
        // the byte before it. Trino's final-line $ keeps the other patterns off the DFA, and text
        // past BitState's unanchored limit takes the Pike VM, which skips to the literal behind ^
        // or \A when no thread is live.
        String fillerUnit = "filler text, ";
        for (String pattern : List.of("(?m)^Sherlock Holmes|Sherlock Holmes$", "(?m)^ab|ab$", "^ab|ab$", "\\Aab|ab$")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            Prog prog = regexp.re2().forwardProgramForDiagnostics();
            String filler = fillerUnit.repeat(Math.max(Dfa.MINIMUM_LITERAL_CANDIDATE_SEARCH_BYTES, prog.unanchoredBitStateTextMaxSize()) / fillerUnit.length() + 1);
            String literal = pattern.contains("Sherlock") ? "Sherlock Holmes" : "ab";
            List<Slice> sources = new ArrayList<>();
            for (String terminator : List.of("\n", "\r\n", "\r")) {
                String lines = literal + " x" + literal + terminator + literal + terminator + filler + literal + terminator + "x" + literal;
                sources.add(utf8Slice(lines));
                sources.add(utf8Slice(lines + terminator));
                sources.add(utf8Slice(filler + terminator + lines + filler + literal));
            }
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
            RegexpMatcher matcher = regexp.re2().matcher(sources.getLast(), 0);
            assertThat(matcher.find()).as(pattern).isTrue();
            assertThat(matcher.candidateStartRouteCountForDiagnostics() > 0).as(pattern).isEqualTo(pattern.startsWith("(?m)"));
            assertThat(prog.canSkipToStartCandidate()).as(pattern).isEqualTo(!pattern.startsWith("(?m)"));
        }
    }

    @Test
    public void testSharedShortPrefixAlternativesMatchJoni()
    {
        // Alternatives that share only a short prefix, in filler that holds occurrences of the
        // prefix that begin neither alternative, and real matches of the second pattern's `fn as`.
        String decoys = "fn new() fx is_ fn ais_ fn is fn as ".repeat(64);
        for (String pattern : List.of("fn is_(\\w+)|fn as_(\\w+)", "fn (is)e|fn (as)")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            List<Slice> sources = new ArrayList<>();
            for (String end : List.of("", "fn is", "fn as", "fn ise", "fn as_", "fn is_x")) {
                sources.add(utf8Slice("fn as_1 " + decoys + "fn is_ab fn ise fn as" + decoys + end));
            }
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    @Test
    public void testFinalNewlineAnchorCapturesMatchJoni()
    {
        // The capture searches of these patterns, the last the Unicode character data line
        // benchmark, run on OnePass, which reads a final LF after the position, on inputs ending in
        // each line terminator, also as views followed by an LF. A matcher's find over an input
        // that ends in no LF runs those that never match empty as a full match.
        String ucdLine = "0000;<control>;Cc;0;BN;;;;;N;NULL;;;;";
        List<String> patterns = List.of("^(a*)(\\n??)$", "^(a*?)(\\n?)$", "^(a+)(\\r??)(\\n??)$", "^(a+)(\\n??)$", "^(a+?)(\\r?\\n?)$", "^" + TestingEngineAgreement.UNICODE_DATA_LINE_FIELDS);
        List<String> bodies = List.of("", "a", "aa", ";", ucdLine);
        List<String> ends = List.of("", "\n", "\n\n", "\r\n", "\r", "\r\r", "\n\r", "\u0085", "\u2028", "\u2029");
        for (String pattern : patterns) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            Regex oracle = joniPattern(pattern);
            List<Slice> sources = new ArrayList<>();
            for (String body : bodies) {
                for (String end : ends) {
                    Slice source = utf8Slice(body + end);
                    sources.add(source);
                    sources.add(utf8Slice(body + end + "\n").slice(0, source.length()));
                }
            }
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    @Test
    public void testRemovedGroupsMatchJoni()
    {
        // Simplification removes the group of `(a){0}` and of an alternative that cannot match,
        // leaving the shape of the whole-input capture plan or of the dot-star literal span. The
        // group never matches. With generation on, a pattern this keeps off the dot-star class can
        // reach the generated class.
        List<Slice> sources = List.of(utf8Slice(""), utf8Slice("abc"), utf8Slice("xxfooyy\nzzfooww"));
        for (String pattern : List.of(
                "(?s)^(.*)$|(a)[^\\s\\S]",
                "(?s)^(.*)(?:(a)[^\\s\\S])?$",
                "(?s)^(?:(a)[^\\s\\S])?(.*)$",
                ".*foo.*(?:(a){0})",
                ".*foo.*|(a)[^\\s\\S]",
                "(?:(a){0}).*foo.*",
                ".*foo.*(?<g>a){0}")) {
            Regex oracle = joniPattern(pattern);
            for (boolean generateBytecode : List.of(false, true)) {
                TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern), TrinoRegexp.Options.defaults().setGenerateBytecode(generateBytecode));
                verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
            }
        }
    }

    @Test
    public void testTerminalFinalLineEndMatchesJoni()
    {
        // The only assertion of these patterns that the DFA cannot run is a `$` that ends every
        // match, so a find runs, from the input end, the reverse DFA of the pattern with that `$`
        // lowered to an optional line feed and the end of text. Group zero comes from it where the
        // pattern cannot consume a line feed, and otherwise, as every other group does, from a
        // capture search anchored at the start it finds. Each pattern matches Joni on inputs that
        // end in no line feed, one, or two, that are empty, or that run past BitState's unanchored
        // limit, and on views of them followed by a line feed.
        String filler = "filler text, ".repeat(2_600);
        List<String> bodies = List.of("", "a", "ab1", "foo bar", "x", filler + "ab1", filler + "foobar");
        List<String> ends = List.of("", "\n", "\n\n", "!", "!\n");
        List<Slice> sources = new ArrayList<>();
        for (String body : bodies) {
            for (String end : ends) {
                Slice source = utf8Slice(body + end);
                sources.add(source);
                sources.add(utf8Slice(body + end + "\n").slice(0, source.length()));
            }
        }
        for (String pattern : List.of(
                "\\w$",
                "(\\w)$",
                "([a-z]+)(\\d)?$",
                "x*$",
                "\\B$",
                "\\b$",
                "^.*$",
                "(?i)^ab\\d*$",
                "(?s:.*)$",
                "(?:a|\\n)+$",
                "(?:foo|bar)+$",
                "(a)$|(b\\d)$")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            assertThat(regexp.re2().reverseProgramSize()).as(pattern).isPositive();
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    @Test
    public void testFoldedRunBehindVariableLeadMatchesJoni()
    {
        // Full case folding matches the long s, the Kelvin sign, and the characters that fold to
        // more than one, such as sharp s for ss and the ligatures for st, ff, fi, and ffi, so
        // these patterns scan for a run of folded bytes behind a lead of varying width.
        Map<String, List<String>> spellings = Map.of(
                "Sherlock Holmes", List.of("Sherlock Holmes", "\u017Fherloc\u212A HOLME\u017F", "SHERLOCK holmes"),
                "password", List.of("password", "pa\u00DFword", "PA\u00DFWORD", "pa\u017F\u017Fword", "paS\u017Fword"),
                "affidavit", List.of("affidavit", "a\uFB03davit", "a\uFB00idavit", "af\uFB01davit", "AFFIDAVIT"),
                "stockholm", List.of("stockholm", "\uFB06ockholm", "\uFB05ockholm", "\u017Ftoc\u212Aholm"));
        Map<String, String> nearMisses = Map.of("Sherlock Holmes", "Xherlock Holmes", "password", "pa\u00DF\u00DFword", "affidavit", "a\uFB03\uFB01davit", "stockholm", "\uFB06\uFB06ockholm");
        for (String literal : spellings.keySet()) {
            String pattern = "(?i)" + literal;
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            assertThat(regexp.re2().forwardProgramForDiagnostics().prefixAccelMaximumLead()).as(pattern).isPositive();
            List<Slice> sources = TestPrefixAcceleration.foldedRunTexts(spellings.get(literal), nearMisses.get(literal)).stream()
                    .map(Slices::utf8Slice)
                    .toList();
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
        // Text past BitState's unanchored limit takes the Pike VM for the capture group, and,
        // where the DFA fails, the position automaton for group zero.
        String fillerUnit = "filler text, ";
        for (String pattern : List.of("(?i)password", "(?i)(password)")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            Prog prog = regexp.re2().forwardProgramForDiagnostics();
            String filler = fillerUnit.repeat(prog.unanchoredBitStateTextMaxSize() / fillerUnit.length() + 1);
            List<Slice> sources = List.of(
                    utf8Slice(filler + "pa\u00DFword" + filler + "pa\u00DF\u00DFword PA\u017FSWORD"),
                    utf8Slice("password " + filler + "paS\u017Fword" + filler));
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    @Test
    public void testCaseOrbitCapturesMatchJoni()
    {
        // Under (?i), a letter matches every member of its case orbit: final sigma with sigma, the
        // Kelvin sign with k, the long s with s, and a supplementary letter with its other case.
        // The first pattern captures across final sigma, a shape the fuzzer's seeds do not draw;
        // its first eight texts are the ones the frozen corpus drew for it.
        Map<String, List<String>> orbitTexts = Map.of(
                "(?i-s)\u03A9(\\x{000003A3}(?:\u03A3{3})).\uD801\uDC00", List.of(
                        "\u03A9\u03A3\u03C2\u03C2\u03C2\u0085\uD801\uDC28",
                        "\u03A3 \u03A9\u03A3\u03C2\u03C2\u03C2\u0085\uD801\uDC28\u212A",
                        "\u03A9\u03A3\u03C2\u03C2 \u03C2\u0085\uD801\uDC28",
                        "\u03C2K\uD801\uDC28S\u03C9\u017Fs\u03A3\u03A9\t,",
                        "\t|\u03C2\uD801\uDC28\u01C5+\uD801\uDC00\u03C2\u03A9\u03C3",
                        "S\u00F1\u0301\n",
                        "s\u2126K\u017F=\u2126",
                        "ZK\u03C9\u03A3\u03C2\u03C2\u03C9\u2126\u3042",
                        "x\u03C9\u03C3\u03A3\u03C3\u03C2\u00E9\uD801\uDC00y",
                        "\u03A9\u03A3\u03C2\u03C2\u03C2\n\uD801\uDC28",
                        "\u03A9\u03A3\u03C2\u03C2\u0085\uD801\uDC28"),
                "(?i)(k+)(s?)(\u03C3)", List.of("K\u212Ak\u017F\u03C2", "kS\u03A3", "\u212A\u212A\u03C3", "ks"),
                "(?i)(?<kelvin>k+)(?<sigma>\u03C3)", List.of("K\u212Ak\u03C2", "xk\u03A3y", "\u212A", "\u03C3"),
                "(?i)a(\u212A|\u017F)+b", List.of("akKb", "aSs\u017Fb", "a\u212Ab", "ab"));
        for (Map.Entry<String, List<String>> entry : orbitTexts.entrySet()) {
            String pattern = entry.getKey();
            Regex oracle = joniPattern(pattern);
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            assertThat(regexp.capturingGroupCount()).as(pattern + " capturing group count").isEqualTo(oracle.numberOfCaptures());
            assertThat(regexp.namedCapturingGroups()).as(pattern + " named capturing groups").isEqualTo(joniNamedGroups(pattern, oracle));
            List<Slice> sources = new ArrayList<>();
            for (String text : entry.getValue()) {
                sources.add(utf8Slice(text));
                // Bytes on either side of the view must not reach assertions or results.
                sources.add(utf8Slice("padding" + text + "outside").slice(7, utf8Slice(text).length()));
            }
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    @Test
    public void testFullFoldMatchStartsMatchJoni()
    {
        // A literal with a multi-character fold, such as ss for sharp s or ffi for its ligature,
        // finds each match start on a reverse program. On text past BitState's unanchored limit,
        // the DFA finds the end and the reverse program, reading back from it, the leftmost start
        // among spellings of different lengths. The last pattern's inner literal search reads its
        // prefix back on its own reverse program.
        String spellings = "Office o\uFB03ce OFFICE o\uFB00ice of\uFB01ce o\uFB04ice o\uFB03\uFB01ce offce " +
                "\uFB01rst FIRST \uFB01r\u017Ft fir\uFB06 FIR\uFB05 frst " +
                "STRASSE stra\u00DFe Stra\u017F\u017Fe stra\u017FSe stra\u00DF\u00DFe " +
                "cla\u00DF cla\u017Fs kiss \u212Ai\u00DF mi\u00DF\u00DF \u00DFtra\u00DFe " +
                "1 = value o\uFB03ce2 = value OF\uFB01CE34 = value o\uFB00i = value ";
        String fillerUnit = "filler text, ";
        for (String pattern : List.of("(?i)\\w+ss\\w*", "(?i)\\w*(?:office|first)", "(?i)stra(ss|\u00DF)e", "(?i:office)?\\d+ = value")) {
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            String filler = fillerUnit.repeat(regexp.re2().forwardProgramForDiagnostics().unanchoredBitStateTextMaxSize() / fillerUnit.length() + 1);
            Slice longSource = utf8Slice(filler + spellings + filler + spellings);
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), List.of(utf8Slice(spellings), longSource));
            RegexpMatcher matcher = regexp.re2().matcher(longSource, 0);
            assertThat(matcher.find()).as(pattern).isTrue();
            assertThat(matcher.nfaWorkspaceInitializedForDiagnostics()).as(pattern).isFalse();
            InnerLiteralSearch innerLiteralSearch = regexp.re2().innerLiteralSearchForDiagnostics();
            Prog reverse = pattern.endsWith("= value") ? innerLiteralSearch.reversePrefixProgramForDiagnostics() : regexp.re2().reverseProgramIfComputedForDiagnostics();
            assertThat(reverse).as(pattern).isNotNull();
            assertThat(reverse.hasFullCaseFoldForDiagnostics()).as(pattern).isTrue();
        }
    }

    @Test
    public void testFullCaseFoldAlternationsMatchJoni()
    {
        // A case-insensitive alternation of ASCII literals runs on its folded literals where the
        // text holds none of its escapes, the characters outside ASCII that its letters may match,
        // and on the engine elsewhere; the matchers verifyOperations reuses meet both in turn.
        // Each text is a view between the long s and the Kelvin sign, alone, inside filler long
        // enough for the start literal filter, and inside filler past the short inputs that a
        // pattern whose engine filters its starts checks for ASCII alone. The next ones hold the
        // long s behind a stray leading byte or split by one. The rest put an escape, alone or
        // spelling the second literal, at each distance after the first or second match, across
        // the end of the window the first-match operations check, and the Kelvin sign also cut
        // short by the end of the text.
        String fillerUnit = "filler text, ";
        Map<String, List<String>> alternationTexts = Map.of(
                "(?i)Sherlock|Holmes|Watson|Irene|Adler|John|Baker", List.of(
                        "Sherlock HOLMES, watson and IrEnE adler",
                        "\u017Fherlock Holme\u017F, Ba\u212Aer and John",
                        "caf\u00E9 Sherlock, \u00DF Holmes, \uFB00 Watson"),
                "(?i)pass|class", List.of(
                        "pass CLASS PaSs classs",
                        "pa\u00DF cla\u00DF PA\u017F\u017F clas\u017F",
                        "caf\u00E9 pass \uFB00 class"),
                "(?i)strauss|strau", List.of(
                        // Priority: an escape spelling of the first literal starts where the
                        // second one matches.
                        "strau\u00DF strau",
                        "STRAU\u017F\u017F strau",
                        // Final byte: the escape is the first literal's last character, on the
                        // window's last byte.
                        "Straus\u017F strau",
                        "strau STRAUS\u017F",
                        // Leading ligature: one escape spells the first literal's first two letters.
                        "\uFB05rauss strau",
                        "\uFB06RAUSS strauss"));
        Map<String, List<String>> windowLiterals = Map.of(
                "(?i)Sherlock|Holmes|Watson|Irene|Adler|John|Baker", List.of("Holmes", "Watson", "Wat\u017Fon"),
                "(?i)pass|class", List.of("pass", "class", "cla\u017Fs"),
                "(?i)strauss|strau", List.of("strauss", "strau", "\u017Ftrau"));
        for (Map.Entry<String, List<String>> entry : alternationTexts.entrySet()) {
            String pattern = entry.getKey();
            TrinoRegexp regexp = TrinoRegexp.compile(utf8Slice(pattern));
            assertThat(regexp.fullCaseFoldAlternationForDiagnostics() != null).as(pattern).isEqualTo(VectorSupport.isAvailable());
            List<Slice> sources = new ArrayList<>();
            for (String text : entry.getValue()) {
                for (String filled : List.of(text, fillerUnit.repeat(8) + text + fillerUnit.repeat(8), fillerUnit.repeat(80) + text + fillerUnit.repeat(80))) {
                    sources.add(utf8Slice("\u017F" + filled + "\u212A").slice(2, utf8Slice(filled).length()));
                }
            }
            byte[] longS = "\u017F".getBytes(UTF_8);
            for (byte[] stray : List.of(new byte[] {longS[0], longS[0], longS[1]}, new byte[] {longS[0], 'x', longS[1]})) {
                byte[] text = "Holme...s pa...s class Holmes".getBytes(US_ASCII);
                System.arraycopy(stray, 0, text, 5, stray.length);
                System.arraycopy(stray, 0, text, 12, stray.length);
                sources.add(Slices.wrappedBuffer(text));
            }
            String first = windowLiterals.get(pattern).get(0);
            String second = windowLiterals.get(pattern).get(1);
            String escapedSecond = windowLiterals.get(pattern).get(2);
            // The window the first-match operations check ends the longest literal's byte length
            // past the match start, so an escape at these distances after the first or second
            // match starts at the window's end, one less on its last byte, one more past it.
            int longest = Stream.of(pattern.substring("(?i)".length()).split("\\|")).mapToInt(String::length).max().orElseThrow();
            int firstWindowEnd = longest - first.length();
            int secondWindowEnd = longest - second.length();
            // The distances run on until the escape starts past byte 32, which carries it across
            // the escape scan's 16- and 32-byte vector boundaries, between its vector loop and
            // its tail; the window distances lie inside that sweep.
            int pastVectorBoundaries = 33 - first.length();
            assertThat(Math.max(firstWindowEnd, secondWindowEnd) + 1).isLessThanOrEqualTo(pastVectorBoundaries);
            for (int distance = 0; distance <= pastVectorBoundaries; distance++) {
                String gap = "x".repeat(distance);
                for (String escape : List.of("\u017F", "\u212A", escapedSecond)) {
                    sources.add(utf8Slice(first + gap + escape + " " + second));
                    sources.add(utf8Slice(first + " " + second + gap + escape + " " + first));
                }
                sources.add(utf8Slice("\u212A" + gap + first + " " + second));
                Slice cut = utf8Slice(first + gap + "\u212A");
                sources.add(cut.slice(0, cut.length() - 1));
            }
            Regex oracle = joniPattern(pattern);
            verifyOperations(pattern, regexp, source -> joniMatches(oracle, source), sources);
        }
    }

    private static Map<String, Integer> joniNamedGroups(String description, Regex joni)
    {
        Map<String, Integer> namedGroups = new HashMap<>();
        if (joni.numberOfNames() == 0) {
            return namedGroups;
        }
        for (Iterator<NameEntry> entries = joni.namedBackrefIterator(); entries.hasNext(); ) {
            NameEntry entry = entries.next();
            String name = new String(entry.name, entry.nameP, entry.nameEnd - entry.nameP, UTF_8);
            int[] groups = entry.getBackRefs();
            assertThat(groups).as("%s group %s", description, name).hasSize(1);
            namedGroups.put(name, groups[0]);
        }
        return namedGroups;
    }
}
