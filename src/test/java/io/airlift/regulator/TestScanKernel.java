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

import io.airlift.regulator.ScanKernelGenerator.Attempt;
import io.airlift.regulator.ScanKernelGenerator.PatternRoutes;
import io.airlift.regulator.ScanKernelGenerator.TrinoRoutes;
import io.airlift.regulator.TestScanPlan.PatternWitness;
import io.airlift.regulator.TestScanPlan.QuadraticSearch;
import io.airlift.slice.Slice;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static io.airlift.regulator.TestScanPlan.MALFORMED_SEQUENCES;
import static io.airlift.regulator.TestScanPlan.QUADRATIC_SEARCHES;
import static io.airlift.regulator.TestScanPlan.URL;
import static io.airlift.regulator.TestScanPlan.generatedSequence;
import static io.airlift.regulator.TestScanPlan.randomSources;
import static io.airlift.regulator.TrinoLikeKernelGenerator.HUGE_METHOD_LIMIT;
import static io.airlift.slice.Slices.utf8Slice;
import static io.airlift.slice.Slices.wrappedBuffer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

public class TestScanKernel
{
    private static final String OPTIONAL_RETRIES = "^((a)?(b)?(c)?(d)?)abcd([^/]+)/$";
    private static final MethodType BOOLEAN_ATTEMPT = MethodType.methodType(boolean.class, Slice.class, int.class, int.class, boolean.class, int[].class);
    private static final MethodType UNANCHORED_ATTEMPT = MethodType.methodType(long.class, byte[].class, int.class, int.class, int.class, boolean.class, int[].class);
    private static final List<String> SYMBOLS = List.of("a", "b", "c", "d", "1", "x", "/", ":", "=", "&", "?", "!", ".", "\n", "\u0000", "é", "😀", "abcd", "https://", "www.");
    // The replacement callbacks: one that builds each replacement, one that ends replacement
    // early, and one that fails.
    private static final List<Function<List<Slice>, Slice>> CALLBACKS = List.of(
            TestScanPlan::callbackReplacement,
            _ -> null,
            groups -> {
                throw new IllegalStateException("callback failed with " + groups.size() + " groups");
            });
    // Every method of another class in this package that generated classes and their helpers
    // call. Generated code calls copies of the interpreter's scan helpers, because C2 compiles a
    // shared helper from the generated callers' profiles and the interpreter can then no longer
    // inline it. Methods outside this package belong to Slice or the JDK.
    private static final Set<String> GENERATED_CODE_CALLS = Set.of(
            "CompiledPattern.acceptsScanPlanArguments",
            "CompiledPattern.continueScanSearch",
            "CompiledPattern.finishScanSearch",
            "CompiledPattern.matchOnOrdinaryEngine",
            "CompiledPattern.reachesScanPlan",
            "CompiledPattern.requireInput",
            "JavaRegexp$CompiledScanJavaRegexp.<init>",
            "Re2$CompiledScanRe2.<init>",
            "RustRegexp$CompiledScanRustRegexp.<init>",
            "TrinoRegexp$CompiledScanTrinoRegexp.<init>",
            "TrinoRegexp.invalidGroup",
            "TrinoRegexp.newReplacementPlan",
            "TrinoRegexp.positionSearchStart",
            "TrinoReplacementPlan.addMatch",
            "TrinoReplacementPlan.build",
            "TrinoReplacementPlan.maximumCapturingGroup",
            "ScanKernelSupport.containsRequiredLiteral",
            "ScanKernelSupport.decode",
            "ScanKernelSupport.endsBeforeJavaFinalTerminator",
            "ScanKernelSupport.findByte",
            "ScanKernelSupport.findLiteral",
            "ScanKernelSupport.literalMatches",
            "ScanKernelSupport.re2RunMatch",
            "ScanKernelSupport.re2RunMatchBefore",
            "ScanKernelSupport.re2RunMatchMinimum",
            "ScanKernelSupport.re2SetRunMatch",
            "ScanKernelSupport.re2SetRunMatchMinimum",
            "ScanKernelSupport.readInt",
            "ScanKernelSupport.readLong",
            "ScanKernelSupport.readShort",
            "ScanKernelSupport.runFindCandidate",
            "ScanKernelSupport.runMatch",
            "ScanKernelSupport.runMatchMinimum",
            "ScanPlan$Step.first",
            "ScanPlan$Step.last",
            "ScanPlan$Step.lastOffset",
            "ScanPlan$Step.width",
            "ScanPlanRun.asciiStopNeedles",
            "ScanPlanRun.candidateNibbleTables",
            "ScanPlanRun.candidateScan",
            "ScanPlanRun.highestMember",
            "ScanPlanRun.isInverted",
            "ScanPlanRun.lowestMember",
            "ScanPlanRun.maximum",
            "ScanPlanRun.members",
            "ScanPlanRun.minimum",
            "ScanPlanRun.needles",
            "ScanPlanRun.nonAsciiMembers",
            "ScanPlanRun.re2StopByte",
            "ScanPlanRun.re2WalkLimit",
            "Utf8.decodedWidth",
            "Utf8MemberTable.lastBytes",
            "Utf8MemberTable.leads",
            "Utf8MemberTable.nodes",
            "VectorSupport.isAvailable",
            "VectorScanKernelSupport.containsLiteral",
            "VectorScanKernelSupport.findByte",
            "VectorScanKernelSupport.findByteSet",
            "VectorScanKernelSupport.findNibbleTable",
            "VectorScanKernelSupport.findRange",
            "VectorScanKernelSupport.findRe2ByteStop",
            "VectorScanKernelSupport.findRe2LastBlockStop",
            "VectorScanKernelSupport.findRe2RunStop",
            "VectorScanKernelSupport.findRunCandidate",
            "VectorScanKernelSupport.findRunStop",
            "VectorScanKernelSupport.findRunStopSve",
            "VectorScanKernelSupport.skipRe2Run");

    /// A pattern compiled with generated bytecode, the attempt it generates, and whether contains
    /// reaches the generated class rather than the route it takes without it.
    private record Route(String expression, MethodType attempt, boolean contains) {}

    // Executor routes for the ClickBench URL extraction, a partial scan, two run-led unanchored
    // scans, and the four-optional retry stack, with every operation on the generated class. The
    // last two keep the literal kernel that answers contains without generated code; every other
    // operation of theirs runs the plan.
    private static final List<Route> ROUTES = List.of(
            new Route(URL, BOOLEAN_ATTEMPT, true),
            new Route("^https?://[^/]+/", BOOLEAN_ATTEMPT, true),
            new Route("[?&]([^=]+)=", UNANCHORED_ATTEMPT, true),
            new Route("([^/]+)/([^!]+)!x", UNANCHORED_ATTEMPT, true),
            new Route(OPTIONAL_RETRIES, BOOLEAN_ATTEMPT, true),
            new Route("^(a)", BOOLEAN_ATTEMPT, false),
            new Route("^(😀)$", BOOLEAN_ATTEMPT, false));

    // The operation each batch loop of TrinoRegexp calls on its row views.
    private static final Map<String, String> BATCH_LOOP_CALLS = Map.of(
            "filterRows", "contains(Lio/airlift/slice/Slice;)Z",
            "containsRows", "contains(Lio/airlift/slice/Slice;)Z",
            "countRows", "count(Lio/airlift/slice/Slice;)J",
            "extractRows", "extract(Lio/airlift/slice/Slice;I)Lio/airlift/slice/Slice;",
            "replaceRows", "replace(Lio/airlift/slice/Slice;Lio/airlift/slice/Slice;)Lio/airlift/slice/Slice;");

    /// An eligible pattern runs on the generated class, with the attempt of its plan's shape, an
    /// entry for each operation that reaches the plan, and its own batch loops, while the same
    /// pattern compiled without the option keeps no generated code. Patterns that have no scan plan or compile to another
    /// subclass keep the class they have without the option.
    @Test
    public void testRouteSelection()
    {
        List<Method> batchLoops = Arrays.stream(TrinoRegexp.class.getDeclaredMethods())
                .filter(method -> method.getName().endsWith("Rows"))
                .toList();
        assertThat(batchLoops).extracting(Method::getName).containsExactlyInAnyOrderElementsOf(BATCH_LOOP_CALLS.keySet());
        for (Route route : ROUTES) {
            String expression = route.expression();
            TrinoRegexp generated = generated(expression);
            assertThat(generated.usesGeneratedBytecode()).as(expression).isTrue();
            assertThat(generated.attemptHandleForDiagnostics().type()).as(expression).isEqualTo(route.attempt());
            Set<String> entries = new LinkedHashSet<>(List.of(
                    "count(Slice)",
                    "position(Slice,long,long)",
                    "extract(Slice,int)",
                    "extractAll(Slice,int)",
                    "split(Slice)",
                    "replace(Slice,Slice)",
                    "replace(Slice,Function)"));
            if (route.contains()) {
                entries.add("contains(Slice)");
            }
            assertThat(declaredEntries(generated)).as(expression).containsExactlyInAnyOrderElementsOf(entries);
            // The class overrides each batch loop with its own, whose only call on the class is to
            // the loop's own operation, so that call sees one class.
            ClassModel model = ClassFile.of().parse(ScanKernelGenerator.trinoClassfileForDiagnostics(TrinoRoutes.of(generated.re2())));
            for (Method batchLoop : batchLoops) {
                MethodModel loop = model.methods().stream()
                        .filter(method -> method.methodName().equalsString(batchLoop.getName()))
                        .findFirst()
                        .orElseThrow();
                assertThat(loop.methodTypeSymbol().descriptorString()).as(expression).isEqualTo(MethodType.methodType(batchLoop.getReturnType(), batchLoop.getParameterTypes()).toMethodDescriptorString());
                assertThat(loop.code().orElseThrow().elementStream()
                        .filter(InvokeInstruction.class::isInstance)
                        .map(InvokeInstruction.class::cast)
                        .filter(invoke -> invoke.owner().equals(model.thisClass()))
                        .map(invoke -> invoke.name().stringValue() + invoke.typeSymbol().descriptorString()))
                        .as("%s %s", expression, batchLoop.getName())
                        .containsExactly(BATCH_LOOP_CALLS.get(batchLoop.getName()));
            }

            TrinoRegexp interpreted = TrinoRegexp.compile(utf8Slice(expression));
            assertThat(interpreted.getClass()).as(expression).isEqualTo(TrinoRegexp.class);
            assertNoGeneratedCode(expression, interpreted);
        }

        // Patterns without a scan plan, an ASCII-folded one among them, with or without a
        // semantic program, and ordered literals keep the class they have without generated code.
        for (String expression : List.of("(?i)^ABC([^:]+):DEF$", "x(?:ab|cd)*y", "foo|bar", "first(?s:.*)second(?s:.*)third")) {
            TrinoRegexp generated = generated(expression);
            assertThat(generated.getClass()).as(expression).isEqualTo(TrinoRegexp.compile(utf8Slice(expression)).getClass());
            assertNoGeneratedCode(expression, generated);
        }
        assertThat(generated("first(?s:.*)second(?s:.*)third").usesOrderedLiteralMatcherForDiagnostics()).isTrue();
    }

    private static void assertNoGeneratedCode(String expression, TrinoRegexp regexp)
    {
        assertThat(regexp.usesGeneratedBytecode()).as(expression).isFalse();
        assertThat(regexp.attemptHandleForDiagnostics()).as(expression).isNull();
    }

    /// Returns the public operations that the generated class of `regexp` declares, as each
    /// name with its parameter types' simple names.
    private static Set<String> declaredEntries(TrinoRegexp regexp)
    {
        return Arrays.stream(regexp.getClass().getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers()))
                .map(method -> Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName).collect(joining(",", method.getName() + "(", ")")))
                .collect(toSet());
    }

    /// A generated pattern rejects bad arguments with the interpreter's exceptions, checked in
    /// the interpreter's order: extraction checks the group before the source.
    @Test
    public void testArgumentChecks()
    {
        for (String expression : List.of(URL, "x([a-z]+)!")) {
            TrinoRegexp generated = generated(expression);
            assertThat(generated.usesGeneratedBytecode()).as(expression).isTrue();
            TrinoRegexp interpreted = TrinoRegexp.compile(utf8Slice(expression));
            Slice source = utf8Slice("x");
            int missingGroup = interpreted.capturingGroupCount() + 1;
            List<ArgumentCheck> checks = List.of(
                    new ArgumentCheck("contains(null)", pattern -> pattern.contains(null)),
                    new ArgumentCheck("count(null)", pattern -> pattern.count(null)),
                    new ArgumentCheck("position(null, 1, 1)", pattern -> pattern.position(null, 1, 1)),
                    new ArgumentCheck("position(null, 0, 1)", pattern -> pattern.position(null, 0, 1)),
                    new ArgumentCheck("position(null, 1, 0)", pattern -> pattern.position(null, 1, 0)),
                    new ArgumentCheck("position(source, 0, 1)", pattern -> pattern.position(source, 0, 1)),
                    new ArgumentCheck("position(source, 1, 0)", pattern -> pattern.position(source, 1, 0)),
                    new ArgumentCheck("extract(null, 1)", pattern -> pattern.extract(null, 1)),
                    new ArgumentCheck("extract(null, -1)", pattern -> pattern.extract(null, -1)),
                    new ArgumentCheck("extract(null, missingGroup)", pattern -> pattern.extract(null, missingGroup)),
                    new ArgumentCheck("extractAll(null, 1)", pattern -> pattern.extractAll(null, 1)),
                    new ArgumentCheck("extractAll(null, -1)", pattern -> pattern.extractAll(null, -1)),
                    new ArgumentCheck("extractAll(source, missingGroup)", pattern -> pattern.extractAll(source, missingGroup)),
                    new ArgumentCheck("split(null)", pattern -> pattern.split(null)),
                    new ArgumentCheck("replace(null, source)", pattern -> pattern.replace(null, source)),
                    new ArgumentCheck("replace(source, null template)", pattern -> pattern.replace(source, (Slice) null)),
                    new ArgumentCheck("replace(null, null template)", pattern -> pattern.replace(null, (Slice) null)),
                    new ArgumentCheck("replace(null, callback)", pattern -> pattern.replace(null, TestScanPlan::callbackReplacement)),
                    new ArgumentCheck("replace(source, null callback)", pattern -> pattern.replace(source, (Function<List<Slice>, Slice>) null)),
                    new ArgumentCheck("replace(null, null callback)", pattern -> pattern.replace(null, (Function<List<Slice>, Slice>) null)));
            for (ArgumentCheck check : checks) {
                Throwable expected = catchThrowable(() -> check.call().apply(interpreted));
                assertThat(expected).as("%s %s", expression, check.description()).isNotNull();
                assertThat(catchThrowable(() -> check.call().apply(generated)))
                        .as("%s %s", expression, check.description())
                        .isInstanceOf(expected.getClass())
                        .hasMessage(expected.getMessage());
            }
        }
    }

    /// A call with a bad argument, described as written for failure messages.
    private record ArgumentCheck(String description, Function<TrinoRegexp, Object> call) {}

    /// Each pattern exercises one executor route of [#ROUTES] or one operation shape:
    /// literal widths on either side of each comparison, a literal longer than the inline
    /// comparisons, optional literals of each comparison, delimited captures with and without a
    /// minimum, runs of ASCII, every non-ASCII, and some non-ASCII characters, END with and
    /// without the final line terminator, capture-free boolean tails, saves, forks that clear
    /// skipped captures, retries late in the plan, and the range, byte-set, and nibble-table
    /// candidate scans of a leading run, on views and exact-length copies. In this package, the Trino, RE2, Java and Rust generated classes and the helpers
    /// they call invoke only [#GENERATED_CODE_CALLS].
    @Test
    public void testEveryOperationShape()
            throws Throwable
    {
        // Thirteen pairs take more symbols than a random source holds, so these sources reach the
        // late optional retries; the last puts a candidate past the vector width of each
        // byte-set candidate scan.
        String lateRetries = "^" + "[ab]{1}:".repeat(13) + "(?:w)?(?:x)?(?:y)?(?:z)?([w-z]+):$";
        List<Slice> longSources = List.of(
                view("a:".repeat(13) + "wxyz:"),
                view("b:".repeat(13) + "z:\n"),
                view(concat(("a:".repeat(13) + "wx").getBytes(UTF_8), MALFORMED_SEQUENCES.getFirst(), "z:".getBytes(UTF_8))),
                view("-".repeat(100) + "c12!"));
        List<String> expressions = List.of(
                URL,
                "^https?://[^/]+/",
                "^(a)",
                "^(😀)$",
                "^a([^/]+)/$",
                "^ab([^/]+)/xy$",
                "^abc([^/]+)/xyz\\z",
                "^abcd([0-9]+)wxyz$",
                "^abcdefg([a-z]+)/$",
                "^abcdefgh([^/]+)/stuvwxyz$",
                "^abcdefghijk([^/]+)/pqrstuvwxyz$",
                "^abcdefghijklmnop([^/]+)/$",
                "^abcdefghijklmnopq([^/]+)/klmnopqrstuvwxyzé$",
                "^x(?:ab)?(?:abcdefghij)?(?:abcdefghijklmnopqrs)?([a-z]+)!$",
                "^([^/]*)/([^:]+):(.*)$",
                "(?s)^([^/]*)/([^:]+):.*$",
                "^([^/]+)/.*\\z",
                "^([^/]+)/(?:x)?$",
                "^x([a-z]*)",
                "^x(?:ab)?([0-9]+)",
                "^(?:([a-z]+):)?end$",
                "^(?:([a-z]+):)?(?:([0-9]+);)?([a-z]+)$",
                "^x(?:abc)?(?:abcd)?(?:abcdef)?(?:abcdefgh)?([a-z]+)!$",
                OPTIONAL_RETRIES,
                lateRetries,
                "abcdefghijklmnopq([^/]+)/",
                "x([a-z]+)!",
                "x(?:ab)?([a-z]*)",
                "x([0-9]+)$",
                "x([0-9]+)\\z",
                "x(?:([a-z]+):)?([0-9]+)!",
                "[a-z]([0-9]*)!",
                "[abc]([0-9]*)!",
                "\\w([0-9]*)!",
                "é([a-z]+)😀",
                "[a-z]([a-z0-9]*)!",
                "([^/]+)/([^!]+)!x",
                "[?&]([^=]+)=",
                "x([é😀]+)!");
        Set<String> kinds = new LinkedHashSet<>();
        Set<String> invoked = new LinkedHashSet<>();
        invoked.addAll(invokedMethods(classfile(ScanKernelSupport.class)));
        invoked.addAll(invokedMethods(classfile(VectorScanKernelSupport.class)));
        int index = 0;
        for (String expression : expressions) {
            TrinoRegexp generated = generated(expression);
            assertThat(generated.usesGeneratedBytecode()).as(expression).isTrue();
            invoked.addAll(invokedMethods(ScanKernelGenerator.trinoClassfileForDiagnostics(TrinoRoutes.of(generated.re2()))));
            kinds.addAll(List.of(generated.re2().scanPlan().operationsForDiagnostics().split(",")));
            List<String> symbols = new ArrayList<>(SYMBOLS);
            symbols.addAll(witnessParts(expression));
            List<Slice> sources = new ArrayList<>(randomSources(200 + index++, symbols, MALFORMED_SEQUENCES));
            sources.addAll(longSources);
            // An exact-length copy has no readable byte past its end.
            sources.addAll(sources.stream().map(source -> wrappedBuffer(source.getBytes())).toList());
            verifySameOperations(expression, generated, TrinoRegexp.compile(utf8Slice(expression)), sources, true);
        }
        assertThat(kinds).contains("LITERAL", "OPTIONAL", "RE2_DELIMITED_CAPTURE", "END", "RUN", "RE2_RUN", "RE2_SET_RUN", "SAVE", "FORK");
        // The RE2 pattern class of each attempt kind, whose run steps read characters as RE2 does.
        // TestCrossLanguageScanPlan compares their results with the ordinary engine.
        Set<String> re2Kinds = new LinkedHashSet<>();
        for (String expression : List.of("^https?://([^/]+)/.*$", "^https?://([^/]+)/", "^x([^/]+)", "x([^/]+)", "([^:]+):", "^x([^/\\x{85}]+)")) {
            Re2 re2 = Re2.compile(utf8Slice(expression), Re2.Options.defaults().setGenerateBytecode(true));
            assertThat(re2.usesGeneratedBytecode()).as(expression).isTrue();
            invoked.addAll(invokedMethods(patternClassfile(PatternRoutes.of(re2))));
            re2Kinds.addAll(List.of(re2.scanPlan().operationsForDiagnostics().split(",")));
        }
        assertThat(re2Kinds).contains("RE2_RUN", "RE2_SET_RUN", "RE2_DELIMITED_CAPTURE");
        // A Java end, whose class checks the final line terminator. TestCrossLanguageScanPlan
        // compares its results with the JDK.
        JavaRegexp javaEnd = JavaRegexp.compile(utf8Slice("^x([a-z]+)$"), JavaRegexp.Options.defaults().setGenerateBytecode(true));
        assertThat(javaEnd.usesGeneratedBytecode()).isTrue();
        invoked.addAll(invokedMethods(patternClassfile(PatternRoutes.of(javaEnd))));
        // Rust patterns of each plan kind, whose classes extend the Rust superclass.
        for (String expression : List.of("^x([^/]+)", "x([^/]+)")) {
            RustRegexp rust = RustRegexp.compile(utf8Slice(expression), RustRegexp.Options.defaults().setGenerateBytecode(true));
            assertThat(rust.usesGeneratedBytecode()).as(expression).isTrue();
            invoked.addAll(invokedMethods(patternClassfile(PatternRoutes.of(rust))));
        }
        // Without the vector scans, every run reads its candidates from the member table.
        assertThat(leadingRun("[a-z]([0-9]*)!").candidateScan()).isEqualTo(VectorSupport.isAvailable() ? ScanPlanRun.CANDIDATE_SCAN_RANGE : ScanPlanRun.CANDIDATE_SCAN_TABLE);
        ScanPlanRun threeBytes = leadingRun("[abc]([0-9]*)!");
        assertThat(threeBytes.candidateScan()).isEqualTo(VectorSupport.isAvailable() ? ScanPlanRun.CANDIDATE_SCAN_SMALL_SET : ScanPlanRun.CANDIDATE_SCAN_TABLE);
        assertThat(threeBytes.needles()).hasSize(3);
        assertThat(leadingRun("\\w([0-9]*)!").candidateScan()).isEqualTo(VectorSupport.isAvailable() ? ScanPlanRun.CANDIDATE_SCAN_NIBBLE_TABLE : ScanPlanRun.CANDIDATE_SCAN_TABLE);
        assertThat(invoked.stream().filter(method -> !method.startsWith("java.") && !method.startsWith("jdk.") && !method.startsWith("io.airlift.slice.")))
                .containsExactlyInAnyOrderElementsOf(GENERATED_CODE_CALLS);
    }

    private static ScanPlanRun leadingRun(String expression)
    {
        ScanPlan plan = TrinoRegexp.compile(utf8Slice(expression)).re2().scanPlan();
        return plan.step(plan.leadingOperation()).run();
    }

    /// A caller-supplied distribution and a preset move the probe of a leading literal off its
    /// first byte. The generated candidate scan probes the byte the interpreter probes, so it
    /// finds the same candidates and hands off where the interpreter does.
    @Test
    public void testLiteralProbeAgainstInterpreter()
            throws Throwable
    {
        record ProbeCase(String expression, ByteFrequencies frequencies, int probe) {}

        List<ProbeCase> cases = List.of(
                new ProbeCase("https://(?:www\\.)?([^/]+)/", TestingByteFrequencies.rareNonLetters(), 5),
                new ProbeCase("user=(\\w*)", ByteFrequencies.englishText(), 4));
        for (ProbeCase probeCase : cases) {
            String expression = probeCase.expression();
            TrinoRegexp interpreted = TrinoRegexp.compile(utf8Slice(expression), TrinoRegexp.Options.defaults().setByteFrequencies(probeCase.frequencies()));
            TrinoRegexp compiled = TrinoRegexp.compile(utf8Slice(expression), TrinoRegexp.Options.defaults().setByteFrequencies(probeCase.frequencies()).setGenerateBytecode(true));
            assertThat(interpreted.re2().scanPlan().leadingLiteralProbeOffsetForDiagnostics()).as(expression).isEqualTo(probeCase.probe());
            assertThat(compiled.usesGeneratedBytecode()).as(expression).isTrue();
            byte[] classfile = ScanKernelGenerator.trinoClassfileForDiagnostics(TrinoRoutes.of(compiled.re2()));
            assertThat(probeOffsets(classfile)).as(expression).isNotEmpty().containsOnly(probeCase.probe());
            List<String> symbols = new ArrayList<>(SYMBOLS);
            symbols.addAll(witnessParts(expression));
            verifySameOperations(expression, compiled, interpreted, randomSources(expression.length(), symbols, MALFORMED_SEQUENCES), true);
        }
        // The class of an RE2 pattern, whose emission logic Java and Rust patterns share, probes
        // the byte its plan probes. TestCrossLanguageScanPlan compares its results with the
        // ordinary engine.
        String expression = "été=([^/]+)/";
        Re2 re2 = Re2.compile(utf8Slice(expression), Re2.Options.defaults().setByteFrequencies(TestingByteFrequencies.learnedJsonRecords()).setGenerateBytecode(true));
        assertThat(re2.usesGeneratedBytecode()).as(expression).isTrue();
        ScanPlan plan = re2.scanPlan();
        assertThat(plan).as(expression).isNotNull();
        assertThat(plan.leadingLiteralProbeOffsetForDiagnostics()).as(expression).isEqualTo(5);
        assertThat(probeOffsets(patternClassfile(PatternRoutes.of(re2)))).as(expression).isNotEmpty().containsOnly(5);
    }

    /// Compares generated and interpreted patterns over the seeded patterns of
    /// [TestScanPlan]: end-anchored, partial, compacted, and unanchored shapes, on their
    /// witnesses, mutations, random text, and malformed UTF-8.
    @Test
    public void testGeneratedPatternsAgainstInterpreter()
            throws Throwable
    {
        int compared = 0;
        for (long seed : new long[] {139, 163}) {
            Random random = new Random(seed);
            for (int iteration = 0; iteration < 120; iteration++) {
                PatternWitness generated = generatedSequence(random, 0);
                String flags = random.nextBoolean() ? "(?s)" : "";
                String witness = "x" + generated.text() + "!";
                List<String> expressions = List.of(
                        flags + "^x(" + generated.pattern() + ")!" + (random.nextBoolean() ? "$" : "\\z"),
                        flags + "^x(" + generated.pattern() + ")",
                        flags + "^x" + generated.pattern() + "([^/]*)/.*$",
                        flags + "x(" + generated.pattern() + ")!" + (random.nextBoolean() ? "$" : ""));
                for (String expression : expressions) {
                    TrinoRegexp interpreted = TrinoRegexp.compile(utf8Slice(expression));
                    TrinoRegexp compiled = generated(expression);
                    boolean eligible = interpreted.getClass() == TrinoRegexp.class && TrinoRoutes.of(interpreted.re2()) != null;
                    assertThat(compiled.usesGeneratedBytecode()).as(expression).isEqualTo(eligible);
                    if (!eligible) {
                        continue;
                    }
                    compared++;
                    List<Slice> sources = new ArrayList<>();
                    for (String text : mutations(witness, generated.text())) {
                        sources.add(view(text));
                    }
                    sources.addAll(randomSources(seed * 1000 + iteration, List.of("x", "!", "/", "a", "b", "1", "é", "😀", "\n", generated.text()), MALFORMED_SEQUENCES).subList(0, 40));
                    verifySameOperations(expression, compiled, interpreted, sources, true);
                }
            }
        }
        assertThat(compared).isGreaterThan(300);
    }

    /// A generated search that hands off to the ordinary engine gives the interpreter's results,
    /// including for a leading literal whose probe the supplied distribution moves off its first
    /// byte.
    @Test
    public void testForcedHandoffWithGeneratedCode()
            throws Throwable
    {
        for (String expression : List.of("[?&]([^=]+)=", "([^/]+)/([^!]+)!x", "x(?:([a-z]+):)?([0-9]+)!", "abcdefghijklmnopq([^/]+)/", "https://(?:www\\.)?([^/]+)/")) {
            TrinoRegexp.Options options = TrinoRegexp.Options.defaults().setByteFrequencies(TestingByteFrequencies.rareNonLetters());
            TrinoRegexp interpreted = TrinoRegexp.compileForcingScanPlanHandoffForTesting(utf8Slice(expression), options);
            TrinoRegexp compiled = TrinoRegexp.compileForcingScanPlanHandoffForTesting(utf8Slice(expression), options.setGenerateBytecode(true));
            assertThat(compiled.usesGeneratedBytecode()).as(expression).isTrue();
            List<String> symbols = new ArrayList<>(SYMBOLS);
            symbols.addAll(witnessParts(expression));
            verifySameOperations(expression + " after handoff", compiled, interpreted, randomSources(expression.length(), symbols, MALFORMED_SEQUENCES), true);
        }
    }

    /// Repeated failed attempts long enough to cross the density and work-budget limits of the
    /// candidate search, with malformed UTF-8 before the failure, hand off where the interpreter
    /// does.
    @Test
    public void testLongSourcesHandOffWithInterpreter()
            throws Throwable
    {
        for (QuadraticSearch search : QUADRATIC_SEARCHES) {
            String expression = search.expression();
            TrinoRegexp compiled = generated(expression);
            TrinoRegexp interpreted = TrinoRegexp.compile(utf8Slice(expression));
            assertThat(compiled.usesGeneratedBytecode()).as(expression).isTrue();
            List<Slice> sources = new ArrayList<>();
            for (int units : new int[] {8, 70, 300, 1500}) {
                sources.add(search.input(units));
                for (byte[] malformed : MALFORMED_SEQUENCES) {
                    sources.add(view(concat(search.unit().repeat(units).getBytes(UTF_8), malformed, (search.failure() + search.matches()).getBytes(UTF_8))));
                }
            }
            verifySameOperations(expression + " on long sources", compiled, interpreted, sources, false);
        }
    }

    /// The largest plans the analysis accepts in each family generate methods within HotSpot's
    /// huge-method limit, so the scan kernel generator needs no fallback for huge methods. The
    /// attempt is the only generated method that grows with the plan, linearly in its operations.
    /// Each family repeats one operation kind up to the operation limit, so growth in any of them
    /// shows: a chain of nullable runs behind a captured literal and four forks, where each run
    /// outside an end-anchored attempt is a boolean tail with a path of its own; empty captures,
    /// two operations each, nested in four forks that each clear every capture inside them before
    /// retrying; and captured 16-byte literals in four such forks, each checked before it is
    /// captured. One more run, capture, or literal leaves the pattern without a plan. Java is
    /// measured because its `$` adds a final-terminator check to the end-anchored attempt; Rust
    /// patterns share RE2's emission logic and end checks.
    @Test
    public void testLargestPlansStayUnderHugeMethodLimit()
    {
        record Family(String name, String unanchoredLead, String anchoredLead, IntFunction<String> body, int repeats) {}

        record Language(String name, Function<Slice, CompiledPattern> compile) {}

        IntFunction<String> runChain = runs -> "(abcdefghijklmnop)(?:Tbcdefghijklmnop){0,4}" +
                IntStream.range(0, runs).mapToObj(run -> Character.forDigit(run, 36) + "*").collect(joining());
        List<Family> families = List.of(
                new Family("run chain", "", "^", runChain, 25),
                new Family("empty captures", "xbcdefghijklmnop", "^x", captures -> "(?:()(?:()(?:()(?:" + "()".repeat(captures) + ")?)?)?)?-bcdefghijklmnop[a-z]+", 9),
                new Family("captured literals", "xbcdefghijklmnop", "^x", literals ->
                        "(?:0(?:1(?:2(?:3" + "(-bcdefghijklmnop)".repeat(literals) + ")?)?)?)?-bcdefghijklmnop[a-z]+", 7));
        List<Language> languages = List.of(
                new Language("RE2", Re2::compile),
                new Language("Java", JavaRegexp::compile),
                new Language("Trino", expression -> TrinoRegexp.compile(expression).re2()));
        for (Family family : families) {
            for (Attempt attempt : Attempt.values()) {
                String lead = attempt == Attempt.UNANCHORED ? family.unanchoredLead() : family.anchoredLead();
                String end = attempt == Attempt.END_ANCHORED ? "$" : "";
                for (Language language : languages) {
                    IntFunction<CompiledPattern> compile = repeats -> language.compile().apply(utf8Slice(lead + family.body().apply(repeats) + end));
                    CompiledPattern pattern = compile.apply(family.repeats());
                    ScanPlan plan = pattern.scanPlan();
                    String description = family.name() + " " + language.name() + " " + attempt;
                    assertThat(plan).as(description).isNotNull();
                    assertThat(Attempt.of(plan)).as(description).isEqualTo(attempt);
                    assertThat(compile.apply(family.repeats() + 1).scanPlan()).as(description).isNull();
                    if (pattern instanceof TrinoCompiledPattern trinoPattern) {
                        TrinoRoutes routes = TrinoRoutes.of(trinoPattern);
                        assertThat(routes).as(description).isNotNull();
                        byte[] classfile = ScanKernelGenerator.trinoClassfileForDiagnostics(routes);
                        assertThat(largestMethodBytes(classfile)).as(description).isPositive().isLessThanOrEqualTo(HUGE_METHOD_LIMIT);
                        continue;
                    }
                    // Every entry, and the handoff search where the plan allows one.
                    byte[] classfile = patternClassfile(new PatternRoutes(pattern, plan, true, PatternRoutes.of(pattern).count(), true, true));
                    assertThat(largestMethodBytes(classfile)).as(description).isPositive().isLessThanOrEqualTo(HUGE_METHOD_LIMIT);
                }
            }
        }
    }

    /// Returns the class file of the pattern class generated for an RE2, Java, or Rust pattern
    /// with `routes`.
    static byte[] patternClassfile(PatternRoutes routes)
    {
        return switch (routes.pattern()) {
            case Re2 _ -> ScanKernelGenerator.patternClassfileForDiagnostics(routes, Re2.CompiledScanRe2.class);
            case JavaRegexp _ -> ScanKernelGenerator.patternClassfileForDiagnostics(routes, JavaRegexp.CompiledScanJavaRegexp.class);
            case RustRegexp _ -> ScanKernelGenerator.patternClassfileForDiagnostics(routes, RustRegexp.CompiledScanRustRegexp.class);
            case TrinoCompiledPattern _ -> throw new IllegalArgumentException("a Trino pattern has its own generated class");
        };
    }

    static byte[] classfile(Class<?> type)
    {
        try (InputStream input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return requireNonNull(input, type.getName()).readAllBytes();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Returns each method of another class that `classfile` invokes, as its owner's binary
    /// name, without the package for an owner in this package, a dot, and the method name.
    static Set<String> invokedMethods(byte[] classfile)
    {
        String packagePrefix = TestScanKernel.class.getPackageName() + ".";
        ClassModel model = ClassFile.of().parse(classfile);
        Set<String> methods = new LinkedHashSet<>();
        for (MethodModel method : model.methods()) {
            method.code().ifPresent(code -> code.elementStream()
                    .filter(InvokeInstruction.class::isInstance)
                    .map(InvokeInstruction.class::cast)
                    .filter(invoke -> !invoke.owner().equals(model.thisClass()))
                    .forEach(invoke -> {
                        String owner = invoke.owner().asInternalName().replace('/', '.');
                        if (owner.startsWith(packagePrefix)) {
                            owner = owner.substring(packagePrefix.length());
                        }
                        methods.add(owner + "." + invoke.name().stringValue());
                    }));
        }
        return methods;
    }

    /// Returns the constant probe offset passed to each probing whole-literal scan in
    /// `classfile`.
    private static List<Object> probeOffsets(byte[] classfile)
    {
        List<Object> offsets = new ArrayList<>();
        for (MethodModel method : ClassFile.of().parse(classfile).methods()) {
            CodeModel code = method.code().orElse(null);
            if (code == null) {
                continue;
            }
            CodeElement previous = null;
            for (CodeElement element : code) {
                if (element instanceof InvokeInstruction invoke && invoke.name().equalsString("findLiteralAtProbe")) {
                    offsets.add(previous instanceof ConstantInstruction constant ? constant.constantValue() : previous);
                }
                previous = element;
            }
        }
        return offsets;
    }

    /// Returns the bytecode length of the largest method in `classfile`.
    private static int largestMethodBytes(byte[] classfile)
    {
        int largest = 0;
        for (MethodModel method : ClassFile.of().parse(classfile).methods()) {
            largest = Math.max(largest, method.findAttribute(Attributes.code()).map(CodeAttribute::codeLength).orElse(0));
        }
        return largest;
    }

    private static TrinoRegexp generated(String expression)
    {
        return TrinoRegexp.compile(utf8Slice(expression), TrinoRegexp.Options.defaults().setGenerateBytecode(true));
    }

    /// Returns literal pieces of `expression` that random sources combine into matches.
    private static List<String> witnessParts(String expression)
    {
        List<String> parts = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        for (int index = 0; index < expression.length(); index++) {
            char value = expression.charAt(index);
            if (Character.isLetterOrDigit(value) || value > 0x7F || "/:=&?!".indexOf(value) >= 0) {
                literal.append(value);
            }
            else if (!literal.isEmpty()) {
                parts.add(literal.toString());
                literal.setLength(0);
            }
        }
        if (!literal.isEmpty()) {
            parts.add(literal.toString());
        }
        return parts;
    }

    private static List<String> mutations(String witness, String body)
    {
        int removed = witness.offsetByCodePoints(0, Math.min(2, witness.codePointCount(0, witness.length())));
        return List.of(
                witness,
                witness + "\n",
                witness + "\n\n",
                witness.substring(0, witness.length() - 1),
                witness.substring(0, witness.length() - 1) + "?",
                witness.substring(0, 1) + witness.substring(removed),
                "x\n" + body + "!",
                "lead" + witness + " " + witness,
                witness + "rest/more\n",
                "x!x" + witness,
                "x!",
                "");
    }

    private static byte[] concat(byte[]... parts)
    {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    private static Slice view(String value)
    {
        return view(value.getBytes(UTF_8));
    }

    /// Returns a view of `text` at a non-zero offset of a larger array.
    private static Slice view(byte[] text)
    {
        byte[] bytes = new byte[text.length + 6];
        System.arraycopy(text, 0, bytes, 3, text.length);
        bytes[0] = 'x';
        bytes[bytes.length - 1] = '!';
        return wrappedBuffer(bytes, 3, text.length);
    }

    /// Requires every public operation of `actual` and its matchers with no groups and with
    /// every group to give exactly the result of `expected` on each source. Positions start at
    /// the first two code points and one past the source's byte length, and replacement
    /// templates reference no group, the first, and all of them. With `attempts`, the generated
    /// attempt must also give the interpreter's raw result at every start. Matcher calls that
    /// throw, on groups out of range or with no current match, are compared only on the first
    /// matching source and the first other source.
    private static void verifySameOperations(String description, TrinoRegexp actual, TrinoRegexp expected, List<Slice> sources, boolean attempts)
            throws Throwable
    {
        int groupCount = expected.capturingGroupCount();
        assertThat(actual.capturingGroupCount()).isEqualTo(groupCount);
        StringBuilder allGroups = new StringBuilder("<");
        for (int group = 0; group <= groupCount; group++) {
            allGroups.append('$').append(group).append('|');
        }
        List<Slice> replacements = List.of(utf8Slice("<>"), utf8Slice(groupCount == 0 ? "<$0>" : "<$1>"), utf8Slice(allGroups.append('>').toString()));
        // Each exception fills a stack trace, so only two sources trace the calls that throw
        boolean tracedMatchingExceptions = false;
        boolean tracedOtherExceptions = false;
        for (Slice source : sources) {
            String sourceDescription = description + " on " + HexFormat.of().formatHex(source.getBytes());
            boolean contains = expected.contains(source);
            assertThat(actual.contains(source)).as(sourceDescription).isEqualTo(contains);
            boolean traceExceptions = contains ? !tracedMatchingExceptions : !tracedOtherExceptions;
            tracedMatchingExceptions |= contains;
            tracedOtherExceptions |= !contains;
            long count = expected.count(source);
            assertThat(actual.count(source)).as(sourceDescription).isEqualTo(count);
            for (long start : positionStarts(source)) {
                for (long occurrence = 1; occurrence <= count + 1; occurrence++) {
                    assertThat(actual.position(source, start, occurrence)).as(sourceDescription).isEqualTo(expected.position(source, start, occurrence));
                }
            }
            for (int group = 0; group <= groupCount; group++) {
                assertThat(actual.extract(source, group)).as(sourceDescription).isEqualTo(expected.extract(source, group));
                assertThat(actual.extractAll(source, group)).as(sourceDescription).isEqualTo(expected.extractAll(source, group));
            }
            assertThat(actual.split(source)).as(sourceDescription).isEqualTo(expected.split(source));
            for (Slice replacement : replacements) {
                assertThat(actual.replace(source, replacement)).as(sourceDescription).isEqualTo(expected.replace(source, replacement));
            }
            for (Function<List<Slice>, Slice> callback : CALLBACKS) {
                assertThat(replaceOutcome(() -> actual.replace(source, callback))).as(sourceDescription).isEqualTo(replaceOutcome(() -> expected.replace(source, callback)));
            }
            for (int retained : new int[] {0, groupCount}) {
                assertThat(matcherTrace(actual, retained, source, traceExceptions)).as(sourceDescription).containsExactlyElementsOf(matcherTrace(expected, retained, source, traceExceptions));
            }
            if (attempts) {
                verifySameAttempts(sourceDescription, actual.attemptHandleForDiagnostics(), expected.re2().scanPlan(), source, groupCount);
            }
        }
    }

    private static long[] positionStarts(Slice source)
    {
        return new long[] {1, 2, source.length() + 1L};
    }

    private interface Replacement
    {
        Slice replace()
                throws Throwable;
    }

    /// Returns the hex of what `replacement` returns, or the class and message of what it
    /// throws.
    private static String replaceOutcome(Replacement replacement)
    {
        try {
            Slice result = replacement.replace();
            return result == null ? "null" : HexFormat.of().formatHex(result.getBytes());
        }
        catch (Throwable throwable) {
            return throwable.getClass().getSimpleName() + ": " + throwable.getMessage();
        }
    }

    /// Returns what a matcher retaining `retained` groups reports: each group's start, end, and
    /// text after each find that matches, and the same again after a reset. With `exceptions`,
    /// it also reports the groups before the first find, after the find that fails, and out of
    /// range, as the exception each call throws.
    private static List<String> matcherTrace(TrinoRegexp regexp, int retained, Slice source, boolean exceptions)
    {
        TrinoRegexpMatcher matcher = regexp.matcher(source, retained);
        List<String> trace = new ArrayList<>();
        trace.add("groupCount " + matcher.groupCount());
        if (exceptions) {
            traceGroups(trace, matcher, retained, true);
        }
        for (int round = 0; round < 2; round++) {
            while (true) {
                boolean found = matcher.find();
                trace.add("find " + found);
                if (found || exceptions) {
                    traceGroups(trace, matcher, retained, exceptions);
                }
                if (!found) {
                    break;
                }
            }
            trace.add("find after end " + matcher.find());
            matcher.reset(source);
            trace.add("reset");
        }
        return trace;
    }

    private static void traceGroups(List<String> trace, TrinoRegexpMatcher matcher, int retained, boolean outOfRange)
    {
        int first = outOfRange ? -1 : 0;
        int last = outOfRange ? retained + 1 : retained;
        for (int group = first; group <= last; group++) {
            int index = group;
            trace.add(group + " matched " + outcome(() -> matcher.matched(index)));
            trace.add(group + " start " + outcome(() -> matcher.start(index)));
            trace.add(group + " end " + outcome(() -> matcher.end(index)));
            trace.add(group + " group " + outcome(() -> {
                Slice value = matcher.group(index);
                return value == null ? null : HexFormat.of().formatHex(value.getBytes());
            }));
        }
        trace.add("start " + outcome(matcher::start));
        trace.add("end " + outcome(matcher::end));
        trace.add("group " + outcome(() -> matcher.group() == null ? null : HexFormat.of().formatHex(matcher.group().getBytes())));
    }

    private static String outcome(Callable<?> call)
    {
        try {
            return String.valueOf(call.call());
        }
        catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /// Compares raw attempt results, which the public operations partly normalize: the boolean
    /// or encoded attempt result, and every capture slot, including slots the attempt leaves
    /// untouched and slots past a short group array.
    private static void verifySameAttempts(String description, MethodHandle actual, ScanPlan expected, Slice source, int groupCount)
            throws Throwable
    {
        int length = source.length();
        byte[] bytes = source.byteArray();
        int offset = source.byteArrayOffset();
        for (int groupsLength : new int[] {-1, 2, 4, 2 * (groupCount + 1), 2 * (groupCount + 2)}) {
            for (boolean fullMatch : new boolean[] {false, true}) {
                if (!expected.isAnchoredStart()) {
                    for (int start = 0; start <= length; start++) {
                        int[] actualGroups = groups(groupsLength);
                        int[] expectedGroups = groups(groupsLength);
                        assertThat((long) actual.invokeExact(bytes, offset, offset + length, offset + start, fullMatch, actualGroups))
                                .as("%s, attempt at %s", description, start)
                                .isEqualTo(expected.unanchoredAttemptForDiagnostics(source, start, true, fullMatch, expectedGroups));
                        assertThat(actualGroups).as("%s, attempt at %s", description, start).isEqualTo(expectedGroups);
                    }
                    continue;
                }
                for (int[] context : new int[][] {{0, length}, {Math.min(1, length), length}, {0, Math.max(0, length - 1)}}) {
                    int[] actualGroups = groups(groupsLength);
                    int[] expectedGroups = groups(groupsLength);
                    boolean matched = expected.isPartialMatch()
                            ? expected.matchPartial(source, context[0], context[1], fullMatch, expectedGroups)
                            : expected.matchEndAnchored(source, context[0], context[1], fullMatch, expectedGroups);
                    assertThat((boolean) actual.invokeExact(source, context[0], context[1], fullMatch, actualGroups))
                            .as("%s, context [%s, %s)", description, context[0], context[1])
                            .isEqualTo(matched);
                    assertThat(actualGroups).as("%s, context [%s, %s)", description, context[0], context[1]).isEqualTo(expectedGroups);
                }
            }
        }
    }

    /// Returns null for a negative length, or an array whose slots start at a value no attempt
    /// writes, so a slot an attempt leaves untouched is compared too.
    private static int[] groups(int length)
    {
        if (length < 0) {
            return null;
        }
        int[] groups = new int[length];
        Arrays.fill(groups, 99);
        return groups;
    }
}
