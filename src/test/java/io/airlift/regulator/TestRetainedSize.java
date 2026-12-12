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
import org.openjdk.jol.info.GraphLayout;
import org.openjdk.jol.vm.VM;

import java.lang.foreign.MemorySegment;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestRetainedSize
{
    private static final String WORD_ALTERNATION = "(?i)(sherlock|holmes|watson|irene|adler|moriarty|lestrade)";
    private static final Slice TEXT = randomText(256 << 10);
    private static final Slice SHORT_TEXT = Slices.utf8Slice("Sherlock Holmes met Watson");
    // Binary digits before é or ×, whose shared lead C3 makes a Rust Unicode \b decode the text.
    private static final Slice DECODED_TEXT = binaryDigitsBeforeLatin1Letters(15_000);
    private static final String DECODED_WORD_BOUNDARY = "0[01]{12}\\bZ";

    @Test
    public void testSizeGrowsAsSearchesBuildCaches()
    {
        Re2 pattern = Re2.compile(Slices.utf8Slice(WORD_ALTERNATION));
        long fresh = pattern.retainedSizeInBytes();
        assertThat(fresh).isPositive();

        pattern.find(SHORT_TEXT);
        long afterShortFind = pattern.retainedSizeInBytes();
        pattern.countMatches(TEXT);
        long afterLongCount = pattern.retainedSizeInBytes();

        assertThat(afterShortFind).isGreaterThan(fresh);
        assertThat(afterLongCount).isGreaterThan(afterShortFind);
        assertThat(afterLongCount).isLessThanOrEqualTo(fresh + pattern.maxMemoryBytes());
    }

    @Test
    public void testMatcherSizeExcludesPattern()
    {
        Re2 pattern = Re2.compile(Slices.utf8Slice("(\\w*)(\\w)"));
        RegexpMatcher matcher = pattern.matcher(SHORT_TEXT);
        assertThat(matcher.find()).isTrue();
        long matcherSize = matcher.retainedSizeInBytes();
        long patternSize = pattern.retainedSizeInBytes();

        pattern.countMatches(TEXT);
        assertThat(pattern.retainedSizeInBytes()).isGreaterThan(patternSize);
        assertThat(matcher.retainedSizeInBytes()).isEqualTo(matcherSize);

        TrinoRegexp trinoPattern = TrinoRegexp.compile(Slices.utf8Slice("(\\w*)(\\w)"));
        TrinoRegexpMatcher trinoMatcher = trinoPattern.matcher(SHORT_TEXT);
        assertThat(trinoMatcher.find()).isTrue();
        long trinoMatcherSize = trinoMatcher.retainedSizeInBytes();
        long trinoPatternSize = trinoPattern.retainedSizeInBytes();

        trinoPattern.count(TEXT);
        assertThat(trinoPattern.retainedSizeInBytes()).isGreaterThan(trinoPatternSize);
        assertThat(trinoMatcher.retainedSizeInBytes()).isEqualTo(trinoMatcherSize);
    }

    @Test
    public void testMaxMemoryBytesIsTheOptionsBudget()
    {
        Slice regex = Slices.utf8Slice("a+b");
        long budget = 3 << 20;
        assertThat(Re2.compile(regex).maxMemoryBytes()).isEqualTo(Re2.Options.DEFAULT_MAX_MEMORY);
        assertThat(Re2.compile(regex, Re2.Options.defaults().setMaxMemory(budget)).maxMemoryBytes()).isEqualTo(budget);
        assertThat(JavaRegexp.compile(regex, JavaRegexp.Options.defaults().setMaxMemory(budget)).maxMemoryBytes()).isEqualTo(budget);
        assertThat(RustRegexp.compile(regex, RustRegexp.Options.defaults().setMaxMemory(budget)).maxMemoryBytes()).isEqualTo(budget);
        assertThat(TrinoRegexp.compile(regex, TrinoRegexp.Options.defaults().setMaxMemory(budget)).maxMemoryBytes()).isEqualTo(budget);
    }

    // Reads while other threads build the DFA caches never fall below the fresh size or past
    // what the budget lets the caches grow to.
    @Test
    public void testConcurrentReadsStayWithinBounds()
            throws Exception
    {
        Re2 pattern = Re2.compile(Slices.utf8Slice(WORD_ALTERNATION));
        long fresh = pattern.retainedSizeInBytes();
        long ceiling = fresh + pattern.maxMemoryBytes();
        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads + 1);
        AtomicBoolean done = new AtomicBoolean();
        // The searches start once the reader has finished its first read.
        CountDownLatch firstRead = new CountDownLatch(1);
        try {
            List<Future<?>> searches = new ArrayList<>();
            for (int thread = 0; thread < threads; thread++) {
                int offset = thread * (TEXT.length() / threads);
                searches.add(executor.submit(() -> {
                    firstRead.await();
                    return pattern.countMatches(TEXT.slice(offset, TEXT.length() - offset));
                }));
            }
            Future<Long> reads = executor.submit(() -> {
                long iterations = 0;
                try {
                    do {
                        assertThat(pattern.retainedSizeInBytes()).isBetween(fresh, ceiling);
                        iterations++;
                        firstRead.countDown();
                    }
                    while (!done.get());
                }
                finally {
                    // A failed read still lets the searches finish, so the failure surfaces.
                    firstRead.countDown();
                }
                return iterations;
            });
            for (Future<?> search : searches) {
                search.get();
            }
            done.set(true);
            assertThat(reads.get()).isPositive();
        }
        finally {
            done.set(true);
            executor.shutdown();
        }
        assertThat(pattern.retainedSizeInBytes()).isBetween(fresh, ceiling);
    }

    // The reported size against the heap graph JOL walks from the same object: never below it,
    // since a missing part shows as a shortfall, and within half again of it.
    @Test
    public void testSizeMatchesHeapGraph()
            throws ReflectiveOperationException
    {
        assertMatchesHeapGraph("fresh pattern", () -> Re2.compile(Slices.utf8Slice("[a-z]+ing\\b")), (_, _) -> {}, Re2::retainedSizeInBytes);
        assertMatchesHeapGraph("pattern after matching", () -> Re2.compile(Slices.utf8Slice(WORD_ALTERNATION)), Re2::countMatches, Re2::retainedSizeInBytes);
        assertMatchesHeapGraph("LIKE pattern after matching", () -> TrinoLikePattern.compile(Slices.utf8Slice("a%b_c%d")), TrinoLikePattern::matches, TrinoLikePattern::retainedSizeInBytes);
        assertMatchesHeapGraph("500 named groups (map sizing)", () -> JavaRegexp.compile(Slices.utf8Slice(namedGroups(500))), (_, _) -> {}, JavaRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("Java default-dot literal (dot stops, span matcher)", () -> JavaRegexp.compile(Slices.utf8Slice(".*foo.*")), JavaRegexp::find, JavaRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("Rust Unicode \\b after decoding (word decoding, decoded caches)", () -> RustRegexp.compile(Slices.utf8Slice(DECODED_WORD_BOUNDARY)), (pattern, _) -> pattern.count(DECODED_TEXT), RustRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("Rust Unicode \\b reset, then ASCII (superseded decoded caches)", () -> RustRegexp.compile(Slices.utf8Slice(DECODED_WORD_BOUNDARY)), (pattern, _) -> {
            pattern.count(DECODED_TEXT);
            dfas(pattern).forEach(Dfa.DfaInstance::resetCacheExternal);
            pattern.count(TEXT);
        }, RustRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("Rust Unicode \\w after a one-shot capture (pooled NFA workspace)", () -> RustRegexp.compile(Slices.utf8Slice("\\b(\\w{0,30})favicon(\\w{0,30})\\b")), (pattern, _) -> pattern.findResult(Slices.utf8Slice("GET /favicon.ico")), RustRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("RE2 after a one-shot BitState capture (pooled BitState workspace)", () -> Re2.compile(Slices.utf8Slice("(\\w+)(\\w*)@(\\w+)")), (pattern, _) -> pattern.findResult(Slices.utf8Slice("mail alice@example")), Re2::retainedSizeInBytes);
        assertMatchesHeapGraph("Rust \\w before reverse compile (shared Unicode ranges)", () -> RustRegexp.compile(Slices.utf8Slice("([\\w!]*)([\\w!])")), (_, _) -> {}, RustRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("named-group map views (duplicate names, cached views)", () -> Re2.compile(Slices.utf8Slice("(?P<same>a)(?P<same>b)")), (pattern, _) -> {
            assertThat(pattern.capturingGroupNames().keySet()).hasSize(2);
            assertThat(pattern.capturingGroupNames().values()).hasSize(2);
            assertThat(pattern.namedCapturingGroups().keySet()).containsExactly("same");
            assertThat(pattern.namedCapturingGroups().values()).containsExactly(1);
        }, Re2::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredRe2 shared ByteFrequencies (double count)", TestRetainedSize::sharedFrequencyKeywords, (_, _) -> {}, FilteredRe2::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredRe2 prefilter DAG (AND/OR/unfiltered)", TestRetainedSize::prefilterDag, (_, _) -> {}, FilteredRe2::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredRe2 after one-call matching (atom search DFA)", TestRetainedSize::prefilterDag, FilteredRe2::matchingPatternIds, FilteredRe2::retainedSizeInBytes);
        FilteredRe2 overBudget = atomSearchOverBudget();
        assertThat(overBudget.atomSearchForDiagnostics()).as("an atom search over a 1-byte budget is left out").isNull();
        assertThatThrownBy(() -> overBudget.matchingPatternIds(TEXT)).isInstanceOf(IllegalStateException.class);
        assertMatchesHeapGraph("FilteredRe2 whose atom search exceeds its budget (keeps no atom search)", TestRetainedSize::atomSearchOverBudget, (_, _) -> {}, FilteredRe2::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredJavaRegexp after one-call matching (atom search DFA)", TestRetainedSize::javaPrefilterDag, FilteredJavaRegexp::matchingPatternIds, FilteredJavaRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredRustRegexp after one-call matching (atom search DFA)", TestRetainedSize::rustPrefilterDag, FilteredRustRegexp::matchingPatternIds, FilteredRustRegexp::retainedSizeInBytes);
        assertMatchesHeapGraph("FilteredTrinoRegexp after one-call matching (atom search DFA)", TestRetainedSize::trinoPrefilterDag, FilteredTrinoRegexp::matchingPatternIds, FilteredTrinoRegexp::retainedSizeInBytes);

        Re2 pattern = Re2.compile(Slices.utf8Slice("(\\w*)(\\w)"));
        RegexpMatcher matcher = pattern.matcher(TEXT);
        for (int find = 0; find < 100; find++) {
            assertThat(matcher.find()).isTrue();
        }
        assertThat(matcher.bitStateWorkspaceInitializedForDiagnostics()).isTrue();
        assertWithinHeapGraph("matcher after BitState finds", matcher.retainedSizeInBytes(), matcherHeapBytes(matcher, pattern, TEXT));

        // A matcher whose operation switched holds a match start set, which the pattern's size
        // reports while the matcher holds it, the set's object with its bits.
        Re2 densePattern = Re2.compile(Slices.utf8Slice("\\b[a-z]+\\b|[0-9]"));
        Slice dense = Slices.utf8Slice("ab1 cd ".repeat(16 * 1024 / 7));
        RegexpMatcher switched = densePattern.groupZeroMatcher(dense, null);
        switched.beginAllMatchOperation();
        for (int find = 0; find < RegexpMatcher.MATCH_START_SET_SWITCH_FINDS; find++) {
            assertThat(switched.find()).isTrue();
        }
        assertThat(switched.holdsMatchStartSetForDiagnostics()).isTrue();
        long setSize = densePattern.reverseProgramIfComputedForDiagnostics().cachedDfaIfPresent(Dfa.DfaInstance.Kind.LONGEST_MATCH).matchStartSetReservationForDiagnostics();
        assertWithinHeapGraph("matcher holding a match start set", switched.retainedSizeInBytes() + setSize, matcherHeapBytes(switched, densePattern, dense));
        switched.endAllMatchOperation();

        Re2 namedPattern = Re2.compile(Slices.utf8Slice("(?P<first>a)(?P<second>b)(?P<third>c)(?P<fourth>d)"));
        RegexpMatcher fewerGroups = namedPattern.matcher(TEXT, 3);
        assertWithinHeapGraph("matcher keeping fewer groups (own name map omitted)", fewerGroups.retainedSizeInBytes(), matcherHeapBytes(fewerGroups, namedPattern, TEXT));

        // A Trino case-insensitive alternation's matcher keeps a matcher for each route, and the
        // one an input switches away from lets go of the previous input.
        TrinoRegexp folded = TrinoRegexp.compile(Slices.utf8Slice("(?i)sherlock|holmes"));
        assertThat(folded.fullCaseFoldAlternationForDiagnostics() != null).isEqualTo(VectorSupport.isAvailable());
        Slice escaped = Slices.utf8Slice("\u017F" + TEXT.toStringUtf8());
        TrinoRegexpMatcher foldedMatcher = folded.matcher(escaped);
        assertThat(foldedMatcher.find()).isTrue();
        assertWithinHeapGraph("full case fold matcher on the engine", foldedMatcher.retainedSizeInBytes(), matcherHeapBytes(foldedMatcher, folded, escaped));
        assertThat(foldedMatcher.reset(TEXT).find()).isTrue();
        assertWithinHeapGraph("full case fold matcher switched to the literals", foldedMatcher.retainedSizeInBytes(), matcherHeapBytes(foldedMatcher, folded, TEXT));
        assertThat(foldedMatcher.reset(escaped).find()).isTrue();
        assertWithinHeapGraph("full case fold matcher switched to the engine", foldedMatcher.retainedSizeInBytes(), matcherHeapBytes(foldedMatcher, folded, escaped));
    }

    // What JOL walks from a matcher beyond its pattern, its current input, and the shared empty
    // input an idle matcher holds.
    private static long matcherHeapBytes(Object matcher, Object pattern, Slice input)
    {
        return GraphLayout.parseInstance(matcher, pattern, input, Slices.EMPTY_SLICE).totalSize() - GraphLayout.parseInstance(pattern, input, Slices.EMPTY_SLICE).totalSize();
    }

    private static <T> void assertMatchesHeapGraph(String row, Supplier<T> compile, BiConsumer<T, Slice> settle, ToLongFunction<T> size)
            throws ReflectiveOperationException
    {
        // A second compile, settled the same way on a short input, reaches the static tables the
        // first does, so walking both and taking away the second's walk leaves what the first
        // alone retains. Each walk follows identity, so the collector moving objects between
        // walks is harmless.
        T object = compile.get();
        T reference = compile.get();
        settle.accept(object, TEXT);
        settle.accept(reference, SHORT_TEXT);
        long nativeBytes = 0;
        List<Object> phantomReferents = new ArrayList<>();
        for (Dfa.DfaInstance dfa : dfas(object)) {
            MemorySegment segment = dfa.absolutePointerTransitionSegment();
            if (segment != null && segment.isNative()) {
                nativeBytes += dfa.absolutePointerTransitionMemory();
            }
            phantomReferents.addAll(supersededReferents(dfa));
        }
        // JOL walks a phantom reference's referent as it walks any field, but a superseded native
        // pointer table, or a start-set DFA a recall retired, is reachable only that way.
        List<Object> excluded = new ArrayList<>(phantomReferents);
        excluded.add(reference);
        long heapBytes = GraphLayout.parseInstance(object, reference).totalSize() - GraphLayout.parseInstance(excluded.toArray()).totalSize();
        assertWithinHeapGraph(row, size.applyAsLong(object), heapBytes + nativeBytes);
    }

    private static void assertWithinHeapGraph(String row, long reported, long walked)
    {
        assertThat((double) reported / walked)
                .as("%s: reported %s bytes, JOL walked %s", row, reported, walked)
                .isBetween(1.0, 1.5);
    }

    // The DFAs of a compiled pattern, or of a collection's patterns and its atom search.
    private static List<Dfa.DfaInstance> dfas(Object object)
    {
        if (object instanceof FilteredRe2 filtered) {
            return collectionDfas(filtered.patternCount(), filtered::pattern, filtered.atomSearchForDiagnostics());
        }
        if (object instanceof FilteredJavaRegexp filtered) {
            return collectionDfas(filtered.patternCount(), filtered::pattern, filtered.atomSearchForDiagnostics());
        }
        if (object instanceof FilteredRustRegexp filtered) {
            return collectionDfas(filtered.patternCount(), filtered::pattern, filtered.atomSearchForDiagnostics());
        }
        if (object instanceof FilteredTrinoRegexp filtered) {
            return collectionDfas(filtered.patternCount(), patternId -> filtered.pattern(patternId).re2(), filtered.atomSearchForDiagnostics());
        }
        List<Dfa.DfaInstance> dfas = new ArrayList<>();
        if (!(object instanceof CompiledPattern pattern)) {
            return dfas;
        }
        for (Prog program : new Prog[] {pattern.forwardProgramForDiagnostics(), pattern.reverseProgramIfComputedForDiagnostics()}) {
            if (program == null) {
                continue;
            }
            for (Dfa.DfaInstance.Kind kind : Dfa.DfaInstance.Kind.values()) {
                Dfa.DfaInstance dfa = program.cachedDfaIfPresent(kind);
                if (dfa != null && !dfas.contains(dfa)) {
                    dfas.add(dfa);
                }
            }
        }
        return dfas;
    }

    private static List<Dfa.DfaInstance> collectionDfas(int patternCount, IntFunction<CompiledPattern> patterns, Re2Set atomSearch)
    {
        List<Dfa.DfaInstance> dfas = new ArrayList<>();
        for (int patternId = 0; patternId < patternCount; patternId++) {
            dfas.addAll(dfas(patterns.apply(patternId)));
        }
        if (atomSearch != null && atomSearch.dfaForDiagnostics() != null) {
            dfas.add(atomSearch.dfaForDiagnostics());
        }
        return dfas;
    }

    private static List<Object> supersededReferents(Dfa.DfaInstance dfa)
            throws ReflectiveOperationException
    {
        Field head = Dfa.DfaInstance.class.getDeclaredField("supersededReferences");
        head.setAccessible(true);
        long referentOffset = VM.current().fieldOffset(Reference.class.getDeclaredField("referent"));
        List<Object> referents = new ArrayList<>();
        for (Object reference = head.get(dfa); reference != null; ) {
            Object referent = VM.current().getObject(reference, referentOffset);
            if (referent != null) {
                referents.add(referent);
            }
            Field next = reference.getClass().getDeclaredField("next");
            next.setAccessible(true);
            reference = next.get(reference);
        }
        return referents;
    }

    private static String namedGroups(int count)
    {
        StringBuilder regex = new StringBuilder();
        for (int group = 0; group < count; group++) {
            regex.append("(?<g").append(group).append(">a?)");
        }
        return regex.toString();
    }

    // Fifty keywords compiled with one custom byte distribution, which every pattern keeps.
    private static FilteredRe2 sharedFrequencyKeywords()
    {
        long[] counts = new long[256];
        Arrays.setAll(counts, index -> index + 1);
        Re2.Options options = Re2.Options.defaults().setByteFrequencies(ByteFrequencies.fromCounts(counts));
        FilteredRe2.Builder builder = FilteredRe2.builder();
        for (int keyword = 0; keyword < 50; keyword++) {
            builder.add(Slices.utf8Slice("keyword" + keyword), options);
        }
        return builder.build();
    }

    // Patterns with ATOM, OR, AND, and unfiltered prefilters so every array on PrefilterTree is populated.
    private static FilteredRe2 prefilterDag()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder();
        builder.add(Slices.utf8Slice(".*"), Re2.Options.defaults());
        for (int i = 0; i < 10; i++) {
            builder.add(Slices.utf8Slice("(sherlock" + i + "|holmes" + i + ").*watson" + i), Re2.Options.defaults());
            builder.add(Slices.utf8Slice("keyword" + i), Re2.Options.defaults());
        }
        return builder.build();
    }

    // The Java patterns of prefilterDag, case-insensitive with Unicode case so its classes fold.
    private static FilteredJavaRegexp javaPrefilterDag()
    {
        JavaRegexp.Options options = JavaRegexp.Options.defaults().setCaseInsensitive(true).setUnicodeCase(true);
        FilteredJavaRegexp.Builder builder = FilteredJavaRegexp.builder();
        builder.add(Slices.utf8Slice(".*"), options);
        for (int i = 0; i < 10; i++) {
            builder.add(Slices.utf8Slice("(sherlock" + i + "|holmes" + i + ").*watson" + i), options);
            builder.add(Slices.utf8Slice("keyword" + i), options);
        }
        return builder.build();
    }

    // The Rust patterns of prefilterDag, case-insensitive so its classes fold, with the keywords
    // in byte mode.
    private static FilteredRustRegexp rustPrefilterDag()
    {
        RustRegexp.Options options = RustRegexp.Options.defaults().setCaseInsensitive(true);
        FilteredRustRegexp.Builder builder = FilteredRustRegexp.builder();
        builder.add(Slices.utf8Slice(".*"), options);
        for (int i = 0; i < 10; i++) {
            builder.add(Slices.utf8Slice("(sherlock" + i + "|holmes" + i + ").*watson" + i), options);
            builder.add(Slices.utf8Slice("keyword" + i), RustRegexp.Options.bytes().setCaseInsensitive(true));
        }
        return builder.build();
    }

    // The Trino patterns of prefilterDag, case-insensitive so its literals fold in full.
    private static FilteredTrinoRegexp trinoPrefilterDag()
    {
        TrinoRegexp.Options options = TrinoRegexp.Options.defaults();
        FilteredTrinoRegexp.Builder builder = FilteredTrinoRegexp.builder();
        builder.add(Slices.utf8Slice(".*"), options);
        for (int i = 0; i < 10; i++) {
            builder.add(Slices.utf8Slice("(?i)(sherlock" + i + "|holmes" + i + ").*watson" + i), options);
            builder.add(Slices.utf8Slice("(?i)keyword" + i), options);
        }
        return builder.build();
    }

    private static Slice binaryDigitsBeforeLatin1Letters(int lines)
    {
        Random random = new Random(275);
        StringBuilder text = new StringBuilder();
        for (int line = 0; line < lines; line++) {
            for (int digit = 0; digit < 17; digit++) {
                text.append(random.nextBoolean() ? '1' : '0');
            }
            text.append(line % 2 == 0 ? '\u00E9' : '\u00D7');
        }
        return Slices.utf8Slice(text.toString());
    }

    // A collection whose atom search does not fit its one-byte budget, so it builds without one.
    private static FilteredRe2 atomSearchOverBudget()
    {
        FilteredRe2.Builder builder = FilteredRe2.builder().setAtomSearchMaxMemory(1);
        for (int keyword = 0; keyword < 50; keyword++) {
            builder.add(Slices.utf8Slice("keyword" + keyword), Re2.Options.defaults());
        }
        return builder.build();
    }

    // Words of letters in either case with the alternation's names among them, so the
    // case-insensitive DFA builds many states.
    private static Slice randomText(int length)
    {
        String[] names = {"Sherlock", "holmes", "WATSON", "Irene", "adler", "Moriarty", "lestrade"};
        Random random = new Random(42);
        StringBuilder text = new StringBuilder(length + 16);
        while (text.length() < length) {
            if (random.nextInt(8) == 0) {
                text.append(names[random.nextInt(names.length)]);
            }
            else {
                int letters = 1 + random.nextInt(9);
                for (int letter = 0; letter < letters; letter++) {
                    char base = random.nextBoolean() ? 'a' : 'A';
                    text.append((char) (base + random.nextInt(26)));
                }
            }
            text.append(' ');
        }
        return Slices.utf8Slice(text.toString());
    }
}
