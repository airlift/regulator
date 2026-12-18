# Investigating Regulator performance

Start with a material gap in the [report](https://airlift.github.io/regulator/benchmarks/)
or representative production evidence. Read [How we measure](HOW_WE_MEASURE.md)
to identify what the row times. Use [release qualification](QUALIFICATION_PLAN.md)
when you need to collect a complete report.

## Investigation workflow

1. **Reproduce the exact operation.** Pin the source and comparator revisions,
   input bytes, sizes, seeds, pattern options, anchor, outputs and memory
   budgets. Verify identical results and [equivalent work](#comparison-contracts).
2. **Trace the public call.** Identify the selected plan, engine, fallback,
   capture recovery and output construction. Check other languages sharing
   the path and include nonzero Slice offsets.
3. **Establish a baseline on R8i and R9g.** Check warmup, tier-4 compilation,
   allocation and scaling across sizes. Include a source-identical control
   and representative unaffected paths. Separate cold compilation, first
   use, cache growth and steady-state matching.
4. **Explain the gap.** Profile the complete call, then isolate the scanner
   or engine. For native RE2 comparisons, read the pinned C++ path. Check
   the algorithm and route first, then representation and allocation,
   memory access, and finally vectorization, SWAR or branch shape.
5. **Test the explanation.** Write a deterministic test for the intended
   route or representation. Verify that it fails before the change and
   passes afterward. Run the
   [correctness gate](../MAINTAINING_REGULATOR.md#correctness-gate).
6. **Decide on the complete operation.** Remeasure the motivating case,
   protected controls and affected qualification shards. Apply the
   [performance gate](../MAINTAINING_REGULATOR.md#performance-gate) and
   document accepted trade-offs in [the decisions](../../REGULATOR_DECISIONS.md).

## Analysis principles

Report baseline and candidate times, absolute delta and ratio together.
Convert the delta to approximate cycles using the host frequency. Estimate
the fixed cost separately from the slope per byte, match, capture or state.
A large ratio on a short call can cost only a few cycles. A small per-byte
loss grows with every input.

Treat 2% as an investigation threshold, not an automatic veto. Explain
regressions in terms of work, instructions, dependent loads, allocation or code
size. Compare branch profiles on changing inputs before adding a branch for one
predictable case. Record the measured mechanism and what happened when you
changed it.

## Bounded investigations

Agree on a machine-hour budget, a round limit and a stopping rule. Test one
hypothesis per round. For a bracketed comparison run the candidate, exact
source control and candidate again on the same host. Separate campaign
candidates do not guarantee that placement.

Stop at parity, a budget or round limit, or when the evidence rules out a
plausible improvement. Stop on a correctness, lifecycle or accounting failure
or a protected regression that fails the agreed rule. A gain on a different
workload needs its own justification.

## Comparison contracts

Check what each benchmark asks the engine to do. For example,
`searchEasy0Re2` asks the public API whether the text matches.
`searchEasy0DfaBoolean` asks the DFA directly and checks for resource failure.
Equal booleans do not establish that the public call took the DFA route.

| Benchmark | Requested work on both sides |
|---|---|
| `dotMatchCaptures` / `asciiMatchCaptures` | Unanchored search with one capture, in addition to the whole match |
| `searchPhoneRe2Captures` | Unanchored search with two captures, in addition to the whole match |
| `search*DfaBoolean` | Internal boolean DFA search, no match boundary, explicit resource-failure check |
| `search{Success,Success1,AltMatch}Re2FullMatch` | Public full-string match, no requested captures |

Record representation, setup, reuse, search window, requested groups,
encoding, caching and output construction on each side. Match the work
required by the API. Different algorithms may implement it. Do not add
artificial work to make the implementations look alike.

Follow the [language verification gate](LANGUAGE_COMPARISON_PLAN.md#verification-gate).
Use new benchmark identities when changing the timed contract. Preserve
`benchmark_contract_version` and each exported `work_contract`. Report
assembly rejects mixed contracts across hosts. Never upgrade missing
provenance, compare incompatible work or turn a timeout into a syntax error.
Keep the raw evidence even when a comparison fails.

### Bulk and application operations

- Select the Rebar model once per timed call, outside line and match loops.
  For span sums, time the public `forEachMatch` on each source, including
  its matcher setup (`public-for-each-match-v1`). A dense match stream can
  switch to a match start set. For Trino capture counts, both sides create
  a matcher per source and count participating groups without constructing
  an extraction list.
- Follow Rust's iteration rule on both sides. Skip an empty match ending
  where the previous match ended. Cross from C++ into the crate once per
  input and reuse capture locations. See the
  [input contracts](HOW_WE_MEASURE.md#what-the-clock-includes) for byte mode
  and the prepared String inputs to the JDK and Trino LIKE compilers.
- For [applications](WORKLOAD_ORGANIZATION.md#applications), compare every
  output byte before timing. Preserve rule order. Disable user-agent result
  caching. Reuse field storage across the pass, copy captured fields into
  their buffers and prepare fixed replacements and hashes at parser build.
  Native RE2 finds atoms, uses `FirstMatch` to select a rule and searches
  that rule again for captures. Check for DFA resets under the default budget
  before attributing a gap to the matching loop. On the browser rules as
  written, one rule resets native RE2's DFA once per pass at 8 MiB. The
  simplified rules avoid this reset, as does a diagnostic run with a
  24 MiB budget. Keep each
  engine's default for the application comparison.

### Memory budgets

Use each engine's default memory limit unless the budget list names the
row and language. Apply the listed budget to every configurable engine.
The row's compile sibling, which compiles the same pattern, must list the
same languages and budget.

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
is shared by the [language collector](../../tools/re2-benchmark/language/README.md)
and this repository's Rebar runner. Rebar's own `engines/regulator` runner
bundles a copy. When the list changes, update that copy and its version
along with the [version and checksum pins](../../src/test/java/io/airlift/regulator/RebarRunner.java).

In Rebar's own runs, `engines/regulator` (`budgets-3`) uses a 384 MiB
fallback for unlisted patterns that exceed Regulator's default limit.
Rebar's comparators keep their own settings. RE2 uses its 8 MiB `max_mem`
default and `rust/regex` uses a 100 MiB NFA limit and a 2 MiB lazy DFA
cache.

For comparisons across captures, check the budget recorded in each manifest.
Changing it can change an engine's route and measured time even when the
engine itself is unchanged.

## Harness protocol

Use `pass-v1` for language lifecycle matching, everyday Trino operations
and specialized patterns. Check that the recorded contracts agree before
comparing runs. Per-call input rotation has a different harness cost.

1. Prepare a flat array of eight inputs in workload order using each
   engine's own representation. Read loop-invariant state before the loop.
2. Run one pass per JMH invocation or Google Benchmark iteration. Load
   one input, call the operation and consume its result immediately with
   a compiler blackhole or `benchmark::DoNotOptimize`. Keep engine selection
   outside the loop. Avoid per-input list traversal and index arithmetic.
3. Keep one out-of-line call per input. Use `@CompilerControl(DONT_INLINE)`
   on JVM operations and no cross-boundary link-time optimization for
   native calls. Inline harness helpers inside the operation. Reload engine
   state within the call so work cannot move across inputs.
4. Report time per input. JMH uses `@OperationsPerInvocation` and the native
   collector divides by `inputs_per_iteration`. Compile-only measures one
   compile per operation. Single use compiles once for each input.

Include the JDK matcher reset, Joni's Slice array, offset and length reads
and matcher construction, and all requested result construction. Include
the Rust C interface call with no unwinding or UTF-8 recheck. Validate
text inputs during loading.

Check overhead with the harness's null engine, which returns input byte
length through the same call boundary. The lifecycle collector measures
`engine=null` and the native controls on one case for the three reused
operations. Everyday and specialized JMH classes expose `nullEngine`.
Keep native controls in their own translation unit so adding a control
does not change the crate shim's code layout. Keep overhead separate from
ranked comparisons.

Bulk, TPC-H LIKE, single-input LIKE and uap-core time a workload, column,
fixed input, parse pass or parser build. Check the loop and denominator
on both sides separately for these harnesses.

## Java benchmarks

Use the [benchmark setup](../testing.md#benchmark-setup) to compile, set
`benchmark_classpath` and list methods locally without running timings.
Choose the smallest diagnostic that exercises the path, alongside the
public benchmark.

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
| `BenchmarkTrinoScanPlan`, `BenchmarkTrinoScanProfiles`, `BenchmarkTrinoScanKernelDispatch` | [Plan integration, execution order and bound handles](SCAN_PLAN.md#benchmarks) |
| `BenchmarkRe2ScanPlan`, `BenchmarkJavaScanPlan`, `BenchmarkRustScanPlan` | [Language-specific anchors, Unicode semantics and generated plans](SCAN_PLAN.md#re2-patterns) |
| `BenchmarkClickBenchRegexp` | [URL capture, replacement and scaling](CLICKBENCH_REGEXP.md) |
| `BenchmarkExpressionPlans` | Direct expression plans and general controls |
| `BenchmarkEverydayTrinoRegexp`, `BenchmarkTrinoRegexp` | Changing inputs and fixed-haystack controls |
| `BenchmarkSpecializedTrinoRegexp`, `BenchmarkSpecializedRe2`, `BenchmarkSpecializedJavaRegexp`, `BenchmarkSpecializedRustRegexp` | [Regular, interpreted and constant-bound generated patterns](WORKLOAD_ORGANIZATION.md#compiled-patterns) |
| `BenchmarkTrinoRows`, `BenchmarkTrinoLikeRows` | [Per-row gates](#normative-trino-rows) |
| `BenchmarkUapCoreRe2`, `BenchmarkUapCoreJavaRegexp`, `BenchmarkUapCoreRustRegexp` | [Application comparisons](WORKLOAD_ORGANIZATION.md#applications) |
| `BenchmarkUapCoreTrinoRegexp` | Filtered and first-match loops against Joni |
| `BenchmarkUapCore` | [Internal atom and parse diagnostics](WORKLOAD_ORGANIZATION.md#adversarial-workloads-and-internal-diagnostics) |

Classes using `Re2BenchmarkRunner` accept positional arguments in this
order — filter, forks, warmup iterations, measurement iterations, iteration
time in milliseconds.

## Native RE2 baseline

[build.sh](../../tools/re2-benchmark/build.sh) builds the native runners
named by `RE2_BENCHMARK_TARGETS`. Verify the pins for
[RE2 and Abseil](../../tools/re2-golden/fetch-dependencies.sh) and
[Google Benchmark](../../tools/re2-benchmark/fetch-dependencies.sh).
Use the manifest's pattern and input bytes. Keep native RE2 unmodified.
A direct C++ measurement excludes Java-to-native integration.

## Trino comparators

Compare `BenchmarkEverydayTrinoRegexp` with pinned Joni on the same changing
Slices, offsets, patterns, arguments and expected outputs. For extraction,
split and callbacks, `JoniSliceOperations` keeps Trino's operation loops
but uses Slice lists for results and callback captures. Verify it against
the SQL functions separately. Keep the checksummed
[Joni applicability ledger](../../tools/re2-benchmark/manifests/rebar-joni-applicability.tsv)
with bulk workloads.

## Normative Trino rows

For paths called once per row, separate fixed call cost from cost per byte.
Use the [row workloads](../../tools/re2-benchmark/trino-rows/README.md)
with their 4,096 real rows per workload, natural lengths, repeats, fixed
shuffle and recorded hit rates. Follow the grid and pair selection rules.
Report ns/row, absolute ns/row difference and ns/byte.

| Regulator | Same-cell control | Coverage |
|---|---|---|
| `BenchmarkTrinoRows` | `BenchmarkTrinoRowsJoni` | Literals, ordered pairs and `.*literal.*` |
| `BenchmarkTrinoLikeRows` | `BenchmarkTrinoLikeRowsTrino` | Interpreted and generated `%literal%` and `%a%b%` with no escape character |

`BenchmarkTrinoLikeRows` rejects literals containing `_`, `%` or `\`.
Bind each pattern as a constant. Follow the [normative gate](../MAINTAINING_REGULATOR.md#normative-trino-rows-gate)
for A/A noise, grid aggregation, long GH Archive rows and edge controls.

## AWS execution

Use the [operator guide](../../tools/re2-benchmark/aws/README.md) to plan
the affected cases and protected controls. All performance decisions,
including screening, profiling and generated-code conclusions, require the
pinned R8i and R9g hosts. Limit local work to builds and correctness checks.

Check the candidate, environment and comparator identities, workload hashes,
CPU affinity and steal time. Keep sibling hardware threads free of competing
work. Pair each comparison in the same measured group on the same host.
Check [cleanup](../../tools/re2-benchmark/aws/REFERENCE.md#recovering-uploads-during-cleanup)
and finish the campaign before tearing down its control host.

## Profiling

After reproducing a stable gap, profile separately on the target host.
For example, with hsdis installed, pass the diagnostic options to the JMH
fork and check which DFA entry actually compiled.

```bash
java --add-modules jdk.incubator.vector -cp "$benchmark_classpath" \
  org.openjdk.jmh.Main 'BenchmarkRe2Search.searchEasy0DfaBoolean$' -f 1 \
  -jvmArgsAppend '--add-modules=jdk.incubator.vector -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:CompileCommand=print,io.airlift.regulator.Dfa::search*'
```

The selected input may take another route, or C2 may inline the method.
Inspect the compiled caller in that case. Use JFR, async-profiler, Linux
`perf`, C2 ideal graphs or native disassembly to account for remaining cycles.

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

## Measurement protocol

### Java

Use the [baseline dispatch protocol](../../tools/re2-benchmark/baseline/SHARD_DISPATCH.md#jmh-protocol)
for process sets, Joni forks, allocation and equivalence checks. With
`-f 0` install JMH's generated compiler commands before the host JVM starts
to preserve method inlining controls, stub exclusion and compiler blackholes.
Functional smoke is insufficient for a timing claim.

Use the [language collector's protocol](../../tools/re2-benchmark/language/README.md#target-host-measurement-and-saved-data)
for language suites. Record process boundaries, warmup, iterations, heap,
suite order and allocation settings. Shorter runs need the same qualification
gates.

### Native

Keep the manifest, checksums and thread count fixed. Record Google Benchmark
JSON and release compiler flags. Use the frozen duration and repetition
count for the route. Language collection uses five native repetitions.
Follow [pass-v1](#harness-protocol) where it applies.

### Statistics

Use the [published estimator](HOW_WE_MEASURE.md#timing-and-uncertainty).
The [analysis instructions](../../benchmark-report/analysis/README.md)
give the replay command and process grouping rules. Preserve the estimator
recorded in each capture. Never present an old aggregate as a new
measurement.

In a campaign of work units, the unit replica takes the host's place: processes
nest within a measured group of a unit attempt, and a row's independent samples
are the replicas of the one unit that owns it, no two sharing an instance.
Different units may share a host. The
[reduction rules](../../tools/re2-benchmark/baseline/REPORTING.md#inputs)
define ownership and pairing.

Show observed host and process ranges separately from intervals around a
mean. Coefficients of variation describe execution variability. Never count
iterations as independent hosts. A native control can identify shared changes,
but algorithms can respond differently to the same hardware. Native brackets
measure the machine at a different time from Java.

Check the following signs of a measurement or implementation problem.

- either implementation appears more than five times faster
- an expected constant-time path scales with input
- an expected linear path appears constant
- the ratio changes materially with input size
- coefficient of variation exceeds 5% (a review threshold)
- allocation appears in an allocation-free contract

### Report significance

Apply the [report tiers](HOW_WE_MEASURE.md#significance-tiers) to individual
comparisons. Avoid declaring a winner when the uncertainty spans parity.

### Host check

For the baseline, inspect `host-checks.tsv`. A consistently slow host can
agree with itself, so compare it with the other two primary replicas of each
row that passed on all three. The reducer uses signed log deviations from
the row median so positive means slower even for throughput.

With at least 20 qualifying rows, flag a host above 2% median slowdown or
3% median absolute deviation. These thresholds allow for variation in small
samples. Flag CPU steal above 1% regardless of row count. See the
[reducer constants](../../tools/re2-benchmark/baseline/aggregate_results.py)
for calibration and the [reduction rules](../../tools/re2-benchmark/baseline/REPORTING.md#host-check)
for weighting and exclusions.

Keep flagged evidence but exclude it from aggregates. Confirm affected
primary units on a fourth instance. A passing confirmation can replace one
flagged host. A row with fewer than three usable hosts remains unresolved.

## Publication boundary

Follow [what we publish](HOW_WE_MEASURE.md#what-we-publish). Keep diagnostics
and the complete capture private. After a reviewed hide-list change,
[regenerate the publication](../../benchmark-report/README.md) from that
capture and update the README.
