# Pinned Trino/Joni comparator

This comparator measures Regulator against Airlift Joni through equivalent
Trino-shaped operations, and against Trino's LIKE functions on the normative
LIKE rows described below. In the Joni comparison, both implementations
consume the exact workload and input `Slice` produced by the matching Regulator
benchmark's input class.

The library-output comparisons use `JoniSliceOperations` for `extractAll`,
`split`, and callback replacement. This adapter follows the pinned Trino search
loops, but returns lists of Slice views and passes an immutable list of captures
to callbacks. It does not construct SQL Blocks. The remaining scalar and Slice
operations call the pinned Trino functions directly. Report these measurements
as Joni with a Slice adapter, not full Trino SQL execution.

Before timing, the verifier compares complete output bytes, list structure, and
callback traces against the real Trino SQL functions. The baseline collector
records `trino_output_contract=joni-slice-output-v1`; old Block-based timings
retain their original contract and cannot qualify the new comparison.

Regulator owns the comparator's benchmark and verification sources.
`prepare.sh` extracts Trino commit `c7503d170344c4e266f03fdb39e53c82aa7e3594`
from a Git archive into `target/`, builds it in isolation, and compiles the
comparator against Trino's Joni operation classes. It neither modifies nor
builds from a developer's Trino checkout.

The [Trino LIKE golden generator](../../trino-like-golden/README.md) reads the
same `pins.env`. After changing the Trino commit, run its `--check`.

The preparation fails unless Trino has the expected source tree and resolves
Airlift Joni `2.1.5.3` with SHA-256
`521c1bcc51d5b1de83dcdf285f48c01afd5dbb434b34fdc61442e63b67562efe`.
It emits `target/trino-joni-comparator/provenance.properties` with the exact
source and artifact identities.

The runtime classpath excludes Trino's historical RE2J dependency. Verification
fails if that dependency or an unexpected benchmark method enters the
comparator.

Prepare and verify with:

```bash
tools/re2-benchmark/trino-joni/prepare.sh
tools/re2-benchmark/trino-joni/verify.sh
```

With `TRINO_COMPARATOR_IDENTITY_ONLY=true`, both stop verifying after the
harness's identity and provenance checks, before any semantic verifier runs.
The engine build uses this when it builds the harness. A baseline unit uses it
to check its prebuilt harness, failing on a mismatch, and then runs the full
verification once. The engine build points the harness's classpath at its
packaged Regulator classes and dependencies instead of the builder's
`target/` and Maven repository, so a measuring host runs it without building
Regulator.

`TRINO_COMPARATOR_TRINO_GIT_SOURCE` may point to a local Trino Git repository
to avoid downloading objects. The source repository is read only; the pinned
commit is archived and extracted beneath Regulator's `target/` directory.

`BenchmarkEverydayTrinoJoni`, the application-shaped comparator, checks 14
patterns against eight short or medium Slice values apiece, in order, including
nonzero Slice offsets. As in every
[pass-v1](../../../docs/benchmarks/METHODOLOGY.md#harness-protocol) harness,
each input is one compiled call that the JIT may not inline into the pass, in
this comparator and its specialized twin alike. Three cases are translated from
the pinned Trino `BenchmarkRegexpFunctions`; its two synthetic single-character
dot-star probes remain diagnostic-only and are recorded in the translation
ledger. The `googlebotLine` workload takes its inputs from the elastic/examples
Apache log sample. Every other origin is recorded as a designed control. The
baseline's `trino-operations` shard runs it from
[`run-shard.sh`](../baseline/run-shard.sh).

`BenchmarkSpecializedTrinoJoni` is the Joni twin of
`BenchmarkSpecializedTrinoRegexp`, the specialized-pattern workloads described
in [`SCAN_PLAN.md`](../../../docs/benchmarks/SCAN_PLAN.md). Each
workload has one operation: a template replacement, a group extract, or a group
extract-all, which uses the Slice adapter's group form of pinned Trino's
`regexp_extract_all` loop. Before timing, `SpecializedTrinoJoniVerifier`
checks that Regulator's default compile, its regular engine, and its generated
bytecode each return Joni's result for every input, and checks a frozen SHA-256
over the inputs and results. It has no runner script: the baseline's
`trino-specialized-patterns-a` and `trino-specialized-patterns-b` shards run it
from [`run-shard.sh`](../baseline/run-shard.sh), one JMH launch per workload.

`BenchmarkUapCoreTrinoJoni` is the Joni comparator of
`BenchmarkUapCoreTrinoRegexp`, the uap-core application rows: the same
`ruleSet` parameter and the methods `browserParse`, `osParse`, `osParseUa`,
`browserBuild`, and `osBuild`. `UapCoreTrinoJoniParser` runs a section's rules
as a Joni first-match loop. Each rule is compiled as pinned Trino compiles a
regexp. The rules are tried in rule order, each with a new matcher and an
unanchored search, as `regexp_extract` runs one, and the first that matches
wins. Its captures fill the result fields in storage every parse reuses,
Regulator's `TestingUapCoreResult`, as the Regulator rows fill theirs. Joni has
no prefilter. The rules and texts come from Regulator's uap-core test helpers,
as the Regulator rows read them. Before timing, `UapCoreTrinoJoniVerifier`
checks that, for every rule set and parse operation, Joni parses every text as
every Regulator system of `BenchmarkUapCoreTrinoRegexp` does, that each timed
pass returns the fold of those parses, and that each built parser parses its
section's texts as Regulator does. It has no runner script: the baseline's
`trino-uap-core` shard runs it from [`run-shard.sh`](../baseline/run-shard.sh),
one JMH launch per row. To run it by hand after `verify.sh`:

```bash
java --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
    -cp "$(cat target/trino-joni-comparator/classpath.txt)" \
    org.openjdk.jmh.Main '^io\.trino\.operator\.scalar\.BenchmarkUapCoreTrinoJoni\..*$'
```

`BenchmarkTrinoRowsJoni` is the Joni twin of the
[normative Trino rows](../trino-rows/README.md) benchmark. It reads the same
manifests and has the same methods and `workload`, `literal`, and
`corpusDirectory` parameters, so each cell compares one to one with
`BenchmarkTrinoRows`. Its setup checks the sampled rows and each cell's hit rows
and matches with Joni, as Regulator's setup does with Regulator. Before timing,
the verifier compares each method's Regulator and Joni result, and checks the
Slice adapter against Trino's functions, on every sampled row of every cell. It
checks the OpenSubtitles workloads from test resources, and the fetched
workloads too when `TRINO_COMPARATOR_ROWS_CORPUS_DIRECTORY` names a corpus
directory provisioned by `trino_rows.py fetch`. `run-rows.sh` runs every
method and passes its remaining arguments to JMH, so `-e` excludes methods:

```bash
TRINO_COMPARATOR_ROWS_CORPUS_DIRECTORY=/path/to/trino-row-corpus \
    tools/re2-benchmark/trino-joni/verify.sh
tools/re2-benchmark/trino-joni/run-rows.sh \
    target/trino-joni-comparator/rows-results.json \
    -e 'BenchmarkTrinoRowsJoni\.(extract|split)$' \
    -p workload=english -p literal=mid-none
```

`BenchmarkTrinoLikeRowsTrino` is the Trino LIKE twin of
`BenchmarkTrinoLikeRows`, which matches the same rows with the LIKE pattern
`%literal%`, or `%a%b%` for an ordered pair. It has the same parameters and one
`matches` method, which calls Trino's `$like` function once per row, reading
the pattern from the benchmark state where `BenchmarkTrinoLikeRows` binds it as
a constant; C2 folds none of the pattern's fields from a constant receiver, so
the binding does not change Trino's compiled code. Trino's `$like_pattern`
function compiles the same pattern bytes without an escape character; the setup
of both benchmarks rejects a literal containing `_`, `%`, or `\`. The twin's
setup checks each cell's hit rows with Trino's LIKE. Before timing, the
verifier checks Regulator's interpreted `matches`, its generated
`matchesGenerated`, and the timed Trino LIKE against the LIKE authority,
Trino's `LikeMatcher` with optimization disabled, on every sampled row of every
cell, over the same workloads as the Joni rows verifier. `run-like-rows.sh`
runs it and passes its remaining arguments to JMH:

```bash
tools/re2-benchmark/trino-joni/run-like-rows.sh \
    target/trino-joni-comparator/like-rows-results.json \
    -p workload=english -p literal=mid-none
```
