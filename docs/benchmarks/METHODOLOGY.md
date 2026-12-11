# RE2 benchmarking methodology

Use this guide to compare engines and investigate performance gaps. Commands
and comparison rules belong here; measured results belong in the report data.

## Analysis principles

A benchmark difference must be explained at the algorithm, allocation, memory,
or generated-code level. "JVM overhead" is not an explanation.

1. Verify semantic and input equivalence before timing.
2. Convert elapsed time to an approximate cycle budget.
3. Account for scaling: O(1), O(n), and state-growth differences matter more
   than a single point ratio.
4. Confirm C2 compilation and sufficient warmup.
5. Consume every result and guard against constant folding.
6. Read the pinned C++ implementation before claiming a Java-specific limit.
7. Measure the complete public operation before retaining an isolated win.
8. Include source-identical controls and important unaffected paths.
9. Run all performance measurements on the designated AWS R8i and R9g hosts.
   Do not use developer Macs for screening, directionality, profiling, generated-code
   conclusions, or retained evidence. Local execution is limited to build and correctness
   checks because Apple Silicon, macOS, and its JVM code generation are not representative
   of either target architecture.
10. When JMH runs with `-f 0`, install JMH's generated compiler-command file on
    the host JVM before it starts. Otherwise benchmark inlining, stub exclusion,
    and compiler-blackhole controls differ from forked JMH even when all visible
    heap, warmup, and measurement arguments match.
11. Evaluate relative and absolute changes together. Always report the baseline,
    candidate, and absolute delta alongside a ratio or percentage. A large ratio
    on a single-digit-nanosecond operation can represent only a few cycles and
    does not by itself justify a specialized implementation, additional dispatch,
    or a more complicated execution plan.
12. Treat branch profiles from tiny isolated benchmarks cautiously. A fixed input
    can train branches differently from a production stream containing different
    data sources, lengths, and outcomes. When choosing between otherwise suitable
    implementations, account for the ability of simple branch-free code to inline
    and combine with its callers; retain extra branches only when an absolute
    end-to-end benefit justifies them.
13. Treat 2% as an investigation threshold, not an automatic veto. Determine
    whether a difference is fixed overhead or a scaling-slope change, normalize
    scalable effects per byte, match, capture, or state, and let the integrated
    public operation decide whether an isolated kernel change is useful.
14. Record an accepted trade-off's measured mechanism and counterfactual. Future
    maintainers should be able to identify the extra instruction, dependent
    load, allocation, code-size effect, or algorithmic work and should not need
    to repeat a rejected experiment merely to understand the decision.

## Publication boundary

The public report contains public API workloads that help users make a
performance decision, including relevant adversarial cases. It publishes every
row of the release campaign except a short hide list in
`benchmark-report/scripts/publication_data.py`: optimizer, engine, and
synthetic-scaling probes that do not represent user work, and LIKE controls
that duplicate a public row. The list is an editorial choice. A reviewed change
to it shows or hides rows once the publication is regenerated with
`publication_data.py --campaign … --output …`, imported, and the README
regenerated.

Keep these evidence tiers separate:

- The public report and its download contain the published rows with their
  measurements and provenance.
- Measurement-quality studies test specific claims about uncertainty,
  repeatability, process state, or platform controls. They may use targeted
  diagnostics, but those rows do not become release workloads.
- The private archive retains the complete captured campaign, including its
  hidden rows, raw observations, route and scaling probes, profiles, failed
  attempts, and superseded cohorts.

Do not routinely collect internal diagnostics during a release run. Add a
separate diagnostic campaign only when a qualification gate fails or a stated
measurement-quality question requires it. Freeze its inventory and budget
separately. The report generator drops the hidden rows from the complete
accepted campaign, and import validation rejects a publication that contains
one.

## Comparison contracts

Getting the same answer does not prove that both engines did comparable work.
Before timing, record each side's input representation, pattern and flags,
anchor, requested outputs, setup, reuse, and output construction. Different
algorithms for the same operation are fair. Asking only one engine to recover
captures, construct values, or find a boundary is not a fair engine comparison.

Corrected call contracts use new Java and native benchmark names so old raw
results cannot satisfy a new comparison. Archived manifests and captured
results stay unchanged.

| Benchmark | Requested work on both sides |
|---|---|
| `dotMatchCaptures` / `asciiMatchCaptures` | Unanchored search with one capture, in addition to the whole match |
| `searchPhoneRe2Captures` | Unanchored search with two captures, in addition to the whole match |
| `search*DfaBoolean` | Internal boolean DFA search, no match boundary, explicit resource-failure check |
| `search{Success,Success1,AltMatch}Re2FullMatch` | Public full-string match, no requested captures |

New language collectors record `benchmark_contract_version` before timing and
export a `work_contract` for each comparison. Report assembly rejects mixed
contracts across hosts. Exports without that provenance remain historical;
running a new exporter must not upgrade old measurements to a new API contract.

Current language comparisons use these work contracts:

- Bulk span sums in every language sum the spans that public `forEachMatch`
  passes, which creates one matcher per source inside timing and may switch
  dense matches to a match start set; they carry the `public-for-each-match-v1`
  work contract. Trino bulk capture counts visit capture participation through
  matchers on both sides. Each Trino or Joni side creates one matcher per
  source inside timing and reuses it for that source's matches; neither
  constructs extraction lists or replacement output for these operations.
- Trino extraction, split, and callback suites use Slice-based outputs on both
  sides. The comparator's `JoniSliceOperations` retains pinned Trino's Joni
  operation loops but returns Slice lists and passes Slice-list captures to
  callbacks instead of constructing SQL Blocks. Separate correctness checks
  compare this adapter with Trino's SQL functions.
- Rust counts, span sums, and capture counts follow the crate's iteration on
  both sides, which skips an empty match ending where the previous match ended.
  The crate side makes one call per input from C++ into the pinned `regex`
  crate's `str` API, or its bytes API where Regulator uses byte mode (a source
  that turns Unicode off, or a haystack that is not UTF-8), and reuses its
  capture locations across matches.
- LIKE construction uses prepared Slice patterns on Regulator and prepared String
  patterns on Trino LikeMatcher. This is a compiler-API comparison, not complete
  Slice-to-Trino-SQL conversion. JDK regex similarly receives prepared Strings.
- [Application](WORKLOAD_ORGANIZATION.md#applications) rows run a whole rule
  collection under one parse contract: the first rule in order that matches
  fills the result fields. Both rule sets spell `\d` and `\w` as the ASCII
  classes uap-core means, so every engine reads the same rules; the simplified
  rules also make long bounded repeats unbounded, as uap-rust does. Each side
  uses its library the way its own users do: the `regex-filtered` crate gets
  uap-rust's whole rewrite in the simplified rules, and only its ASCII classes,
  with bounded repeats kept, in the rules as written. A library with a grouped,
  prefiltered approach uses it, such as native `FilteredRE2` with an atom set or
  the `regex-filtered` crate, and a library without one loops over the rules, as
  JDK `Pattern` and Joni do.

  Regulator reads pre-encoded UTF-8 Slices and the JDK reads Strings, both
  prepared outside the timed region. Every engine writes each parse to storage
  the pass reuses: a field taken from a group is copied into its own buffer, and
  a fixed replacement is prepared with its hash when the parser is built.

  The RE2 comparator builds its atom set as Python's `re2.Filter` does, confirms
  the winning rule with `FirstMatch`, and then searches that rule again for its
  captures, the route uap-rust also takes. On the browser parse of the rules as
  written, native RE2's default 8 MiB memory budget resets one rule's DFA once
  per pass, which 24 MiB and the simplified rules do not; every engine runs on
  its own default budget, as [Memory budgets](#memory-budgets) describes.

  Java user-agent libraries cache results by user agent; no benchmark engine
  caches results, so the rows measure the uncached parse. Each comparator's
  parse of every text must equal Regulator's byte for byte before its own
  timings are collected.

Retain results from unequal-work or obsolete API comparisons as historical
evidence, without speedups, deltas, win/loss colors, or crossover claims. Do not
add artificial comparator work or a production API just to make a chart
symmetric. First decide whether the comparison measures matching, extraction,
replacement, or full SQL integration. Preserve the raw measurements regardless
of the outcome. For timing variability, show the status and measured times
directly rather than a footnote symbol or an unsupported winner.

### Memory budgets

Each engine runs at its own default memory limit, except on a few language bulk
rows that run at a budget of their own, set in the budget list. Every engine
with a memory limit runs such a row at its budget, and the report shows the
budget as a pill beside the row's name. A listed row's compile sibling, the row
that compiles the same pattern, is listed at the same budget and languages, so
a pill means the row's whole setup runs at that budget.

| Engine | Setting at the row's budget |
|---|---|
| Regulator (Rust, RE2, Java, Trino) | `setMaxMemory` |
| Rust `regex` crate | `RegexBuilder::size_limit` and `dfa_size_limit`, each the full budget |
| Native RE2 | `RE2::Options::set_max_mem` |
| JDK `Pattern`, Joni | No memory limit |

RE2's `max_mem` covers its programs and DFAs together, while the crate limits
its compiled program and each lazy DFA cache separately, so at a given budget
the crate may hold more than the budget in all. The budget list,
[`benchmark-memory-budgets.tsv`](../../src/test/resources/io/airlift/regulator/benchmark-memory-budgets.tsv),
names the budgeted rows, their languages and their budgets, with the compile
sibling rule as its header comment. The [language
collector](../../tools/re2-benchmark/language/README.md) and the Regulator
Rebar runner both read it.

In Rebar's own runs, Rebar's `engines/regulator` runner, now at runner version
`budgets-3`, bundles a copy of the budget list and gives Regulator's two
engines the same budgets, keyed by the Rebar benchmark name: `regulator/re2` a
row's RE2 budget and `regulator/rust` its Rust budget. A pattern the list does
not name that Regulator's default rejects compiles at that runner's 384 MiB
fallback. Rebar's input has no budget key, so its comparators run at Rebar's
own settings, which we don't change. Its `re2` engine leaves RE2's `max_mem` at
the 8 MiB default. Its `rust/regex` engine builds the crate's meta regex with a
100 MiB NFA size limit and the crate's defaults otherwise: a 2 MiB lazy DFA
cache, a 1 MiB one-pass DFA, and a 40 KiB full DFA tried only for an NFA of at
most 30 states.

Reports from campaigns before row budgets ran native RE2 at its 8 MiB `max_mem`
default and the crate at its 10 MiB `size_limit` and 2 MiB `dfa_size_limit`
on every row. On a budgeted row the comparator's time can therefore differ
from an earlier report because of the budget, not an engine change. Manifests
that recorded a 96 MiB budget for `unicode/overlapping-words` english and
russian ran those rows at 96 MiB in every engine with a memory limit, where
native RE2 ran them on its DFAs instead of its NFA, and manifests that recorded
one for RE2, Java, and Rust `dictionary/search/english-10` and its compile
sibling ran native RE2 and the Rust crate there at 96 MiB too. Those rows now
run at each engine's default, so native RE2's and the Rust crate's times
differ from those reports for the same reason.

## Harness protocol

Every harness that produces a report row charges each engine the same small,
stated cost to reach its next input. Before this protocol, the JMH harnesses
picked each input through a list, a record, and a modulo or mask, about 15–40
cycles per input. The native runners spent about 4. On 30-byte inputs that
difference was several nanoseconds, charged only to the JVM engines. Results
measured under the earlier per-call rotation are not comparable with results
under this protocol, and the language work contract records which applies.

The protocol, pass-v1, applies to the language lifecycle, everyday Trino
operation, and specialized-pattern harnesses, on the JVM and native sides alike:

- Each case's inputs are prepared before timing as a flat array of the engine's
  own input type: Slice for Regulator and Joni, String for the JDK, and a
  byte-string view for native RE2 and the `regex` crate.
- One JMH invocation, or one Google Benchmark iteration, is one pass over all
  the case's inputs. One operation is one input: JMH divides by the input count
  through `@OperationsPerInvocation`, and the native runners report
  `inputs_per_iteration`, which the collectors divide by.
- Every harness passes the same eight inputs in the same order, the order of the
  workload file. Each engine's branch predictors therefore learn the same cycle.
- Each result is consumed as it is produced: by a JMH `Blackhole` with compiler
  blackholes, or by `benchmark::DoNotOptimize`. Nothing is accumulated.
- Loop-invariant engine state, such as the pattern, matcher, capture group,
  and scratch, is read before the loop. The loop body loads an input, calls the
  engine, and consumes the result.
- Each side pays one call per input. Every JVM per-input operation is a
  compiled call that the JIT may not inline into the pass, through JMH's
  `@CompilerControl(DONT_INLINE)`, as each native engine is an out-of-line
  call. The native runners call RE2 and the crate's C interface with no
  link-time optimization across either boundary. The engine is fully compiled
  inside its call, and harness helpers between the operation and the engine's
  API are always inlined into it. Each call reloads the engine's own state, so
  no engine work is hoisted across inputs or passes. AWS measured a HotSpot
  call at about 0.4–0.7 ns per input more than a native call: the JVM null
  took 1.52 ns on r9g and 1.20 ns on r8i, against 0.71–0.88 ns for the native
  nulls.
- Compilation stays one compile per operation. Single use compiles once for
  each input of the pass.

These per-call costs belong to an engine's public API, so they stay inside
timing:

- The JDK's `Matcher.reset` for each input String.
- Joni's construction of a matcher for each input, as Trino's byte-array route
  does, and Joni's reading of the Slice's array, offset, and length.
- Trino's own operation shapes, such as `contains`, `count`, and the reset
  group-zero matcher for find.
- Result construction: extracted values, lists, and replacement output.
- The `regex` crate's C interface crossing, a call with no unwinding and no
  UTF-8 recheck. The crate's inputs are validated once, when the workload loads.

Picking each input through a list or record, modulo or mask arithmetic, and
bounds checks on input views are harness costs, and the protocol removes them.
Stepping through the input array remains, as does any dispatch on which engine
is under test, but that dispatch happens once per pass, not once per input.

Each pass-v1 harness has a null engine: it returns the input's byte length for
every operation, without matching, through the same call boundary as the
harness's engines. That is a method the JIT may not inline in the JVM, and in
both native runners an opaque out-of-line function in its own translation unit.
The crate shim stays unchanged, because adding code to it moves the crate's code
and changed a bulk row by 15% on Graviton. Its time per input is that harness's
own overhead. The language collector measures the null engine of the JVM, RE2,
and crate harnesses on one case for the three reused operations. The report
shows these times in its methodology, never as ranked rows. The lifecycle class
selects its null engine with `engine=null`; every everyday and specialized JMH
class has a `nullEngine` method for diagnostics.

The bulk, TPC-H LIKE, single-input LIKE, and uap-core application harnesses
are outside pass-v1. Their operations are already a whole workload, a whole
column, one fixed input, or a whole parse pass or parser build, and both sides
of each comparison run the same loop.

## Java benchmarks

Representative JMH classes include:

| Class | Purpose |
|---|---|
| `BenchmarkRe2Search` | Public and DFA search scaling |
| `BenchmarkRe2SearchNfa` | NFA search scaling |
| `BenchmarkRe2SearchExtra` | Successful and failed searches across engines |
| `BenchmarkRe2Parse` | Parsing and capture extraction |
| `BenchmarkRe2FullMatch` | Full-match scaling |
| `BenchmarkRe2Practical` | Practical patterns and compile cost |
| `BenchmarkRe2CompileFocused` | Parser, compiler, and cold-DFA costs |
| `BenchmarkDfaCache` | Cache sharing, construction, and reset behavior |
| `BenchmarkSharedPatternThreads` | One compiled pattern searched by many threads, with warm, cold, and thrashing DFA caches, against a pattern compiled for each thread |
| `BenchmarkDfaSelfLoopExitScan` | Small exit-set and stay-range self-loop scanning |
| `BenchmarkBoundedCharacterClassCounter` | Specialized counting versus repeated matching |
| `BenchmarkRe2PublicApi` | Boolean, caller-buffer, result, and matcher APIs |
| `BenchmarkTrinoScanPlan` | [Trino scan-plan integration](SCAN_PLAN.md): public operations, mixed plans, suffix semantics, and fallback controls |
| `BenchmarkTrinoScanProfiles` | The twelve plans of the `BenchmarkTrinoScanPlan` `OPTIONAL_MIXED` workload, run individually, interleaved, or grouped to investigate shared execution profiles, with and without [generated kernels](SCAN_PLAN.md#benchmarks), and the same rows without the scan plan |
| `BenchmarkTrinoScanKernelDispatch` | A constant pattern's operations bound as handles, interpreted or [generated](SCAN_PLAN.md#benchmarks) |
| `BenchmarkRe2ScanPlan` | The `BenchmarkTrinoScanPlan` patterns and rows through public RE2 operations, where `$` is a strict end, plus non-ASCII and malformed UTF-8 rows for its URL, unanchored URL, long-host, and unanchored-tail shapes; folds of `s` and `k` whose rows match through the long s and the Kelvin sign; and `\d` and `\w` captures whose rows hold a few non-ASCII letters and Unicode digits, [with and without the scan plan](SCAN_PLAN.md#re2-patterns) and with [generated pattern classes](SCAN_PLAN.md#re2-java-and-rust-pattern-classes) |
| `BenchmarkJavaScanPlan` | The `BenchmarkRe2ScanPlan` workloads and rows through public Java operations, each pattern written in Java syntax for the same match or, with `javaDollar=true`, keeping Java's `$` and, with `javaLineTerminators=true` and without dotAll, Java's default dot, [with and without the scan plan](SCAN_PLAN.md#re2-patterns) and with [generated pattern classes](SCAN_PLAN.md#re2-java-and-rust-pattern-classes) |
| `BenchmarkRustScanPlan` | The `BenchmarkRe2ScanPlan` workloads and rows through public Rust operations, each pattern written in Rust syntax for the same match or, with `unicodePerlClasses=true`, keeping Rust's Unicode `\d` and `\w`, [with and without the scan plan](SCAN_PLAN.md#re2-patterns) and with [generated pattern classes](SCAN_PLAN.md#re2-java-and-rust-pattern-classes) |
| `BenchmarkClickBenchRegexp` | [ClickBench URL pattern](CLICKBENCH_REGEXP.md): dot-all matching, capture, replacement, and host/path scaling |
| `BenchmarkExpressionPlans` | Direct expression plans and general controls |
| `BenchmarkEverydayTrinoRegexp` | Application-shaped Trino operations, one pass over each workload's eight Slice values |
| `BenchmarkSpecializedTrinoRegexp` | [Specialized-pattern workloads](SCAN_PLAN.md#benchmarks): one Trino operation per workload with the regular engine, the specialized engine, and the compiled pattern const-bound the way an engine like Trino binds it, each pattern in its own JVM |
| `BenchmarkSpecializedRe2` | The specialized-pattern workloads through public RE2 operations, in the same three variants, beside native RE2 |
| `BenchmarkSpecializedJavaRegexp` | The specialized-pattern workloads through Java matcher operations, in the same three variants, beside JDK `Pattern` |
| `BenchmarkSpecializedRustRegexp` | The specialized-pattern workloads through Rust matcher operations, in the same three variants, beside the `regex` crate |
| `BenchmarkTrinoRegexp` | Fixed-haystack Trino operation diagnostics |
| `BenchmarkTrinoRows` | [Normative Trino rows](#normative-trino-rows): one Trino function per real corpus row, for literals, ordered pairs, and `.*literal.*` |
| `BenchmarkTrinoLikeRows` | [Normative Trino rows](#normative-trino-rows): one Trino LIKE contains or ordered match per real corpus row, interpreted or generated |
| `BenchmarkUapCoreRe2` | [Application](WORKLOAD_ORGANIZATION.md#applications) rows: uap-core's browser and OS rules, as written or simplified, parsing uap-core's test user agents and building each section's parser through a `FilteredRe2`, beside native `FilteredRE2` |
| `BenchmarkUapCoreJavaRegexp` | The application rows through a `FilteredJavaRegexp` and a first-match loop of `JavaRegexp`s, beside a loop of JDK `Pattern`s |
| `BenchmarkUapCoreRustRegexp` | The application rows through a `FilteredRustRegexp`, beside the `regex-filtered` crate |
| `BenchmarkUapCoreTrinoRegexp` | The application rows through a `FilteredTrinoRegexp` and a first-match loop of `TrinoRegexp`s, beside a loop of Joni |
| `BenchmarkUapCore` | The public uap-core browser and OS user-agent rules as an application runs them: each section's rules in a `FilteredRe2` whose atoms one `Re2Set` finds, over uap-core's test user agents and a seeded diagnostic corpus of atom fragments; the crawler rule (browser rule 51), each atom set, each prefilter step, and full parses on per-thread or shared compiled sections |

Compile the test classes and resolve their classpath with Maven:

```bash
./mvnw test-compile -q
CP="target/test-classes:target/classes:$(./mvnw -q dependency:build-classpath -DincludeScope=test -Dmdep.outputFile=/dev/stdout 2>/dev/null)"
```

On a developer machine, list available methods without running timings:

```bash
java --add-modules jdk.incubator.vector -cp "$CP" \
  org.openjdk.jmh.Main -l 'io.airlift.regulator.BenchmarkRe2Search.*'
```

On the designated AWS hosts, benchmark classes using the common runner accept:

```text
[filter] [forks] [warmupIterations] [measurementIterations] [iterationTimeMillis]
```

Use the AWS execution path below for all timing runs. The bounded Regulator
protocol uses independent top-level JVMs with JMH compiler controls installed
on each host process. Pinned Joni uses a proper fork per primary host; the three
primary replicas provide three isolated Joni JVMs per row. Functional smoke
uses one short process and is not retained timing evidence.

## Native RE2 baseline

`tools/re2-benchmark/build.sh` builds the
[language collector's](../../tools/re2-benchmark/language/README.md) native
runners named by `RE2_BENCHMARK_TARGETS`. The build fetches pinned RE2, Abseil,
and Google Benchmark sources. The language manifest makes Java and C++ consume
identical pattern and input bytes; native RE2 engine code is unchanged.

| Dependency | Commit |
|---|---|
| RE2 | `972a15cedd008d846f1a39b2e88ce48d7f166cbd` |
| Abseil | `d38452e1ee03523a208362186fd42248ff2609f6` |
| Google Benchmark | `192ef10025eb2c4cdd392bc502f0c852196baa48` |

Native and Java pairs must agree on operation, input, engine route, caching,
captures, encoding, memory budget, and expected result. A Java/native
elapsed-time ratio below `1.00` means Java is faster; above `1.00` means Java
is slower.

## Trino comparators

`BenchmarkEverydayTrinoRegexp` measures Regulator's scalar operations over a
fixed sequence of changing Slice values. Its Trino counterpart measures Airlift
Joni with the same patterns, Slice offsets, input order, operation arguments,
and expected outputs.

[`WORKLOAD_ORGANIZATION.md`](WORKLOAD_ORGANIZATION.md) defines the population,
family balancing, comparator applicability, and reporting rules. Rebar bulk
text, compilation, and diagnostics are reported independently rather than
combined by row count.

The language bulk comparison runs the Rebar workloads for native RE2,
Regulator, and pinned Joni. A checksummed exhaustive ledger records
incompatible syntax or semantics.
A compatible workload that exceeds the fixed verification timeout remains a
runtime `did-not-finish` outcome rather than being reclassified as incompatible.
Each bulk runner selects the workload's Rebar model, such as grep or
count-spans, once per timed call, outside its per-line and per-match loops.
Reports measured before that change selected the model inside those loops, so
their bulk rows do not compare directly with later ones.

Run semantic smoke tests before timing either side. A comparator mismatch is a
correctness problem, not a performance result.

## Normative Trino rows

`BenchmarkTrinoRows` measures the paths Trino calls once per row, such as
literal scans. A query costs roughly rows × (fixed per-call cost + per-byte
cost × row length), so a normative workload has:

- real corpus rows with their natural lengths, never synthetic padding
- 4,096 sampled rows per workload, repeats kept as they occur in the corpus,
  visited in one fixed shuffled order over all 4,096 rows, rather than a few
  repeating rows
- mostly non-matching rows, with the hit rate recorded for each literal
- literals chosen by a written rule over first-byte frequency and row hit rate,
  and ordered pairs of candidate literals, each in at least 1% of sampled rows,
  chosen by a written rule over the pair's row hit rate
- for regexp, each literal searched again as `.*literal.*`, which takes the
  dot-star literal route rather than the exact-literal route
- results per row: ns/row, the absolute ns difference, and ns/byte

The workloads are OpenSubtitles English, Russian, and Chinese, nginx and Apache
access logs, six pooled loghub application logs, and a 32 MiB prefix of one GH
Archive hour. The
[workload guide](../../tools/re2-benchmark/trino-rows/README.md) defines the
rows, the literal and pair rules, the corpus provisioning, and the core-tier and
full-suite JMH arguments. The benchmark's Joni twin, `BenchmarkTrinoRowsJoni`
in the [Trino/Joni comparator](../../tools/re2-benchmark/trino-joni/README.md),
runs the same cells through Trino's Joni functions.

`BenchmarkTrinoLikeRows` measures the LIKE paths Trino calls once per row on
the same cells, except the `.*literal.*` cells. It searches each literal with
the pattern `%literal%`, and each ordered pair with `%a%b%`, without an escape
character, and rejects a literal containing `_`, `%`, or `\`. It matches every
row with the interpreted pattern and with the pattern's generated bytecode,
each bound as a query engine binds a constant pattern. Its twin,
`BenchmarkTrinoLikeRowsTrino` in the same comparator, runs the cells through
Trino's LIKE functions.

The [maintenance guide](../MAINTAINING_REGULATOR.md#normative-trino-rows-gate)
defines how these results gate a change against base, Joni, and Trino's LIKE,
and which benchmarks serve as its edge controls.

## AWS execution

`tools/re2-benchmark/baseline/run-campaign.py` partitions the frozen manifest
into work units of about 15 minutes and leases them to R8i and R9g worker hosts
that it launches. Each worker installs the frozen
candidate archive and its platform's prebuilt engines and compiled candidate
classes, so it runs no Maven build, records environment metadata, pins
benchmark processes to physical cores, and measures one unit at a time,
recording the hypervisor's CPU steal over each route. A unit runs as one or
more measured groups, each uploaded as it finishes, so a Spot reclaim loses
only the running group: the controller keeps the finished groups and requeues
the rest. The controller collects the artifacts and terminates all cloud
resources.

Final runs require:

- a clean committed candidate
- qualification provenance
- pinned JDK and comparator revisions
- workload and source checksums
- no overlapping process on a sibling hardware thread
- a candidate and its comparators in the same measured group, on the same host

Exploratory measurements and comparisons of alternative implementations must
also run on R8i and R9g. Do not use local timings to accept or reject a
candidate, or to decide whether it deserves a target-host run.

No two of a unit's three replicas share an instance, even when an interrupted
replica finishes its groups on another; different units may share a host. Each
platform has its own ordered list of AWS regions and its own purchase policy:
Spot with an On-Demand fallback, Spot only, or On-Demand only. Each Spot launch
goes to the region of its list with the best Spot placement score, when scores
are available, that has quota headroom; an On-Demand launch takes the first
region of its list with headroom. Every region runs the same pinned image,
identified by the name of its Oregon pin, and every result records its host's
region and market.

See the [AWS guide](../../tools/re2-benchmark/aws/README.md) for commands,
environment variables, machine-hour planning, and Spot/On-Demand costs.

## Profiling

Profile after reproducing a stable gap in the complete operation.

```bash
# JIT compilation
java -XX:+PrintCompilation --add-modules jdk.incubator.vector -cp "$CP" \
  io.airlift.regulator.BenchmarkRe2Search

# Assembly, with hsdis installed
java -XX:+UnlockDiagnosticVMOptions -XX:+PrintAssembly \
  -XX:CompileCommand=print,*Dfa.searchLoop \
  --add-modules jdk.incubator.vector -cp "$CP" \
  io.airlift.regulator.BenchmarkRe2Search
```

JFR, async-profiler, Linux `perf`, C2 ideal graphs, and native disassembly are
appropriate when ordinary profiles do not explain the cycles.

When a bounded JMH protocol disagrees with the full protocol, compare the
generated benchmark stub as well as the production methods it inlines. Record
the compiled-code size and normalized instruction stream, and count memory
operand instructions before attributing a difference to extra loads. If those
are identical, inspect allocation per operation and the iteration-by-iteration
GC cadence. Short iterations can report mutator-only speed when periodic
collection cost lands in one outlier that the row median discards; move that
measured parameter group to the full protocol instead of weakening the
equivalence gate.

## Retained memory

Production accounting uses `SizeOf` and charges all DFA storage the DFA
retains to the owning budget. Tables that a reset, a growth, or the DFA budget
rule superseded, held only by in-flight searches, are uncharged, as [Shared
DFA Concurrency](../../REGULATOR_DECISIONS.md#shared-dfa-concurrency)
describes. Tests cover construction, growth, and reset in the compressed
reference layout CI runs.

JOL is a test-scope dependency only for the `TestRetainedSize` guard, which
compares each estimate with JOL's walk of the same objects. The surefire
configuration sets the properties that let JOL measure without attaching the
serviceability agent. JOL is never a production dependency. Compare complete
retained graphs, not only shallow objects.

## Measurement protocol

### Java

The original [baseline dispatch protocol](../../tools/re2-benchmark/baseline/SHARD_DISPATCH.md#jmh-protocol)
is authoritative for baseline shards. It defines the bounded Regulator process
sets, Joni fork policy, allocation collection, and per-host equivalence
checks. Do not replace it with a blanket five-fork or one-second setting.

The [language collector](../../tools/re2-benchmark/language/README.md#target-host-measurement-and-saved-data)
uses its own frozen protocol and receipts.
The 1.0 report's measurement-quality follow-up used separately frozen
[replacement protocols](https://github.com/airlift/regulator/blob/a087e3a8bc7f826a63f70d6186ba32936bf2800c/tools/re2-benchmark/baseline/REMEASUREMENT.md)
and the language profiles described in that collector guide. They preserved
workload identities and release identity while replacing selected measurements
with isolated forks and separate allocation profiling. These are qualified
exceptions to the original protocol, not changes to archived observations.

Record process/fork boundaries, warmup, iteration duration, heap, suite order,
and allocation settings. Shorter measurements are valid only under the relevant
protocol's qualification gates, not as an ad hoc way to reduce cost.

Keep cold compilation and steady-state matching in separate results.

### Native

Use Google Benchmark with the same manifest, checksums, thread count, minimum
duration, and at least five repetitions. Record JSON and exact release compiler
flags. Follow the [harness protocol](#harness-protocol): one iteration is one
pass over the inputs, and each result is consumed with
`benchmark::DoNotOptimize`.

### Statistics

Public comparisons estimate mean operation cost. Average measured iteration
costs within a process, independent processes within a host, and hosts with
equal weights. Divide the candidate mean by the comparator mean. Historical
median estimates remain available in the original captures and baseline
diagnostic tables; never relabel an old aggregate as a new measurement.

The public report shows approximate 95% percentile intervals from 4,000
reproducible hierarchical bootstrap draws. Resample paired hosts together,
then whole JVM forks within each host. Native repetitions within one invocation
are one process, not independent forks. Before/after native invocations form
two process observations. The [analysis instructions](../../benchmark-report/analysis/README.md)
provide the exact estimator, limitations and independent replay command.

In a campaign of work units, the unit replica takes the host's place: processes
nest within a measured group of a unit attempt, and a row's independent samples
are the replicas of the one unit that owns it, no two sharing an instance.
Different units may share a host. The
[reduction rules](../../tools/re2-benchmark/baseline/REPORTING.md#inputs)
define ownership and pairing.

Three or four hosts cannot establish a distribution-free precision guarantee
or rule out unobserved machine or compiler states. Show observed host and process
ranges separately from intervals around a mean. An interval crossing parity
means that this sample does not establish a winner; it is not a failed job or
proof of equivalence. Never count individual iterations as independent hosts.
A precise one-percent difference can establish a direction; there is no blanket
five-percent tolerance for declaring a winner. Whether an established difference
matters is a separate question, which the public report answers with its
[significance tiers](#report-significance). Coefficients of variation describe
execution variability and are not error bars on the estimated mean.
A native control can identify shared changes, but different algorithms can
respond differently to the same hardware. Native brackets do not measure the
machine simultaneously with Java and cannot remove all environmental variation.

Show baseline and candidate times and their absolute difference alongside each
ratio. Compare how costs grow with input size. A large percentage on a
few-nanosecond operation may be a negligible fixed cost; a small percentage on
a large input may reveal an important scaling regression. Account for the
complete operation, generated-code complexity, and whether the benchmark's
branch distribution represents the workload. Avoid a winner claim when
measurement uncertainty overlaps the claimed difference.

Investigate when:

- either implementation appears more than five times faster
- an expected constant-time path scales with input
- an expected linear path appears constant
- the ratio changes materially with input size
- coefficient of variation exceeds 5%, a review screen rather than an acceptance cutoff
- allocation appears in an allocation-free contract

### Report significance

The public report judges each comparison by two measures: Regulator's absolute
time gap and the time ratio. The gap is per input byte for text-processing,
literal-probe, and stress rows, and per call for all other rows. Everyday gaps
are mostly a fixed cost per call, so a per-byte gap would depend on input
length. The per-call thresholds are the per-byte thresholds at a typical
everyday input of about 18 bytes, rounded.

Each comparison falls in one of five symmetric tiers. Each tier has a symbol,
so color is never the only cue:

| Tier | Symbol and color | Rule |
|---|---|---|
| Tie | ≈, gray text | Any one of: a gap under 0.1 ns per byte or 2 ns per call; a ratio from 0.95 to 1.05; a range of per-host ratios that includes 1; a 95% ratio interval that includes 1 |
| Clear win or loss | ▲ or ▼, full green or red | Not a tie, with a gap of at least 0.3 ns per byte or 5 ns per call and a ratio of at most 0.8 or at least 1.25 |
| Modest win or loss | △ or ▽, pale green or red | Every other win or loss |

A difference under the tie gap is too little for its ratio to say much about
cost. Gains between Regulator variants, such as tuned over default or compiled
over uncompiled, have no gap or host range, so their ratio and interval decide.

### Host check

A bad host shows in the rows it measured, so the reducer judges each host
against the other replicas of its rows rather than against itself. On every
primary row whose three replicas passed, a host's deviation is the log of its
score over the row's median score, signed to be positive when slower for both
time and throughput units. One outlying host therefore leaves its two partners
near zero. A host that measured at least 20 such rows is flagged when its median
deviation is above 2% slow or the median absolute deviation of its deviations is
above 3%, and any host is flagged when CPU steal took more than 1% of its time.
A flagged host's samples leave every aggregate, and each unit it measured is
confirmed on a fourth instance. When only one of a row's primaries was flagged
and the confirmation host passes, the row resolves from the two remaining
primaries and the confirmation; otherwise it stays unresolved. The
[reduction rules](../../tools/re2-benchmark/baseline/REPORTING.md#host-check)
give the exact computation.

The limits come from the 378 of an earlier campaign's 396 hosts that measured
at least 20 such rows: the worst whole host ran 1.3% slow and 1.5% noisy, and
random 20-row samples of hosts reached 1.6% slow and 2.4% noisy at the 99.9th
percentile, so 2% slow and 3% noisy sit above both.
Steal is the hypervisor's direct report of a noisy neighbor.

The host check replaces per-unit calibration, which could not see a uniformly
slow host because such a host agrees with itself.

## Bounded investigations

Set a round limit and stopping conditions before changing code. Each round tests
one measured hypothesis with candidate-before, exact source control, and
candidate-after on the same host.

Stop when:

- representative paths reach parity
- the round ceiling is exhausted
- no measured mechanism can plausibly recover the gap
- correctness, lifecycle, or memory accounting fails
- an important protected regression has been measured, explained, and rejected
  under the investigation's stated acceptance rule

Do not open another round merely because a rejected candidate helped a different
workload.

## Capture decomposition

For slow capture operations, measure the actual public route in stages:

1. control operation
2. matcher setup
3. forward boundary search
4. reverse boundary search
5. capture engine
6. composed operation
7. result consumption

Account for the public operation's time before naming a root cause.
Reusable matchers may own scratch arrays, but tests must prove reuse, reset,
absence of retained input references, and caller-buffer allocation contracts.

## Investigation workflow

1. Reproduce the exact semantic operation and expected result.
2. Confirm input bytes, sizes, seeds, options, anchors, and memory budgets.
3. Verify warmup and tier-4 compilation.
4. Compare scaling across sizes.
5. Read the corresponding pinned C++ path.
6. Profile the complete operation.
7. Isolate the responsible engine or scanner.
8. Inspect generated code when profiles do not explain the cycles.
9. Add a deterministic path-selection or representation test.
10. Measure the candidate and protected controls on Intel and Graviton.

Optimize in this order:

1. algorithm and route
2. data representation and allocation
3. memory access and cache behavior
4. low-level SWAR, Vector API, and branch shape

A faster component is useful only if it improves the complete operation.
