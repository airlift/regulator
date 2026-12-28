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

import io.airlift.regulator.TestScanPlan.PatternWitness;
import io.airlift.slice.DynamicSliceOutput;
import io.airlift.slice.Slice;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.airlift.regulator.TestScanPlan.disableOrdinaryEngine;
import static io.airlift.regulator.TestScanPlan.generatedSequence;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// RE2, Java, and Rust patterns on the scan plans that [TestScanPlan] covers for Trino: which
/// constructs of each language reach a plan, that public calls run on the plan or its generated
/// class, and that a planned pattern gives the results of the same pattern compiled without its
/// plan on valid and malformed UTF-8, and the JDK's results on valid Java text. The pinned
/// native RE2 goldens of [TestUpstreamPublicMatch] and crate goldens of [TestRustRegexpGolden]
/// also run on plans by default.
public class TestCrossLanguageScanPlan
{
    // RE2's classes of every non-ASCII character accept these sequences although they are not
    // valid UTF-8: overlong three- and four-byte forms, an encoded surrogate, and a four-byte form
    // above U+10FFFF. A class of only some non-ASCII characters rejects them, except an encoded
    // surrogate it holds.
    private static final List<byte[]> ACCEPTED_MALFORMED = List.of(bytes(0xE0, 0x80, 0x80), bytes(0xF0, 0x80, 0x80, 0x80), bytes(0xED, 0xA0, 0x80), bytes(0xF4, 0x90, 0x80, 0x80));
    // Every RE2 class rejects these: continuation bytes, overlong two-byte leads, leads above F4,
    // and truncated sequences.
    private static final List<byte[]> REJECTED_MALFORMED = List.of(
            bytes(0x80),
            bytes(0xBF),
            bytes(0xC0, 0x80),
            bytes(0xC1, 0xBF),
            bytes(0xF5, 0x80, 0x80, 0x80),
            bytes(0xFF),
            bytes(0xC2),
            bytes(0xE1, 0x80),
            bytes(0xF1, 0x80, 0x80));
    // Characters on the edges of the classes of only some non-ASCII characters that plans read:
    // U+0085 and U+2028, which Java's default dot excludes, and U+2027, which precedes U+2028.
    private static final List<byte[]> BOUNDARY_CHARACTERS = List.of(bytes(0xC2, 0x85), bytes(0xE2, 0x80, 0xA8), bytes(0xE2, 0x80, 0xA7));
    // Options that keep RE2's leftmost-first UTF-8 reading, under which patterns select plans.
    private static final List<NamedOptions> RE2_OPTIONS = List.of(
            new NamedOptions("defaults", Re2.Options.defaults()),
            new NamedOptions("case-insensitive", Re2.Options.defaults().setCaseSensitive(false)),
            new NamedOptions("never-newline", Re2.Options.defaults().setNeverNewline(true)),
            new NamedOptions("never-capture", Re2.Options.defaults().setNeverCapture(true)),
            new NamedOptions("posix one-line", Re2.Options.defaults().setPosixSyntax(true).setOneLine(true)));
    // Each RE2 plan shape, in a syntax that every option parses, with a witness.
    private static final List<PlanCase> RE2_PLAN_CASES = List.of(
            // Led by a run, which also finds the candidates.
            new PlanCase("([^/]+)/([^!]*)!", "ab/cé!"),
            new PlanCase("([^:]+):", "kéy:value"),
            // Ending in a captured run, whose minimum alone decides a boolean match. RE2 rejects
            // the 0x80.
            new PlanCase("^x([^/]+)", HexFormat.of().parseHex("78802f79")),
            new PlanCase("x([^/]+)", "x/xéb"),
            // A run of some non-ASCII characters, whose minimum rejects the U+0085 it excludes.
            new PlanCase("^x([^/\\x{85}]+)", "x\u0085/y"),
            new PlanCase("x([^/\\x{85}]+)", "x\u0085/y"),
            // A partial delimited capture.
            new PlanCase("^abc([^:]+):", "ABCé:d"),
            // Explicit ASCII pairs, which match neither the long s nor the Kelvin sign.
            new PlanCase("x[Ss][Kk]([^/]+)/", "xſkb/xsKb/xSké/"),
            // One two-byte character under a minimum of two characters.
            new PlanCase("^x([^/]{2,})", "xé"),
            new PlanCase("^x([^/]{2,})/", "xé/"),
            new PlanCase("x([^/]{2,})/", "xé/"),
            // A run of some non-ASCII characters with a minimum of two, which the witness without
            // its last byte fails.
            new PlanCase("^x([é😀]{2,})", "xé😀"),
            // An unanchored run that stops at a rejected sequence before its delimiter.
            new PlanCase("[?&]([^=]+)=END", HexFormat.of().parseHex("3f61c080623d654e64")),
            // A run excluding four ASCII bytes, whose vector scan must stop at each of them; in
            // ascending byte order '#' is the first, ':' the third, and '?' the fourth.
            new PlanCase("^x([^/:?#]+)/$", "x" + "a".repeat(20) + "?" + "a".repeat(20) + "/"),
            new PlanCase("^x([^/:?#]+)/$", "x" + "a".repeat(20) + "#" + "a".repeat(20) + "/"),
            new PlanCase("^x([^/:?#]+)/$", "x" + "a".repeat(20) + ":" + "a".repeat(20) + "/"),
            // A run of some non-ASCII characters, whose vector scan must stop at its delimiter.
            new PlanCase("^x([^/\\x{85}]+)/", "x" + "a".repeat(20) + "/b"),
            // A run of every ASCII byte and some non-ASCII characters, whose scan must stop at the
            // U+0085 it excludes.
            new PlanCase("^x([^\\x{85}]+)$", "xa\u0085"),
            // A run of three ASCII members, whose vector scan must not stop at the third, 'c'.
            new PlanCase("^x([abc]+)/$", "x" + "c".repeat(40) + "/"),
            // Forked start-anchored plans, whose boolean find and count run on the ordinary engine
            // up to 48 bytes.
            new PlanCase("^(a)?(b)?abcd([0-9]+)/$", "aabcd" + "1".repeat(42) + "/"),
            new PlanCase("^(a)?(b)?abcd([0-9]+)/$", "aabcd" + "1".repeat(43) + "/"),
            new PlanCase("^(a)?(b)?abcd([^/]+)/", "aabcd" + "é".repeat(21) + "/"),
            // Inputs that hand off to the ordinary engine in the middle of a search.
            new PlanCase("x([^z]+)zq", "xa".repeat(1100) + "zrxbzqxczq"),
            new PlanCase("x([^z\\x{85}]+)zq", "xa".repeat(1100) + "zrxbzqxczq"),
            new PlanCase("([^/]+)/([^!]+)!x", "a/".repeat(1100) + "!y!x/b/c!x"),
            new PlanCase("[0-9]([0-9]*)zz", "1 2 3 4 5 6 7 8 9zz" + " ".repeat(256)),
            // Runs of some non-ASCII characters but not all, which read them by their exact
            // encodings: a delimited capture whose set excludes U+0085, and a Unicode class.
            new PlanCase("^x([^/\\x{85}]+)/", "xé\u2028b/"),
            new PlanCase("^([é😀]+):$", "é😀é:"),
            // Case-insensitive, an s folds to the long s, a k to the Kelvin sign, and [a-z] to
            // both.
            new PlanCase("^https?://([^/]+)/", "HTTPſ://hoſt/"),
            new PlanCase("^k([^/]+)/", "\u212Aab/"),
            new PlanCase("^x([a-z]+)/", "xaſ\u212Ab/"),
            // A failed attempt resumes at the end of a run of some non-ASCII characters that
            // contains the leading set.
            new PlanCase("([0-9][0-9é]*)=x", "1é=y 2é=x"),
            // Unanchored searches led by a set of some non-ASCII characters, whose candidates are
            // its ASCII members and lead bytes, such as the k of key= when case-insensitive. A
            // candidate lead byte that starts no member, such as the C3 of à or a lone C5 or E2
            // before a member with that lead, fails and resumes past it, and a run of every ASCII
            // byte but its delimiter stops at U+0085.
            new PlanCase("[éè]([a-z]+)=", "àa=é=èab="),
            // The set's candidates, a and é's lead byte C3, differ in sign as bytes, so a two-byte
            // vector scan must take the unsigned minimum of their XORs to find the é.
            new PlanCase("[aé]([0-9]*)!", "-".repeat(100) + "é12!" + "-".repeat(40)),
            new PlanCase("[sS\\x{17F}]([a-z]+)=", HexFormat.of().parseHex("c5c5bf613d")),
            // Led by a run of exactly one character, whose attempts at ASCII candidates start after
            // it, and whose attempts at lead bytes read the whole character.
            new PlanCase("([sS\\x{17F}][a-z]*)=", "ſa sb ſc="),
            new PlanCase("key=([^;]+);", HexFormat.of().parseHex("6b783be2e284aa65793d763b6b65793d773b")),
            new PlanCase("([^/\\x{85}]+)/", "a\u0085b/c/"));
    // Each Java plan shape, with a witness that the JDK matches.
    private static final List<PlanCase> JAVA_PLAN_CASES = List.of(
            // End-anchored, with a line tail whose dot excludes only LF under UNIX_LINES, and with
            // a dot-all tail.
            new PlanCase("(?d)^https?://(?:www\\.)?([^/]+)/.*\\z", "https://www.höst/päth"),
            new PlanCase("(?s)^https?://([^/]+)/(.*)\\z", "http://höst/a\nb"),
            // Partial, ending in a captured run.
            new PlanCase("^x([^/]+)", "xéb/c"),
            // One two-byte character under a minimum of two characters, anchored and unanchored.
            new PlanCase("^x([^/]{2,})/", "xéé/"),
            new PlanCase("x([^/]{2,})/", "xé/xéé/"),
            // Unanchored and led by a literal.
            new PlanCase("https?://(?:www\\.)?([^/]+)/", "see http://hôst/ and https://www.b/"),
            new PlanCase("x([^/]+)/", "x/xéb/xc/"),
            // Led by a run, and by a one-byte set before a delimited capture.
            new PlanCase("([^/]+)/([^!]*)!", "ab/cé!d/!"),
            new PlanCase("[?&]([^=]+)=", "?a=b&ké=v"),
            // Forked optionals.
            new PlanCase("^(a)?(b)?abcd([0-9]+)/\\z", "aabcd12/"),
            // ASCII-folded under ASCII and Unicode case, which declines the plan.
            new PlanCase("(?i)^abc([^:]+):def\\z", "ABCé:DeF"),
            new PlanCase("(?iu)content-type:([^;]+);", "Content-Type:tëxt;"),
            // ASCII case folds s, k, and i to their ASCII pair, not to the long s, the Kelvin
            // sign, or the dotless i, in literals and in runs.
            new PlanCase("(?i)^https?://([^/]+)/", "HTTPS://hoſt/"),
            new PlanCase("(?i)https?://([^/]+)/", "HTTPſ://bad/ HTTPS://host/"),
            new PlanCase("(?i)^xi([^/]+)/", "XIab/x\u0131b/"),
            new PlanCase("(?i)k([^/]+)/", "Kx/Kéy/"),
            new PlanCase("(?i)x(s+)(k+):", "xſK:xs\u212A:xSsKk:"),
            // Ending before a final LF under UNIX_LINES.
            new PlanCase("(?d)^x([a-z]+)$", "xab"),
            new PlanCase("(?d)x([^/]+)/\\Z", "x/xéb/"),
            // Java's $ ending before one final line terminator after a run admitting no
            // terminator, unbounded and bounded.
            new PlanCase("^x([a-z]+)$", "xab"),
            new PlanCase("^x([a-z]{1,3})$", "xab"),
            // After an unbounded run admitting every terminator.
            new PlanCase("(?s)^https?://([^/]+)/(.*)$", "http://höst/a\nb"),
            // After a literal, with \Z anchored and $ unanchored.
            new PlanCase("^x([^/]+)/\\Z", "xéb/"),
            new PlanCase("x([^/]+)/$", "x/xéb/"),
            // After a fixed run and a forked optional, and after an ASCII-folded literal, which
            // declines the plan.
            new PlanCase("(?s)^x(.{2})$", "xa\r"),
            new PlanCase("^x([a-z]+)(?:\\r)?$", "xab"),
            new PlanCase("(?i)^abc([a-z]+)$", "ABCxY"),
            // The default dot, which excludes U+0085, U+2028, and U+2029 as well as LF and CR, so
            // it admits no terminator: unbounded and bounded before $, and unbounded before \z.
            new PlanCase("^https?://([^/]+)/.*$", "https://höst/päth"),
            new PlanCase("^x(.+)$", "xéb"),
            new PlanCase("^x(.{1,3})$", "xéb"),
            new PlanCase("^x([^/]+)/.*\\z", "xéb/päth"),
            // Partial, so the run's minimum alone decides a boolean match, which must reject a
            // terminator right after the x, as testJavaPlansMatchJdk checks.
            new PlanCase("^x(.+)", "xé\u2028"),
            // Unicode case folds k to the Kelvin sign, and [a-z] also to the long s and the
            // dotless i.
            new PlanCase("(?iu)^k([^/]+)/", "\u212Aab/"),
            new PlanCase("(?iu)^x([a-z]+)/", "xaſ\u212A\u0131b/"),
            // Unanchored searches led by a set of some non-ASCII characters, whose candidates are
            // its ASCII members and lead bytes.
            new PlanCase("(?iu)key=([^;]+);", "kx;\u212Aey=v;"),
            new PlanCase("(?iu)s([a-z]+)=", "ſ=Sſab="),
            new PlanCase("[éè]([a-z]+)=", "àa=é=èab="));
    // Each Rust plan shape, with a witness that it matches.
    private static final List<PlanCase> RUST_PLAN_CASES = List.of(
            // End-anchored, with a line tail whose dot excludes only LF, and with a dot-all tail.
            new PlanCase("^https?://(?:www\\.)?([^/]+)/.*$", "https://www.höst/päth"),
            new PlanCase("(?s)\\Ahttps?://([^/]+)/(.*)\\z", "http://höst/a\nb"),
            // Partial, ending in a captured run. A matcher region one character in starts at the
            // second x, where Rust's ^ still refers to the input start.
            new PlanCase("^x([^/]+)", "xxéb/c"),
            // One two-byte character under a minimum of two characters, anchored and unanchored.
            new PlanCase("^x([^/]{2,})/", "xéé/"),
            new PlanCase("x([^/]{2,})/", "xé/xéé/"),
            // Unanchored and led by a literal, with a named capture.
            new PlanCase("https?://(?:www\\.)?(?P<host>[^/]+)/", "see http://hôst/ and https://www.b/"),
            new PlanCase("x([^/]+)/", "x/xéb/xc/"),
            // Led by a run, and by a one-byte set before a delimited capture.
            new PlanCase("([^/]+)/([^!]*)!", "ab/cé!d/!"),
            new PlanCase("[?&]([^=]+)=", "?a=b&ké=v"),
            // Forked optionals, with an ASCII Perl class.
            new PlanCase("^(a)?(b)?abcd((?-u:\\d)+)/$", "aabcd12/"),
            // ASCII-folded, which declines the plan.
            new PlanCase("(?i)^abc([^:]+):def$", "ABCé:DeF"),
            new PlanCase("(?i)content-type:([^;]+);", "Content-Type:tëxt;"),
            // Swapped greed, which makes a lazy run greedy, and a CRLF dot, which also excludes CR.
            new PlanCase("(?U)^x([^/]+?)/", "xéb/c/"),
            new PlanCase("(?R)^x(.+)$", "xéb"),
            // Unicode Perl classes, which hold some non-ASCII characters but not all, anchored
            // and unanchored.
            new PlanCase("^x(\\w+)/", "xé\u0663b/"),
            new PlanCase("^(\\w+)-(\\d+)/", "ké-\u0663\u0664/"),
            new PlanCase("id=(\\d+)&", "id=a& id=1\u0663&"),
            new PlanCase("^x(\\s+)/", "x \u2028\u3000/"),
            // Partial, so the run's minimum alone decides a boolean match, which must reject a
            // U+0085 right after the x, as testRustPlansMatchTheOrdinaryEngine checks.
            new PlanCase("^x(\\w+)", "xé\u0085"),
            // A fold to the Kelvin sign, and a range folded to it and the long s.
            new PlanCase("(?i)^k([^/]+)/", "\u212Aab/"),
            new PlanCase("(?i)^x([a-z]+)/", "xaſ\u212Ab/"),
            // Unanchored searches led by a set of some non-ASCII characters, whose candidates are
            // its ASCII members and lead bytes.
            new PlanCase("\\d([0-9]+)=", "\u0663=1\u0663=\u066312="),
            new PlanCase("(?i)key=([^;]+);", "kx;\u212Aey=v;"),
            new PlanCase("(?i)s([a-z]+)=", "ſ=Sſab="));
    // Case-insensitive Java and Rust patterns whose every fold is a set of some non-ASCII
    // characters, so they have no ASCII-folded literal and keep their plan.
    private static final Set<String> PLANNED_FOLDS = Set.of("(?iu)^k([^/]+)/", "(?iu)s([a-z]+)=", "(?i)^k([^/]+)/", "(?i)s([a-z]+)=");
    // Each line end after a Java witness: none, every Java line terminator, CR LF, and two
    // terminators, which a Java end does not precede.
    private static final List<String> JAVA_LINE_ENDS = List.of("", "\n", "\r\n", "\r", "\u0085", "\u2028", "\u2029", "\n\n");
    // Suffixes appended to each Rust witness: none, LF, CR LF, CR, and U+2028. Rust's $ matches
    // only at the input end.
    private static final List<String> RUST_LINE_ENDS = List.of("", "\n", "\r\n", "\r", "\u2028");
    // Endings that a Java end reads as the ordinary engine does: truncated, lone, and overlong
    // terminator bytes, those after a CR, and malformed bytes before a terminator.
    private static final List<byte[]> JAVA_MALFORMED_ENDINGS = List.of(
            bytes(0xE2, 0x80),
            bytes(0xE2),
            bytes(0xC2),
            bytes(0x85),
            bytes(0xA8),
            bytes(0xC0, 0x8A),
            bytes(0xC1, 0x8D),
            bytes(0xE0, 0x80, 0x8A),
            bytes(0xE0, 0x82, 0x85),
            bytes(0xF0, 0x82, 0x80, 0xA8),
            bytes(0x0D, 0xE2, 0x80),
            bytes(0x0D, 0x85),
            bytes(0xE2, 0x0A),
            bytes(0xC2, 0x0D, 0x0A),
            bytes(0xED, 0xA0, 0x80, 0x0A));
    // Runs that end random Java plans right before `$` or `\Z`, each with a text it matches. At a
    // Java end the JDK gives back run characters to end before a final line terminator, so a plan
    // keeps a variable run there only if it admits none of the terminators, or every one and is
    // unbounded: these admit none, some, and every terminator, and the dot admits none by
    // default, every one under (?s), and all but LF under (?d), where `$` and `\Z` end before a
    // final LF only, which is not a Java end.
    private static final List<PatternWitness> JAVA_FINAL_RUNS = List.of(
            new PatternWitness("[a-z]+", "ab"),
            new PatternWitness("[é😀]{1,3}", "é"),
            new PatternWitness("[^\\n/]*", "a\r"),
            new PatternWitness("[\\x00-\\x7F]+", "a"),
            new PatternWitness("[^/]+", "é"),
            new PatternWitness("[^/]{1,3}", "éa"),
            new PatternWitness(".*", "é"),
            new PatternWitness(".{1,3}", "éa"));
    // Rust's Perl classes, each with a character it matches, which join the shared atoms of
    // random plans: the Unicode classes hold some non-ASCII characters but not all, so they become
    // set runs, and their ASCII forms hold none.
    private static final List<PatternWitness> RUST_PERL_CLASSES = List.of(
            new PatternWitness("\\w", "é"),
            new PatternWitness("\\d", "\u0663"),
            new PatternWitness("\\s", "\u3000"),
            new PatternWitness("(?-u:\\w)", "a"),
            new PatternWitness("(?-u:\\d)", "1"),
            new PatternWitness("(?-u:\\s)", " "));
    // A Unicode Perl class: one outside the (?-u:...) of its ASCII form.
    private static final Pattern UNICODE_PERL_CLASS = Pattern.compile("(?<!-u:)\\\\[dsw]");
    // Distributions under which random plans compile: the uniform one, which keeps the probe of
    // each leading literal on its first byte, and two that move it, the learned JSON-record
    // frequencies onto the = of été= and rare non-letters onto the : of https://.
    private static final List<NamedDistribution> PROBE_DISTRIBUTIONS = List.of(
            new NamedDistribution("uniform", ByteFrequencies.uniform()),
            new NamedDistribution("JSON records", TestingByteFrequencies.learnedJsonRecords()),
            new NamedDistribution("rare non-letters", TestingByteFrequencies.rareNonLetters()));
    // Multi-byte literals that lead random unanchored plans, each of which one of those
    // distributions probes past its first byte.
    private static final List<String> PROBED_LEADS = List.of("été=", "https://");
    private static final JavaRegexp.Options JAVA_GENERATING = JavaRegexp.Options.defaults().setGenerateBytecode(true);
    private static final RustRegexp.Options RUST_GENERATING = RustRegexp.Options.defaults().setGenerateBytecode(true);
    private static final Frontend JAVA = java(JavaRegexp.Options::defaults);
    private static final Frontend RUST = rust(RustRegexp.Options::defaults);
    private static final Frontend RUST_BYTES = rust(RustRegexp.Options::bytes);

    private record NamedOptions(String name, Re2.Options options) {}

    private record NamedDistribution(String name, ByteFrequencies frequencies) {}

    private record PlanCase(String expression, byte[] witness)
    {
        PlanCase(String expression, String witness)
        {
            this(expression, witness.getBytes(UTF_8));
        }

        String text()
        {
            return new String(witness, UTF_8);
        }
    }

    private record Compiled(String name, CompiledPattern pattern) {}

    private record NamedFrontend(String name, Frontend frontend) {}

    /// How a front end compiles a pattern: without its plan, with it, or with the plan forced to
    /// hand every unanchored search to the ordinary engine before its first attempt.
    private enum Route
    {
        ORDINARY, PLAN, HANDOFF
    }

    /// One front end under fixed options.
    @FunctionalInterface
    private interface Frontend
    {
        CompiledPattern compile(Slice pattern, Route route, boolean generate);
    }

    @Test
    public void testRe2RouteSelection()
    {
        // These shapes select a plan: end-anchored with a tail, partial, and unanchored.
        for (String expression : List.of(
                "^https?://(?:www\\.)?([^/]+)/.*$",
                "(?s)^https?://(?:www\\.)?([^/]+)/.*\\z",
                "^https?://([^/]+)",
                "https?://([^/]+)/",
                "([^/]+)/")) {
            Re2 pattern = Re2.compile(utf8Slice(expression));
            assertThat(pattern.usesScanPlanForDiagnostics()).as(expression).isTrue();
            // Generated bytecode covers every plan, and only on request.
            Re2 generated = Re2.compile(utf8Slice(expression), Re2.Options.defaults().setGenerateBytecode(true));
            assertThat(generated.usesGeneratedBytecode()).as(expression).isTrue();
            assertThat(pattern.usesGeneratedBytecode()).as(expression).isFalse();
        }
        // A generated run-leading ASCII plan keeps the handoff of dense boolean searches to the
        // ordinary engine.
        Re2 dense = Re2.compile(utf8Slice("[0-9]([0-9]*)zz"), Re2.Options.defaults().setGenerateBytecode(true));
        assertThat(dense.usesGeneratedBytecode()).isTrue();
        assertThat(dense.usesOrdinaryUnanchoredBooleanSearchForDiagnostics()).isTrue();
        String eligible = "^https?://([^/]+)/.*$";
        assertThat(Re2.compile(utf8Slice(eligible), Re2.Options.defaults().setLongestMatch(true)).usesScanPlanForDiagnostics()).isFalse();
        assertThat(Re2.compile(utf8Slice(eligible), Re2.Options.latin1()).usesScanPlanForDiagnostics()).isFalse();
        assertThat(Re2.compileWithoutScanPlanForTesting(utf8Slice(eligible), Re2.Options.defaults()).usesScanPlanForDiagnostics()).isFalse();
        // Lazy runs, lazy tails, nullable patterns, and an unanchored search led by a variable
        // run of some non-ASCII characters keep the ordinary engine, unless that run is unbounded
        // and holds every ASCII byte but the delimiter after it.
        for (String expression : List.of("^([^/]+?)/$", "^([^/]+)/.*?$", "^([a-z]*)$", "([éè]+)([a-z]+)=", "([^/:\\x{85}]+)/")) {
            assertThat(Re2.compile(utf8Slice(expression)).usesScanPlanForDiagnostics()).as(expression).isFalse();
            assertThat(Re2.compile(utf8Slice(expression), Re2.Options.defaults().setGenerateBytecode(true)).usesGeneratedBytecode()).as(expression).isFalse();
        }
    }

    @Test
    public void testJavaRouteSelection()
    {
        assertPlanCaseRoutes(JAVA, JAVA_PLAN_CASES);
        // ASCII case folds a run's letters to their ASCII pairs, an ordinary set, so a folded run
        // with no letter literal keeps its plan.
        String foldedRun = "(?i)^([sk]+):$";
        assertThat(JavaRegexp.compile(utf8Slice(foldedRun)).usesScanPlanForDiagnostics()).isTrue();
        assertThat(JavaRegexp.compile(utf8Slice(foldedRun), JAVA_GENERATING).usesGeneratedBytecode()).isTrue();
        // The JDK gives back run characters to end before a final terminator, which a plan's run
        // never does, so a run that can reach Java's $ or \Z must admit no terminator, or every
        // terminator and be unbounded. Patterns whose run breaks that rule keep the ordinary
        // engine, as do multiline anchors, word boundaries, and reluctant runs.
        for (String expression : List.of(
                "^x([^\\n]+)$",
                "^x([^\\r\\n]+)$",
                "^x([a-z\\r]+)$",
                "(?s)^x(.{1,3})$",
                "(?m)^x([^/]+)/",
                "(?m)x([^/]+)/$",
                "\\bx([^/]+)/",
                "^x([^/]+?)/")) {
            assertThat(JavaRegexp.compile(utf8Slice(expression)).usesScanPlanForDiagnostics()).as(expression).isFalse();
            assertThat(JavaRegexp.compile(utf8Slice(expression), JAVA_GENERATING).usesGeneratedBytecode()).as(expression).isFalse();
        }
        assertThat(JavaRegexp.compileWithoutScanPlanForTesting(utf8Slice(JAVA_PLAN_CASES.getFirst().expression()), JavaRegexp.Options.defaults()).usesScanPlanForDiagnostics()).isFalse();
    }

    @Test
    public void testRustRouteSelection()
    {
        assertPlanCaseRoutes(RUST, RUST_PLAN_CASES);
        // A plan anchors only at the input end, so multiline anchors, CRLF ones included, keep the
        // ordinary engine, as do word boundaries, Rust's start and end boundaries included,
        // reluctant runs, and an unanchored search led by a variable run of a Unicode Perl class,
        // each of whose candidates would rescan the rest of the run.
        for (String expression : List.of(
                "(?m)^x([^/]+)/",
                "(?m)x([^/]+)/$",
                "(?mR)^x([^/]+)/",
                "(?mR)x([^/]+)/$",
                "\\bx([^/]+)/",
                "(?-u:\\b)x([^/]+)/",
                "\\b{start}x([^/]+)/",
                "^x([^/]+?)/",
                "(\\d+)zz")) {
            assertThat(RustRegexp.compile(utf8Slice(expression)).usesScanPlanForDiagnostics()).as(expression).isFalse();
            assertThat(RustRegexp.compile(utf8Slice(expression), RUST_GENERATING).usesGeneratedBytecode()).as(expression).isFalse();
        }
        // Byte mode builds the same plan, since the analysis declines every construct that reads
        // bytes differently, one that can match a byte above 0x7F. The Unicode dot-all dot still
        // reads UTF-8.
        for (String expression : List.of(RUST_PLAN_CASES.getFirst().expression(), "^x(?-u:[a-z]+)/", "^x([a-z]+)/(?s:.*)")) {
            assertThat(RustRegexp.compile(utf8Slice(expression)).usesScanPlanForDiagnostics()).as(expression).isTrue();
            assertThat(RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.bytes()).usesScanPlanForDiagnostics()).as(expression).isTrue();
            assertThat(RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.bytes().setGenerateBytecode(true)).usesGeneratedBytecode()).as(expression).isTrue();
        }
        // A byte class or literal declines by its Latin-1 flag, and the any-byte dot, which has no
        // such flag, by its kind.
        for (String expression : List.of("^x(?-u:[^/]+)/", "^x(?-u:\\xFF)([a-z]+)/", "^x([a-z]+)/(?s-u:.*)")) {
            assertThat(RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.bytes()).usesScanPlanForDiagnostics()).as(expression).isFalse();
            assertThat(RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.bytes().setGenerateBytecode(true)).usesGeneratedBytecode()).as(expression).isFalse();
        }
        assertThat(RustRegexp.compileWithoutScanPlanForTesting(utf8Slice(RUST_PLAN_CASES.getFirst().expression()), RustRegexp.Options.defaults()).usesScanPlanForDiagnostics()).isFalse();
        // A generated find skips the empty-match rule of the Rust search, so generation refuses a
        // pattern that can match empty, as the plan analysis does.
        assertThatThrownBy(() -> ScanKernelGenerator.generateCompiledScanPattern(
                RustRegexp.compile(utf8Slice("x*")),
                RustRegexp.CompiledScanRustRegexp.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("a pattern that can match empty has no generated class");
    }

    /// Checks that each case selects a plan unless an ASCII-folded literal declines it, and that
    /// generated bytecode covers every plan, with and without a forced handoff, only on request.
    private static void assertPlanCaseRoutes(Frontend frontend, List<PlanCase> planCases)
    {
        for (PlanCase planCase : planCases) {
            String expression = planCase.expression();
            Slice pattern = utf8Slice(expression);
            CompiledPattern compiled = frontend.compile(pattern, Route.PLAN, false);
            boolean planned = plans(expression);
            assertThat(compiled.usesScanPlanForDiagnostics()).as(expression).isEqualTo(planned);
            assertThat(frontend.compile(pattern, Route.PLAN, true).usesGeneratedBytecode()).as(expression).isEqualTo(planned);
            assertThat(frontend.compile(pattern, Route.HANDOFF, true).usesGeneratedBytecode()).as(expression).isEqualTo(planned);
            assertThat(compiled.usesGeneratedBytecode()).as(expression).isFalse();
        }
    }

    @Test
    public void testRe2PublicCallsRunThePlan()
            throws ReflectiveOperationException
    {
        Re2 pattern = Re2.compile(utf8Slice("^https?://([^/]+)"));
        assertThat(pattern.usesScanPlanForDiagnostics()).isTrue();
        // Make ordinary program execution unable to succeed, so these calls pass only if they
        // run on the plan.
        disableOrdinaryEngine(pattern);
        Slice source = utf8Slice("https://höst/path");
        assertThat(pattern.find(source)).isTrue();
        assertThat(pattern.findResult(source).groupUtf8(1)).isEqualTo("höst");
        assertThat(pattern.replaceFirst(source, utf8Slice("\\1"))).isEqualTo(utf8Slice("höst/path"));
        RegexpMatcher matcher = pattern.matcher(source);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group(1)).isEqualTo(utf8Slice("höst"));

        // Boolean find of an unanchored plan with capture saves runs its save-free boolean plan,
        // so it answers with the full plan's operations disabled.
        Re2 keyValue = Re2.compile(utf8Slice("([a-z][a-z0-9]*)==([^ ]+)"));
        ScanPlan keyValuePlan = keyValue.scanPlan();
        assertThat(keyValuePlan.booleanPlan().operationsForDiagnostics()).isEqualTo("RUN,RUN,LITERAL,RE2_RUN");
        disableOrdinaryEngine(keyValue);
        disableOperations(keyValuePlan);
        assertThat(keyValue.find(utf8Slice("x ab==1"))).isTrue();

        // An attempt at an ASCII candidate skips the leading one-character run, both in a search
        // alone and in one that hands dense failures to the ordinary engine. Putting the boolean
        // plan's == literal in place of its leading run makes the candidate scan find each '=',
        // where a full attempt runs the literal. No full attempt matches "===1", which has no
        // letter, so boolean find reports a match only if the attempt at the first '=' skips the
        // leading operation and continues at the second '='.
        for (String expression : List.of("([a-z][a-z0-9]*)==([^ ]+)", "([a-z][a-z0-9]*)==([0-9]+)")) {
            Re2 leadingRun = Re2.compile(utf8Slice(expression));
            assertThat(leadingRun.usesOrdinaryUnanchoredBooleanSearchForDiagnostics()).as(expression).isEqualTo(expression.endsWith("([0-9]+)"));
            ScanPlan booleanPlan = leadingRun.scanPlan().booleanPlan();
            assertThat(booleanPlan.operationsForDiagnostics()).as(expression).startsWith("RUN,RUN,LITERAL,");
            disableOrdinaryEngine(leadingRun);
            Object[] operations = operations(booleanPlan);
            operations[0] = operations[2];
            assertThat(leadingRun.find(utf8Slice("===1"))).as(expression).isTrue();
        }
    }

    @Test
    public void testRe2GeneratedCallsBypassTheInterpretedPlan()
            throws ReflectiveOperationException
    {
        // A generated pattern answers each call that reaches its plan, anchored, forked, and
        // unanchored: boolean find, count, capturing find, and a matcher's find. The source is
        // short, so the forked pattern's boolean calls run the generated class where the
        // interpreter would hand them to the ordinary engine. Disabling the ordinary engine and
        // the interpreted plan leaves the generated class as the only engine that can answer.
        assertThat(Re2.compile(utf8Slice("^(a)?x(?P<name>[^/]+)/")).usesOrdinaryShortBooleanMatchForDiagnostics()).isTrue();
        for (String expression : List.of("^x(?P<name>[^/]+)/", "^(a)?x(?P<name>[^/]+)/", "x(?P<name>[^/]+)/")) {
            Re2 generated = Re2.compile(utf8Slice(expression), Re2.Options.defaults().setGenerateBytecode(true));
            assertThat(generated.usesGeneratedBytecode()).as(expression).isTrue();
            disableOrdinaryEngine(generated);
            disableInterpretedPlan(generated);
            Slice source = utf8Slice("xabc/xd/");
            assertThat(generated.find(source)).as(expression).isTrue();
            assertThat(generated.count(source)).as(expression).isEqualTo(expression.startsWith("^") ? 1 : 2);
            assertThat(generated.findResult(source).groupUtf8("name")).as(expression).isEqualTo("abc");
            RegexpMatcher generatedMatcher = generated.matcher(source);
            assertThat(generatedMatcher.find()).as(expression).isTrue();
            assertThat(generatedMatcher.group("name")).as(expression).isEqualTo(utf8Slice("abc"));
        }
    }

    @Test
    public void testRe2GeneratedClassDeclaresTheEntriesThatReachThePlan()
    {
        // One pattern for each route of a full-Slice entry. A retained literal kernel answers
        // find, matches, and lookingAt, and count makes the plan's single attempt. A
        // start-anchored plan answers every entry with its attempt. An unanchored plan answers
        // every entry with its search, counting with a search loop, and a dense one hands boolean
        // find to the ordinary engine after a capture-free search.
        record EntryCase(String expression, Set<String> entries) {}

        for (EntryCase entryCase : List.of(
                new EntryCase("^(a)", Set.of("count")),
                new EntryCase("^x(?P<name>[^/]+)/", Set.of("find", "count", "matches", "lookingAt")),
                new EntryCase("x(?P<name>[^/]+)/", Set.of("find", "count", "matches", "lookingAt")),
                new EntryCase("[0-9]([0-9]*)zz", Set.of("find", "count", "matches", "lookingAt", "searchBeforeHandoff")))) {
            Re2 generated = Re2.compile(utf8Slice(entryCase.expression()), Re2.Options.defaults().setGenerateBytecode(true));
            assertThat(generated.usesGeneratedBytecode()).as(entryCase.expression()).isTrue();
            assertThat(declaredEntries(generated)).as(entryCase.expression()).isEqualTo(entryCase.entries());
        }
    }

    @Test
    public void testJavaPublicCallsRunThePlan()
            throws ReflectiveOperationException
    {
        // The second pattern's Java end matches before the final CR LF.
        for (PlanCase planCase : List.of(new PlanCase("^https?://([^/]+)", "https://höst/path"), new PlanCase("^x([a-z]+)$", "xab\r\n"))) {
            Slice pattern = utf8Slice(planCase.expression());
            JavaRegexp interpreted = JavaRegexp.compile(pattern);
            JavaRegexp generated = JavaRegexp.compile(pattern, JAVA_GENERATING);
            assertThat(generated.usesGeneratedBytecode()).as(planCase.expression()).isTrue();
            // Each plan reaches every full-Slice entry, so the generated class declares them all.
            // A start-anchored pattern matches at most once, so count makes one attempt, also
            // when the plan evaluates a Java end the DFA cannot.
            assertThat(declaredEntries(generated)).as(planCase.expression()).isEqualTo(Set.of("find", "count", "matches", "lookingAt"));
            assertThat(interpreted.scanPlanCount()).as(planCase.expression()).isEqualTo(CompiledPattern.ScanPlanCount.SINGLE_ATTEMPT);
            // Make ordinary program execution unable to succeed, and the generated pattern's
            // interpreted plan too, so these calls pass only if they run on the plan or its class.
            disableOrdinaryEngine(interpreted);
            disableOrdinaryEngine(generated);
            disableInterpretedPlan(generated);
            Matcher jdk = Pattern.compile(planCase.expression()).matcher(planCase.text());
            assertThat(jdk.find()).as(planCase.expression()).isTrue();
            Slice source = utf8Slice(planCase.text());
            assertThat(interpreted.countMatches(source)).as(planCase.expression()).isEqualTo(1);
            for (Compiled regexp : List.of(new Compiled("interpreted", interpreted), new Compiled("generated", generated))) {
                String description = regexp.name() + " " + planCase.expression();
                assertThat(regexp.pattern().find(source)).as(description).isTrue();
                assertThat(regexp.pattern().count(source)).as(description).isEqualTo(1);
                assertThat(regexp.pattern().findResult(source).groupUtf8(1)).as(description).isEqualTo(jdk.group(1));
                RegexpMatcher matcher = regexp.pattern().matcher(source);
                assertThat(matcher.find()).as(description).isTrue();
                assertThat(matcher.group(1)).as(description).isEqualTo(utf8Slice(jdk.group(1)));
            }
        }

        // A generated unanchored plan reaches every full-Slice entry too.
        assertThat(declaredEntries(JavaRegexp.compile(utf8Slice("x([^/]+)/"), JAVA_GENERATING))).isEqualTo(Set.of("find", "count", "matches", "lookingAt"));
    }

    @Test
    public void testRustPublicCallsRunThePlan()
            throws ReflectiveOperationException
    {
        for (RustRegexp.Options options : List.of(RustRegexp.Options.defaults(), RUST_GENERATING)) {
            boolean generate = options.generateBytecode();
            String name = generate ? "generated" : "interpreted";
            RustRegexp anchored = RustRegexp.compile(utf8Slice("^https?://([^/]+)"), options);
            RustRegexp unanchored = RustRegexp.compile(utf8Slice("x([^/]+)/"), options);
            assertThat(anchored.usesGeneratedBytecode()).as(name).isEqualTo(generate);
            assertThat(unanchored.usesGeneratedBytecode()).as(name).isEqualTo(generate);
            // Make ordinary program execution unable to succeed, and a generated pattern's
            // interpreted plan too, so these calls pass only if they run on the plan or its class.
            for (RustRegexp regexp : List.of(anchored, unanchored)) {
                disableOrdinaryEngine(regexp);
                if (generate) {
                    // Each plan reaches every full-Slice entry, so the generated class declares them all.
                    assertThat(declaredEntries(regexp)).as(regexp.pattern().toStringUtf8()).isEqualTo(Set.of("find", "count", "matches", "lookingAt"));
                    disableInterpretedPlan(regexp);
                }
            }
            Slice source = utf8Slice("https://höst/path");
            int[] groups = new int[4];
            assertThat(anchored.find(source)).as(name).isTrue();
            assertThat(anchored.find(source, 0, source.length())).as(name).isTrue();
            assertThat(anchored.findResult(source).groupUtf8(1)).as(name).isEqualTo("höst");
            assertThat(anchored.findInto(source, groups)).as(name).isTrue();
            assertThat(groups).as(name).containsExactly(0, 13, 8, 13);
            assertThat(anchored.lookingAt(source)).as(name).isTrue();
            assertThat(anchored.lookingAtResult(source).groupUtf8(1)).as(name).isEqualTo("höst");
            assertThat(anchored.matches(utf8Slice("https://höst"))).as(name).isTrue();
            assertThat(anchored.count(source)).as(name).isEqualTo(1);
            RegexpMatcher matcher = anchored.matcher(source);
            assertThat(matcher.find()).as(name).isTrue();
            assertThat(matcher.group(1)).as(name).isEqualTo(utf8Slice("höst"));

            Slice unanchoredSource = utf8Slice("x/xéb/xc/");
            assertThat(unanchored.find(unanchoredSource)).as(name).isTrue();
            assertThat(unanchored.find(unanchoredSource, 1, unanchoredSource.length())).as(name).isTrue();
            assertThat(unanchored.findResult(unanchoredSource).groupUtf8(1)).as(name).isEqualTo("éb");
            assertThat(unanchored.count(unanchoredSource)).as(name).isEqualTo(2);
            assertThat(matches(unanchored.matcher(unanchoredSource))).as(name).isEqualTo("[2:7 3:6 ][7:10 8:9 ]");
        }
    }

    @Test
    public void testForcedHandoffSkipsThePlan()
    {
        Slice pattern = utf8Slice("x([^/]+)/");
        // A forced handoff continues every unanchored search on the ordinary engine before the
        // plan's first attempt, which would match here, so with that engine unable to succeed it
        // finds nothing.
        Slice source = utf8Slice("xéb/xc/");
        for (NamedFrontend frontend : List.of(new NamedFrontend("RE2", re2(Re2.Options.defaults())), new NamedFrontend("Java", JAVA), new NamedFrontend("Rust", RUST))) {
            for (boolean generate : List.of(false, true)) {
                String description = frontend.name() + (generate ? " generated" : " interpreted");
                CompiledPattern handoff = frontend.frontend().compile(pattern, Route.HANDOFF, generate);
                assertThat(handoff.usesScanPlanForDiagnostics()).as(description).isTrue();
                assertThat(handoff.usesGeneratedBytecode()).as(description).isEqualTo(generate);
                disableOrdinaryEngine(handoff);
                assertThat(handoff.find(source)).as(description).isFalse();
                assertThat(handoff.count(source)).as(description).isZero();
            }
        }
    }

    @Test
    public void testRe2PlansMatchTheOrdinaryEngine()
    {
        for (NamedOptions options : RE2_OPTIONS) {
            for (PlanCase planCase : RE2_PLAN_CASES) {
                Random random = new Random(planCase.expression().hashCode());
                String description = planCase.expression() + " " + options.name();
                // Never-newline takes the newline out of a leading run, which then stops at more
                // than its delimiter, and never-capture leaves an unanchored pattern without the
                // capture its plan needs, so the ordinary engine keeps those patterns.
                int flags = options.options().parseFlags();
                boolean leadingRun = planCase.expression().startsWith("([^");
                boolean unanchored = !planCase.expression().startsWith("^");
                // A pattern with an ASCII-folded literal keeps the engine too.
                boolean folded = TestScanPlan.hasAsciiFoldedLiteral(RegexpParser.parse(utf8Slice(planCase.expression()), flags).regexp());
                boolean planned = !((flags & Regexp.NEVER_NEWLINE) != 0 && leadingRun) && !((flags & Regexp.NEVER_CAPTURE) != 0 && unanchored) && !folded;
                assertMatchesOrdinaryEngine(description, re2(options.options()), planCase.expression(), planned, sources(random, planCase.witness()));
            }
        }
        // The long cases hand off in the middle of a search: at the next candidate after the work
        // budget ends the first failed attempt, and after the eighth of eight dense failures of
        // boolean find by failure density. The bytes a run of some non-ASCII characters scans
        // count toward the budget in both executors.
        for (String expression : List.of("x([^z]+)zq", "x([^z\\x{85}]+)zq", "([^/]+)/([^!]+)!x")) {
            Slice witness = re2Witness(expression);
            assertThat(re2Plan(expression).search(witness, 0, witness.length(), 0, false, false, null)).as(expression).isEqualTo(~1);
        }
        Slice dense = re2Witness("[0-9]([0-9]*)zz");
        assertThat(re2Plan("[0-9]([0-9]*)zz").searchBeforeHandoff(dense, 0, dense.length(), 0)).isEqualTo(~(dense.toStringUtf8().indexOf('8') + 1));
        // The four excluded ASCII bytes keep this a run rather than a delimited capture, so the
        // case reaches the run's vector scan.
        assertThat(re2Plan("^x([^/:?#]+)/$").operationsForDiagnostics()).isEqualTo("LITERAL,RE2_RUN,LITERAL,END");
        // The U+0085 keeps this a run of some non-ASCII characters, so the case reaches its scan.
        assertThat(re2Plan("^x([^/\\x{85}]+)/").operationsForDiagnostics()).isEqualTo("LITERAL,RE2_SET_RUN,LITERAL");
        // A failed attempt resumes past the run of some non-ASCII characters it read, so each
        // run of digits is one candidate rather than one per digit.
        assertThat(re2Plan("([0-9][0-9é]*)=x").candidateAttemptsForDiagnostics(utf8Slice("123é=y 456é=x"))).isEqualTo(2);
        // An attempt at a candidate the scan found at a lead byte runs the leading one-character
        // run, which reads the whole long s, rather than skipping one byte of it.
        ScanPlan leadingCharacter = re2Plan("([sS\\x{17F}][a-z]*)=").booleanPlan();
        assertThat(leadingCharacter.operationsForDiagnostics()).isEqualTo("RE2_SET_RUN,RUN,LITERAL");
        assertThat(leadingCharacter.unanchoredAttemptForDiagnostics(utf8Slice("ſa="), 0, false, false, null)).isEqualTo(4);
    }

    @Test
    public void testJavaPlansMatchJdk()
    {
        for (PlanCase planCase : JAVA_PLAN_CASES) {
            Pattern jdk = Pattern.compile(planCase.expression());
            assertThat(jdk.matcher(planCase.text()).find()).as(planCase.expression()).isTrue();
            for (Compiled regexp : planned(JAVA, planCase.expression())) {
                for (String input : inputs(planCase.text(), JAVA_LINE_ENDS)) {
                    assertThat(javaResults(regexp.pattern(), input)).as("%s %s on [%s]", regexp.name(), planCase.expression(), input).isEqualTo(javaResults(jdk, input));
                }
            }
        }
        // A partial run's minimum rejects a terminator right after the x, which no input above
        // puts there.
        String partial = "^x(.+)";
        String rejected = "x\u2028é";
        Pattern jdk = Pattern.compile(partial);
        assertThat(jdk.matcher(rejected).find()).isFalse();
        for (Compiled regexp : planned(JAVA, partial)) {
            assertThat(javaResults(regexp.pattern(), rejected)).as(regexp.name()).isEqualTo(javaResults(jdk, rejected));
        }
        // A run-led plan ending in `$`, interpreted and generated, matches as the JDK does. Under
        // UNIX_LINES `$` matches at the end and before a final line feed only; without it, also
        // before the other final terminators. Either way it matches before the line feed that ends
        // the input, not before one that another line follows.
        for (String expression : List.of("(?d)([a-z][a-z]*)=([a-z]*)$", "([a-z][a-z]*)=([a-z]*)$")) {
            Pattern runLed = Pattern.compile(expression);
            for (Compiled regexp : planned(JAVA, expression)) {
                assertThat(regexp.pattern().usesScanPlanForDiagnostics()).as("%s %s", regexp.name(), expression).isTrue();
                assertThat(regexp.pattern().usesGeneratedBytecode()).as("%s %s", regexp.name(), expression).isEqualTo(regexp.name().startsWith("generated"));
                for (String input : List.of("a=b", "a=b\n", "a=b\nc", "a=b\n\n", "a=b\nc=d", "a=b\nc=d\n", "x a=\n", "a=b\r\n")) {
                    assertThat(javaResults(regexp.pattern(), input)).as("%s %s on [%s]", regexp.name(), expression, input).isEqualTo(javaResults(runLed, input));
                }
            }
        }
    }

    @Test
    public void testJavaPlansMatchTheOrdinaryEngineOnMalformedInput()
    {
        // The JDK reads text, not bytes, so the ordinary engine decides malformed UTF-8.
        for (PlanCase planCase : JAVA_PLAN_CASES) {
            byte[] witness = planCase.witness();
            List<Slice> sources = new ArrayList<>(sources(new Random(planCase.expression().hashCode()), witness));
            for (byte[] ending : JAVA_MALFORMED_ENDINGS) {
                byte[] padded = Arrays.copyOf(witness, witness.length + ending.length + 1);
                System.arraycopy(ending, 0, padded, witness.length, ending.length);
                // Hide a byte after the view; after an E2 80 ending it would complete U+2028.
                padded[padded.length - 1] = (byte) 0xA8;
                sources.add(wrappedBuffer(padded).slice(0, padded.length - 1));
            }
            assertMatchesOrdinaryEngine(planCase.expression(), JAVA, planCase.expression(), plans(planCase.expression()), sources);
        }
    }

    @Test
    public void testRustPlansMatchTheOrdinaryEngine()
    {
        // No JDK oracle exists for Rust, so the pattern compiled without its plan decides, on the
        // witness with each line end and on malformed UTF-8. Outside byte mode, results on
        // malformed UTF-8 are unspecified, but a plan must still report what the ordinary engine
        // reports. In byte mode, that is the crate's result.
        for (Frontend frontend : List.of(RUST, RUST_BYTES)) {
            String mode = frontend == RUST ? "str" : "bytes";
            for (PlanCase planCase : RUST_PLAN_CASES) {
                assertThat(frontend.compile(utf8Slice(planCase.expression()), Route.ORDINARY, false).find(wrappedBuffer(planCase.witness()))).as(planCase.expression()).isTrue();
                List<Slice> sources = new ArrayList<>();
                for (String input : inputs(planCase.text(), RUST_LINE_ENDS)) {
                    sources.add(utf8Slice(input));
                }
                sources.addAll(sources(new Random(planCase.expression().hashCode()), planCase.witness()));
                assertMatchesOrdinaryEngine(mode + " " + planCase.expression(), frontend, planCase.expression(), plans(planCase.expression()), sources);
            }
        }
        // A partial run's minimum rejects a U+0085 right after the x, which no input above puts
        // there.
        String partial = "^x(\\w+)";
        Slice rejected = utf8Slice("x\u0085é");
        assertThat(RUST.compile(utf8Slice(partial), Route.ORDINARY, false).find(rejected)).isFalse();
        assertMatchesOrdinaryEngine(partial, RUST, partial, true, List.of(rejected));
    }

    @Test
    public void testRustPlanCountsSharedMemberTableOnce()
    {
        // Both runs of \w read one member table, which the plan's size counts once. The ASCII
        // classes give the same operations without a table.
        ScanPlan unicode = RustRegexp.compile(utf8Slice("^(\\w+):(\\w+)/$")).scanPlan();
        ScanPlan ascii = RustRegexp.compile(utf8Slice("^((?-u:\\w)+):((?-u:\\w)+)/$")).scanPlan();
        assertThat(unicode.operationsForDiagnostics()).isEqualTo("RE2_SET_RUN,LITERAL,RE2_SET_RUN,LITERAL,END");
        assertThat(ascii.operationCount()).isEqualTo(unicode.operationCount());
        Utf8MemberTable table = unicode.step(0).run().nonAsciiMembers();
        assertThat(table).isNotNull();
        assertThat(unicode.step(2).run().nonAsciiMembers()).isSameAs(table);
        assertThat(unicode.estimatedRetainedSize() - runSizes(unicode) - (ascii.estimatedRetainedSize() - runSizes(ascii))).isEqualTo(table.estimatedRetainedSize());
    }

    private static long runSizes(ScanPlan plan)
    {
        long size = 0;
        for (int operation = 0; operation < plan.operationCount(); operation++) {
            ScanPlanRun run = plan.step(operation).run();
            if (run != null) {
                size += run.estimatedRetainedSize();
            }
        }
        return size;
    }

    @Test
    public void testRe2GoldenPatternsSelectingPlans()
    {
        // TestUpstreamPublicMatch runs these patterns on their plans against goldens from pinned
        // native RE2, malformed inputs included. The other malformed goldens, such as the bare dot, run,
        // and counted-run patterns, select no plan and check only the ordinary engine.
        TreeSet<String> planned = new TreeSet<>();
        for (GoldenJsonl.JsonObject testCase : GoldenJsonl.readObjects("io/airlift/regulator/upstream_public_match.jsonl")) {
            if (testCase.getString("encoding").equals("utf8") && !testCase.getBoolean("longest") && !testCase.getString("patternHex").equals("-")) {
                Slice pattern = wrappedBuffer(HexFormat.of().parseHex(testCase.getString("patternHex")));
                if (Re2.compile(pattern).usesScanPlanForDiagnostics()) {
                    planned.add(pattern.toStringUtf8());
                }
            }
        }
        assertThat(planned).containsExactly("([^/]+)/", "^a(?s).*$", "^a.*$", "^abcdef(.*)$", "^x([^/]+)/", "a((?s).*)", "a(.*)", "a(.*)$");
    }

    @Test
    public void testRe2RandomPlansMatchTheOrdinaryEngine()
    {
        int[] plansPerShape = new int[9];
        int plansWithRuns = 0;
        int plansWithDelimitedCaptures = 0;
        int plansWithSetRuns = 0;
        int plansWithMovedProbes = 0;
        for (long seed : new long[] {211, 223, 227}) {
            Random random = new Random(seed);
            for (int iteration = 0; iteration < 200; iteration++) {
                PatternWitness sequence = generatedSequence(random, 0);
                String flags = List.of("", "(?s)", "(?i)").get(random.nextInt(3));
                NamedDistribution distribution = PROBE_DISTRIBUTIONS.get(random.nextInt(PROBE_DISTRIBUTIONS.size()));
                Frontend frontend = re2(Re2.Options.defaults().setByteFrequencies(distribution.frequencies()));
                String lead = PROBED_LEADS.get(random.nextInt(PROBED_LEADS.size()));
                List<PatternWitness> shapes = randomShapes(random, flags, sequence, lead, "\\z", false);
                for (int shape = 0; shape < shapes.size(); shape++) {
                    String expression = shapes.get(shape).pattern();
                    byte[] witness = shapes.get(shape).text().getBytes(UTF_8);
                    String description = expression + " " + distribution.name();
                    CompiledPattern planned = assertPlanMatchesOrdinaryEngine(description, frontend, expression, sources(random, witness));
                    if (planned == null) {
                        continue;
                    }
                    // Every planned pattern has a known match, not only random misses.
                    assertThat(planned.find(wrappedBuffer(witness))).as(description).isTrue();
                    plansPerShape[shape]++;
                    String operations = re2Plan(expression).operationsForDiagnostics();
                    plansWithRuns += operations.contains("RE2_RUN") ? 1 : 0;
                    plansWithDelimitedCaptures += operations.contains("RE2_DELIMITED_CAPTURE") ? 1 : 0;
                    plansWithSetRuns += operations.contains("RE2_SET_RUN") ? 1 : 0;
                    plansWithMovedProbes += movedProbe(planned) ? 1 : 0;
                }
            }
        }
        assertThat(Arrays.stream(plansPerShape).min().orElseThrow()).as("fewest plans of one shape").isGreaterThan(100);
        assertThat(plansWithRuns).as("plans with an RE2 run").isGreaterThan(1500);
        assertThat(plansWithDelimitedCaptures).as("plans with an RE2 delimited capture").isGreaterThan(150);
        assertThat(plansWithSetRuns).as("plans with an RE2 set run").isGreaterThan(400);
        assertThat(plansWithMovedProbes).as("plans probing a leading literal past its first byte").isGreaterThan(30);
    }

    @Test
    public void testJavaRandomPlansMatchTheOrdinaryEngine()
    {
        // The shared shapes, ending in Java's $ or \Z, either of which also matches before a final
        // line terminator, and one more: a Java end right after a final run.
        int[] plansPerShape = new int[10];
        int plansWithJavaEnds = 0;
        int plansWithJavaEndsAfterRuns = 0;
        int declinedJavaEndsAfterRuns = 0;
        int plansWithMovedProbes = 0;
        for (long seed : new long[] {229, 233, 239}) {
            Random random = new Random(seed);
            for (int iteration = 0; iteration < 200; iteration++) {
                PatternWitness sequence = generatedSequence(random, 0);
                String flags = List.of("", "(?s)", "(?d)", "(?i)").get(random.nextInt(4));
                NamedDistribution distribution = PROBE_DISTRIBUTIONS.get(random.nextInt(PROBE_DISTRIBUTIONS.size()));
                Frontend frontend = java(() -> JavaRegexp.Options.defaults().setByteFrequencies(distribution.frequencies()));
                String lead = PROBED_LEADS.get(random.nextInt(PROBED_LEADS.size()));
                PatternWitness finalRun = JAVA_FINAL_RUNS.get(random.nextInt(JAVA_FINAL_RUNS.size()));
                String beforeEnd = flags + (random.nextBoolean() ? "^x(" : "x(") + sequence.pattern() + ")(" + finalRun.pattern() + ")";
                String endAfterRun = beforeEnd + (random.nextBoolean() ? "$" : "\\Z");
                List<PatternWitness> shapes = randomShapes(random, flags, sequence, lead, "\\Z", true);
                shapes.add(8, new PatternWitness(endAfterRun, "x" + sequence.text() + finalRun.text()));
                for (int shape = 0; shape < shapes.size(); shape++) {
                    String expression = shapes.get(shape).pattern();
                    String witnessText = shapes.get(shape).text();
                    byte[] witness = witnessText.getBytes(UTF_8);
                    List<Slice> sources = new ArrayList<>(sources(random, witness));
                    for (String lineEnd : JAVA_LINE_ENDS.subList(1, JAVA_LINE_ENDS.size())) {
                        sources.add(utf8Slice(witnessText + lineEnd));
                    }
                    String description = expression + " " + distribution.name();
                    CompiledPattern planned = assertPlanMatchesOrdinaryEngine(description, frontend, expression, sources);
                    if (planned == null) {
                        // A pattern ending in a final run that selects no plan with its Java end
                        // but one with \z in its place is declined by the Java end rule alone.
                        // Under (?d) its end is not a Java end, so it is not counted.
                        boolean javaEndAfterRun = expression.equals(endAfterRun) && !flags.equals("(?d)");
                        if (javaEndAfterRun && frontend.compile(utf8Slice(beforeEnd + "\\z"), Route.PLAN, false).usesScanPlanForDiagnostics()) {
                            declinedJavaEndsAfterRuns++;
                        }
                        continue;
                    }
                    // Every planned pattern has a known match, not only random misses.
                    assertThat(planned.find(wrappedBuffer(witness))).as(description).isTrue();
                    plansPerShape[shape]++;
                    ScanPlan plan = planned.scanPlan();
                    if (plan != null && plan.hasJavaFinalEnd()) {
                        plansWithJavaEnds++;
                        plansWithJavaEndsAfterRuns += expression.equals(endAfterRun) ? 1 : 0;
                    }
                    plansWithMovedProbes += movedProbe(planned) ? 1 : 0;
                }
            }
        }
        assertThat(Arrays.stream(plansPerShape).min().orElseThrow()).as("fewest plans of one shape").isGreaterThan(100);
        assertThat(plansWithJavaEnds).as("plans with a Java end").isGreaterThan(300);
        assertThat(plansWithJavaEndsAfterRuns).as("plans with a Java end after a final run").isGreaterThan(50);
        assertThat(declinedJavaEndsAfterRuns).as("patterns the Java end rule declines").isGreaterThan(50);
        assertThat(plansWithMovedProbes).as("plans probing a leading literal past its first byte").isGreaterThan(30);
    }

    @Test
    public void testRustRandomPlansMatchTheOrdinaryEngine()
    {
        // The shared shapes, where Rust's $ is \z, with Rust's Perl classes among the atoms. The
        // pattern compiled without its plan reads Unicode classes slowly, so there are half as
        // many iterations.
        int[] plansPerShape = new int[9];
        int plansWithUnicodeSetRuns = 0;
        int plansWithMovedProbes = 0;
        for (long seed : new long[] {241, 251, 257}) {
            Random random = new Random(seed);
            for (int iteration = 0; iteration < 100; iteration++) {
                PatternWitness sequence = generatedSequence(random, 0, RUST_PERL_CLASSES);
                String flags = List.of("", "(?s)", "(?i)").get(random.nextInt(3));
                NamedDistribution distribution = PROBE_DISTRIBUTIONS.get(random.nextInt(PROBE_DISTRIBUTIONS.size()));
                Frontend frontend = rust(() -> RustRegexp.Options.defaults().setByteFrequencies(distribution.frequencies()));
                String lead = PROBED_LEADS.get(random.nextInt(PROBED_LEADS.size()));
                List<PatternWitness> shapes = randomShapes(random, flags, sequence, lead, "\\z", false);
                for (int shape = 0; shape < shapes.size(); shape++) {
                    String expression = shapes.get(shape).pattern();
                    byte[] witness = shapes.get(shape).text().getBytes(UTF_8);
                    String description = expression + " " + distribution.name();
                    CompiledPattern planned = assertPlanMatchesOrdinaryEngine(description, frontend, expression, sources(random, witness));
                    if (planned == null) {
                        continue;
                    }
                    // Every planned pattern has a known match, not only random misses.
                    assertThat(planned.find(wrappedBuffer(witness))).as(description).isTrue();
                    plansPerShape[shape]++;
                    // A Unicode Perl class supplies a set run when the plan has more set runs than
                    // the plan, if any, of the expression with each such class in its ASCII form.
                    String asciiClasses = UNICODE_PERL_CLASS.matcher(expression).replaceAll("(?-u:$0)");
                    plansWithUnicodeSetRuns += setRuns(planned) > setRuns(frontend.compile(utf8Slice(asciiClasses), Route.PLAN, false)) ? 1 : 0;
                    plansWithMovedProbes += movedProbe(planned) ? 1 : 0;
                }
            }
        }
        assertThat(Arrays.stream(plansPerShape).min().orElseThrow()).as("fewest plans of one shape").isGreaterThan(80);
        assertThat(plansWithUnicodeSetRuns).as("plans with a set run from a Unicode Perl class").isGreaterThan(300);
        assertThat(plansWithMovedProbes).as("plans probing a leading literal past its first byte").isGreaterThan(20);
    }

    /// Returns the shapes of random plans, each with its witness: end-anchored, partial,
    /// compacted with a tail, unanchored, led by a run, ending in a captured run when anchored and
    /// unanchored, partial with a delimited capture after the sequence, and unanchored led by a
    /// multi-byte literal. The end-anchored shape ends in `$` or `otherEnd`, and the compacted
    /// one too when `tailEnds` is set, and in `$` otherwise.
    private static List<PatternWitness> randomShapes(Random random, String flags, PatternWitness sequence, String lead, String otherEnd, boolean tailEnds)
    {
        String pattern = sequence.pattern();
        String text = sequence.text();
        return new ArrayList<>(List.of(
                new PatternWitness(flags + "^x(" + pattern + ")!" + (random.nextBoolean() ? "$" : otherEnd), "x" + text + "!"),
                new PatternWitness(flags + "^x(" + pattern + ")", "x" + text),
                new PatternWitness(flags + "^x" + pattern + "([^/]*)/.*" + (tailEnds && !random.nextBoolean() ? otherEnd : "$"), "x" + text + "a/b"),
                new PatternWitness(flags + "x(" + pattern + ")!" + (random.nextBoolean() ? "$" : ""), "x" + text + "!"),
                new PatternWitness(flags + "([^:]+):(" + pattern + ")!", "k:" + text + "!"),
                new PatternWitness(flags + "^x(" + pattern + ")([^/]+)", "x" + text + "ab"),
                new PatternWitness(flags + "x(" + pattern + ")(.+)", "x" + text + "ab"),
                new PatternWitness(flags + "^abc" + pattern + "([^:]+):", "abc" + text + "v:"),
                new PatternWitness(flags + lead + "(" + pattern + ")!", lead + text + "!")));
    }

    /// Compares the pattern's compiles as [#assertMatchesOrdinaryEngine] does when it selects a
    /// plan. Returns the planned pattern, or `null`, comparing nothing, when it selects none.
    private static CompiledPattern assertPlanMatchesOrdinaryEngine(String description, Frontend frontend, String expression, List<Slice> sources)
    {
        CompiledPattern actual = frontend.compile(utf8Slice(expression), Route.PLAN, false);
        if (!actual.usesScanPlanForDiagnostics()) {
            return null;
        }
        assertMatchesOrdinaryEngine(description, frontend, expression, true, sources);
        return actual;
    }

    /// Compares the operations of each compile [#planned] returns, which uses a plan exactly when
    /// `planned` is set and generates bytecode for every plan, with those of the pattern compiled
    /// without its plan, on each source. A front end compiles under its own rules.
    private static void assertMatchesOrdinaryEngine(String description, Frontend frontend, String expression, boolean planned, List<Slice> sources)
    {
        CompiledPattern expected = frontend.compile(utf8Slice(expression), Route.ORDINARY, false);
        List<Compiled> compiles = planned(frontend, expression);
        for (Compiled compiled : compiles) {
            assertThat(compiled.pattern().usesScanPlanForDiagnostics()).as("%s %s", compiled.name(), description).isEqualTo(planned);
            assertThat(compiled.pattern().usesGeneratedBytecode()).as("%s %s", compiled.name(), description).isEqualTo(planned && compiled.name().startsWith("generated"));
        }
        for (Slice source : sources) {
            String sourceDescription = description + " on " + HexFormat.of().formatHex(source.getBytes());
            List<String> expectedResults = operations(expected, source);
            for (Compiled compiled : compiles) {
                assertThat(operations(compiled.pattern(), source)).as("%s %s", compiled.name(), sourceDescription).isEqualTo(expectedResults);
            }
        }
    }

    /// Returns the pattern compiled with its plan and with its plan forced to hand every
    /// unanchored search to the ordinary engine, each interpreted and with generated bytecode.
    private static List<Compiled> planned(Frontend frontend, String expression)
    {
        Slice pattern = utf8Slice(expression);
        return List.of(
                new Compiled("plan", frontend.compile(pattern, Route.PLAN, false)),
                new Compiled("handoff", frontend.compile(pattern, Route.HANDOFF, false)),
                new Compiled("generated", frontend.compile(pattern, Route.PLAN, true)),
                new Compiled("generated handoff", frontend.compile(pattern, Route.HANDOFF, true)));
    }

    private static Frontend re2(Re2.Options options)
    {
        return (pattern, route, generate) -> {
            Re2.Options compileOptions = options.copy().setGenerateBytecode(generate);
            return switch (route) {
                case ORDINARY -> Re2.compileWithoutScanPlanForTesting(pattern, compileOptions);
                case PLAN -> Re2.compile(pattern, compileOptions);
                case HANDOFF -> Re2.compileForcingScanPlanHandoffForTesting(pattern, compileOptions);
            };
        };
    }

    private static Frontend java(Supplier<JavaRegexp.Options> options)
    {
        return (pattern, route, generate) -> {
            JavaRegexp.Options compileOptions = options.get().setGenerateBytecode(generate);
            return switch (route) {
                case ORDINARY -> JavaRegexp.compileWithoutScanPlanForTesting(pattern, compileOptions);
                case PLAN -> JavaRegexp.compile(pattern, compileOptions);
                case HANDOFF -> JavaRegexp.compileForcingScanPlanHandoffForTesting(pattern, compileOptions);
            };
        };
    }

    private static Frontend rust(Supplier<RustRegexp.Options> options)
    {
        return (pattern, route, generate) -> {
            RustRegexp.Options compileOptions = options.get().setGenerateBytecode(generate);
            return switch (route) {
                case ORDINARY -> RustRegexp.compileWithoutScanPlanForTesting(pattern, compileOptions);
                case PLAN -> RustRegexp.compile(pattern, compileOptions);
                case HANDOFF -> RustRegexp.compileForcingScanPlanHandoffForTesting(pattern, compileOptions);
            };
        };
    }

    /// Returns whether a Java or Rust plan case selects a plan: every case does but those with an
    /// ASCII-folded literal.
    private static boolean plans(String expression)
    {
        return !expression.startsWith("(?i") || PLANNED_FOLDS.contains(expression);
    }

    /// Returns the witness alone, doubled after a lead, and without its last byte, and with each
    /// malformed sequence and boundary character inserted at a random position, substituted for
    /// the byte before it, wrapped around the witness, and appended. Each is a view between
    /// continuation bytes, which would complete a truncated sequence at its end, so a trailing run
    /// that read past the view would change a result.
    private static List<Slice> sources(Random random, byte[] witness)
    {
        List<byte[]> sources = new ArrayList<>();
        sources.add(witness);
        sources.add(concat("lead x".getBytes(UTF_8), witness, witness));
        sources.add(Arrays.copyOf(witness, witness.length - 1));
        for (List<byte[]> sequences : List.of(ACCEPTED_MALFORMED, REJECTED_MALFORMED, BOUNDARY_CHARACTERS)) {
            for (byte[] sequence : sequences) {
                int position = 1 + random.nextInt(witness.length);
                byte[] prefix = Arrays.copyOf(witness, position);
                byte[] suffix = Arrays.copyOfRange(witness, position, witness.length);
                sources.add(concat(prefix, sequence, suffix));
                sources.add(concat(Arrays.copyOf(prefix, position - 1), sequence, suffix));
                sources.add(concat(sequence, witness, sequence));
                sources.add(concat(witness, sequence));
            }
        }
        List<Slice> views = new ArrayList<>();
        for (byte[] source : sources) {
            DynamicSliceOutput output = new DynamicSliceOutput(source.length + 2);
            output.writeByte(0x80);
            output.writeBytes(source);
            output.writeByte(0x80);
            views.add(output.slice().slice(1, source.length));
        }
        return views;
    }

    /// Returns the witness with each line end appended, after a lead and doubled, and without its
    /// last character.
    private static List<String> inputs(String witness, List<String> lineEnds)
    {
        List<String> inputs = new ArrayList<>();
        for (String lineEnd : lineEnds) {
            inputs.add(witness + lineEnd);
        }
        inputs.add("lead x" + witness + witness);
        inputs.add(witness.substring(0, witness.offsetByCodePoints(witness.length(), -1)));
        return inputs;
    }

    /// Returns whether the pattern's plan probes a byte of its leading literal past the first.
    private static boolean movedProbe(CompiledPattern pattern)
    {
        ScanPlan plan = pattern.scanPlan();
        return plan != null && plan.leadingLiteralProbeOffsetForDiagnostics() > 0;
    }

    /// Returns the number of runs of some non-ASCII characters in the pattern's plan, or 0 when it
    /// has none.
    private static long setRuns(CompiledPattern pattern)
    {
        ScanPlan plan = pattern.scanPlan();
        return plan == null ? 0 : Arrays.stream(plan.operationsForDiagnostics().split(",")).filter("RE2_SET_RUN"::equals).count();
    }

    /// Returns the results of the public matching operations on `source`: boolean and
    /// capturing find, lookingAt, and matches, over the whole source and over ranges starting at
    /// 0, 1, and its middle and ending at or one byte before its end, with full, short, and null
    /// group buffers, count, an RE2 pattern's rewrites, matcher loops over the source and over
    /// regions without its first byte, its last byte, or both, retaining every group or a prefix
    /// of them, and a matcher's lookingAt, matches, and find from 1.
    private static List<String> operations(CompiledPattern pattern, Slice source)
    {
        List<String> results = new ArrayList<>();
        int length = source.length();
        Slice rewrite = utf8Slice(pattern.capturingGroupCount() == 0 ? "<\\0>" : "<\\1|\\0>");
        results.add(pattern.find(source) + " " + pattern.lookingAt(source) + " " + pattern.matches(source) + " " + pattern.count(source));
        if (pattern instanceof Re2 re2) {
            // Compare bytes, since different malformed results can decode to the same string.
            results.add(HexFormat.of().formatHex(re2.replaceFirst(source, rewrite).getBytes()));
            Re2.ReplaceAllResult replaced = re2.replaceAll(source, rewrite);
            results.add(replaced.replacementCount() + " " + HexFormat.of().formatHex(replaced.result().getBytes()));
            Slice extracted = re2.extract(source, rewrite);
            results.add(extracted == null ? "none" : HexFormat.of().formatHex(extracted.getBytes()));
        }
        results.add(describe(pattern.findResult(source)) + describe(pattern.lookingAtResult(source)) + describe(pattern.matchesResult(source)));
        int[] groups = new int[2 * (pattern.capturingGroupCount() + 1)];
        results.add(pattern.findInto(source, groups) + Arrays.toString(groups) +
                pattern.lookingAtInto(source, groups) + Arrays.toString(groups) +
                pattern.matchesInto(source, groups) + Arrays.toString(groups));
        // A null buffer requests no positions, and a short one a prefix of the groups.
        int[] prefix = new int[2 * Math.max(1, pattern.capturingGroupCount())];
        results.add(pattern.findInto(source, null) + " " + pattern.findInto(source, prefix) + Arrays.toString(prefix) +
                pattern.lookingAtInto(source, prefix) + Arrays.toString(prefix) +
                pattern.matchesInto(source, prefix) + Arrays.toString(prefix));
        for (int start : new int[] {0, 1, length / 2}) {
            if (start > length) {
                continue;
            }
            for (int end : new int[] {length, length - 1}) {
                if (end < start) {
                    continue;
                }
                results.add(start + ".." + end + " " + pattern.find(source, start, end) + " " + pattern.lookingAt(source, start, end) + " " + pattern.matches(source, start, end));
                results.add(describe(pattern.findResult(source, start, end)) +
                        describe(pattern.lookingAtResult(source, start, end)) +
                        describe(pattern.matchesResult(source, start, end)));
                results.add(pattern.findInto(source, start, end, groups) + Arrays.toString(groups) +
                        pattern.lookingAtInto(source, start, end, groups) + Arrays.toString(groups) +
                        pattern.matchesInto(source, start, end, groups) + Arrays.toString(groups));
            }
        }
        results.add(matches(pattern.matcher(source)));
        results.add(matches(pattern.matcher(source, 0)) + matches(pattern.matcher(source, pattern.capturingGroupCount() / 2)));
        if (length > 1) {
            results.add(matches(pattern.matcher(source).reset(source, 1, length)) +
                    matches(pattern.matcher(source).reset(source, 0, length - 1)) +
                    matches(pattern.matcher(source).reset(source, 1, length - 1)));
        }
        RegexpMatcher matcher = pattern.matcher(source);
        results.add(matcher.lookingAt() + " " + matcher.matches());
        if (length > 0 && matcher.find(1)) {
            results.add(describe(matcher.toMatchResult()));
        }
        return results;
    }

    /// Returns boolean find, lookingAt, and matches; the same with every group; the matches of a
    /// matcher loop over the input and over a region without its first and last characters; and
    /// count, with UTF-8 byte offsets.
    private static List<String> javaResults(CompiledPattern regexp, String input)
    {
        Slice source = utf8Slice(input);
        List<String> results = new ArrayList<>();
        results.add(regexp.find(source) + " " + regexp.lookingAt(source) + " " + regexp.matches(source));
        results.add(describe(regexp.findResult(source)) + describe(regexp.lookingAtResult(source)) + describe(regexp.matchesResult(source)));
        results.add(matches(regexp.matcher(source)));
        int regionStart = utf8Offset(input, input.offsetByCodePoints(0, 1));
        int regionEnd = utf8Offset(input, input.offsetByCodePoints(input.length(), -1));
        results.add(regionStart <= regionEnd ? matches(regexp.matcher(source).reset(source, regionStart, regionEnd)) : "");
        results.add(String.valueOf(regexp.count(source)));
        return results;
    }

    private static List<String> javaResults(Pattern jdk, String input)
    {
        List<String> results = new ArrayList<>();
        Matcher find = jdk.matcher(input);
        Matcher lookingAt = jdk.matcher(input);
        Matcher matches = jdk.matcher(input);
        boolean found = find.find();
        boolean lookedAt = lookingAt.lookingAt();
        boolean matched = matches.matches();
        results.add(found + " " + lookedAt + " " + matched);
        results.add(describeJdk(found ? find : null, input) + describeJdk(lookedAt ? lookingAt : null, input) + describeJdk(matched ? matches : null, input));
        Matcher loop = jdk.matcher(input);
        StringBuilder loopMatches = new StringBuilder();
        long count = 0;
        while (loop.find()) {
            loopMatches.append(describeJdk(loop, input));
            count++;
        }
        results.add(loopMatches.toString());
        int regionStart = input.offsetByCodePoints(0, 1);
        int regionEnd = input.offsetByCodePoints(input.length(), -1);
        StringBuilder regionMatches = new StringBuilder();
        if (regionStart <= regionEnd) {
            Matcher region = jdk.matcher(input).region(regionStart, regionEnd);
            while (region.find()) {
                regionMatches.append(describeJdk(region, input));
            }
        }
        results.add(regionMatches.toString());
        results.add(String.valueOf(count));
        return results;
    }

    private static String describeJdk(java.util.regex.MatchResult result, String input)
    {
        if (result == null) {
            return "[none]";
        }
        StringBuilder description = new StringBuilder("[");
        for (int group = 0; group <= result.groupCount(); group++) {
            description.append(utf8Offset(input, result.start(group))).append(':').append(utf8Offset(input, result.end(group))).append(' ');
        }
        return description.append(']').toString();
    }

    private static int utf8Offset(String input, int utf16Offset)
    {
        if (utf16Offset < 0) {
            return -1;
        }
        return input.substring(0, utf16Offset).getBytes(UTF_8).length;
    }

    private static String matches(RegexpMatcher matcher)
    {
        StringBuilder matches = new StringBuilder();
        while (matcher.find()) {
            matches.append(describe(matcher.toMatchResult()));
        }
        return matches.toString();
    }

    private static String describe(MatchResult result)
    {
        if (result == null) {
            return "[none]";
        }
        StringBuilder description = new StringBuilder("[");
        for (int group = 0; group <= result.groupCount(); group++) {
            description.append(result.start(group)).append(':').append(result.end(group)).append(' ');
        }
        return description.append(']').toString();
    }

    private static ScanPlan re2Plan(String expression)
    {
        ParseResult parsed = RegexpParser.parse(utf8Slice(expression), Re2.Options.defaults().parseFlags());
        return ScanPlan.analyze(parsed.regexp(), parsed.capturingGroupCount(), false, parsed.caseFolding(), ByteFrequencies.uniform());
    }

    private static Slice re2Witness(String expression)
    {
        return wrappedBuffer(RE2_PLAN_CASES.stream().filter(planCase -> planCase.expression().equals(expression)).findFirst().orElseThrow().witness());
    }

    /// Returns the full-Slice `find`, `count`, `matches`, and `lookingAt` that the generated class
    /// of `pattern` declares, and its `searchBeforeHandoff` when full-Slice find hands off to the
    /// ordinary engine.
    private static Set<String> declaredEntries(CompiledPattern pattern)
    {
        Set<String> entries = Set.of("find", "count", "matches", "lookingAt");
        return Arrays.stream(pattern.getClass().getDeclaredMethods())
                .filter(method -> (entries.contains(method.getName()) && Arrays.equals(method.getParameterTypes(), new Class<?>[] {Slice.class})) ||
                        method.getName().equals("searchBeforeHandoff"))
                .map(Method::getName)
                .collect(toSet());
    }

    /// Makes every search of the pattern's interpreted plan and its boolean plan throw. A
    /// generated class holds the operations it needs, so it still answers.
    static void disableInterpretedPlan(CompiledPattern pattern)
            throws ReflectiveOperationException
    {
        ScanPlan plan = pattern.scanPlan();
        disableOperations(plan);
        if (plan.booleanPlan() != plan) {
            disableOperations(plan.booleanPlan());
        }
    }

    /// Makes every search of `plan` throw, leaving any separate boolean plan intact.
    private static void disableOperations(ScanPlan plan)
            throws ReflectiveOperationException
    {
        Arrays.fill(operations(plan), null);
    }

    /// Returns the operation array of `plan`, which its executors read on every call.
    private static Object[] operations(ScanPlan plan)
            throws ReflectiveOperationException
    {
        Field steps = ScanPlan.class.getDeclaredField("steps");
        steps.setAccessible(true);
        return (Object[]) steps.get(plan);
    }

    private static byte[] concat(byte[]... parts)
    {
        DynamicSliceOutput output = new DynamicSliceOutput(16);
        for (byte[] part : parts) {
            output.writeBytes(part);
        }
        return output.slice().getBytes();
    }

    static byte[] bytes(int... values)
    {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) {
            bytes[index] = (byte) values[index];
        }
        return bytes;
    }
}
