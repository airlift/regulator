# Benchmark workload organization

Classify workloads by the work they measure before looking at the results.
See [How we measure](HOW_WE_MEASURE.md) for the reader's view, including
[summary weights](HOW_WE_MEASURE.md#how-to-read-the-readme) and
[publication rules](HOW_WE_MEASURE.md#what-we-publish).

Keep the case ID, operation, source and comparator stable. Record the
population in the manifest. The report's
[`workloadSection`](../../benchmark-report/src/language-report.tsx) can group
a case differently for display and summaries without changing its recorded
population. Cover such exceptions in the
[report tests](../../benchmark-report/scripts/test-language-report.mjs).

The [language collector](../../tools/re2-benchmark/language/README.md)
supplies `ordinary-scalar`, `bulk-text`, `compilation` and
`diagnostics-and-stress`.
The [baseline manifest](../../tools/re2-benchmark/baseline/generate-manifest.py)
adds `trino-operations`, `like`, `specialized-patterns` and `applications`.
Both collections include compile-only rows where applicable.

Never combine the populations into one overall score.
Compute the geometric mean in log space to avoid overflow and underflow.

## Application-shaped scalar operations

An application-shaped workload compiles one pattern and applies it to a frozen
rotation of independent Slice values. It must not repeatedly benchmark one
unchanging haystack. Record the following for each workload.

- a stable identifier and workload family
- the source and license or an explicit `designed-control` origin
- exact pattern and input bytes
- input byte-length distribution and nonzero-Slice-offset coverage
- observed no-match, one-match, and repeated-match counts
- ASCII, Latin-1, or multi-byte UTF-8 content
- the operations and engines with equivalent semantics
- a checksum over inputs and normalized operation results

Input sizes, match rates and pattern mix are design choices. They do not
estimate how often these workloads occur in production. Check the
[language mappings](LANGUAGE_COMPARISON_PLAN.md) before reusing a case.
For Trino-specific operations, compare with Joni. When adapting a Trino
benchmark, record its source case and Trino commit. Give a reason for
excluding any incompatible operation.

The `googlebotLine` inputs are from the Apache log sample in elastic/examples.
Keep the [source and license notice](../../src/test/resources/io/airlift/regulator/THIRD-PARTY-NOTICES.md)
with the workload.

## LIKE

Use the same Trino `LikeMatcher` optimization setting for single use and
reuse. Keep the DFA-enabled and disabled variants together for eligible
patterns. Check the scenario lists in `generate-manifest.py`, the
[publication filter](../../benchmark-report/scripts/publication_data.py) and
the renderer's `likeDfaVariant` together when changing eligibility.

## Compiled patterns

For each `specialized-patterns` case, run one pattern per JVM. Measure
the public call on the interpreter and bind the generated pattern as a
[constant at the call site](SCAN_PLAN.md#benchmarks). For regexes, also
measure the regular engine with scan plans disabled. Run the comparator
in a separate process on the same host.

The regex languages share the Trino workloads. Match the work each API
performs when choosing the comparator call.

- RE2's `replace` and `extract` are `replaceAll` and `extract` with the
  rewrite `\N` of the workload's group, and its `extractAll` collects the group
  of every match from one reused matcher. Native RE2 times `GlobalReplace`,
  `Extract`, and a `Match` loop. `GlobalReplace` rewrites its string in place,
  so native RE2 copies every source before the call, even one that does not
  match. Regulator returns such a source unchanged. Native RE2 records no
  allocation.
- Regulator's Java API has no replacement call, so its `clickbenchHost` row is
  an `extract` of the host the replacement keeps. Every Java operation reuses
  one matcher, and JDK `Pattern` reuses one `Matcher` over the sources decoded
  to strings before timing. Regulator's values are views of the source, while
  the JDK's are new strings, so the JDK rows' recorded allocation includes
  those copies.
- Rust runs the same matcher operations as Java. The `regex` crate times
  `captures_read` and `get` for `extract`, and a `captures_read_at` loop with
  reused locations for `extractAll`. It records no allocation.

The case prefixes are `rust-specialized/`, `re2-specialized/`,
`java-specialized/`, `trino-specialized/` and `trino-like-specialized/`.
Append the workload name for the interpreter, then `/generated` for generated
bytecode or `/regular-engine` for the regex control.

### Adding a workload

1. Add the inputs and benchmark methods. Register the case prefix and
   comparator in
   [`specialized-patterns.tsv`](../../tools/re2-benchmark/baseline/specialized-patterns.tsv).
2. For a new comparator, map it to its language in `COMPARATOR_LANGUAGES` in
   [`baseline_data.py`](../../benchmark-report/scripts/baseline_data.py).
   Add the benchmark class, suite in `generate-manifest.py` and shards in
   `shards.tsv` and `shard-dispatch.tsv` under
   [`baseline/`](../../tools/re2-benchmark/baseline/).
3. For a new comparator, also register it in `row_protocol.py` under
   `COMPARATOR_SYSTEMS` and, as appropriate, `NATIVE_SYSTEMS` or
   `FORKED_SYSTEMS`. Extend the `specialized-patterns` handler in
   `run-shard.sh` if needed. For a native comparator, extend
   `SpecializedPatternNativeInputs` and the native runner.
4. From the baseline directory, run
   `python3 generate-manifest.py --output rows.tsv` to write the manifest
   and its `rows.sha256` checksum. Update
   the expected row and shard counts in `validate-manifest.py` and the
   `--expected-manifest-rows` default in `aggregate_results.py`. Generate
   protocols and work units when freezing the candidate.

## Applications

Use the [pinned uap-core rules and tests](../../src/test/resources/io/airlift/regulator/uap-core/README.md)
for browsers and operating systems. Build each parser from its rules. Parse
the browser tests with both parsers and the OS tests with the OS parser.
The first matching rule fills the result fields through its replacements.
If no rule matches, the result is `Other`.

Run both rule sets. The rules labeled “as written” spell out `\d`, `\w`,
`\D` and `\W` as ASCII classes, with bare ranges for `\d` and `\w` inside a
class. The simplified rules also replace long bounded repeats with unbounded
ones. Both keep `\s` and `\b` as written. Check Regulator's output against
the expected fields and each comparator's output against Regulator's before
timing. See the [application contract](METHODOLOGY.md#comparison-contracts).

In the `applications` population, `uap-core/<rule-set>/<operation>` identifies
the filtered collection. The Java and Trino `/loop` controls try each rule's
capture search in order. Compare them with the same comparator measurement
as the filtered collection.
Keep the comparator pins in `comparators.tsv`, including the separate
`rust-regex-filtered` pin. `UAP_CORE_SUITES` in `generate-manifest.py` lists
the suites. The `uap-core` handler in `run-shard.sh` runs the `re2-uap-core`,
`rust-uap-core`, `java-uap-core` and `trino-uap-core` shards.

## Bulk text search

Keep Rebar definitions and expected results pinned. Check that the taxonomy
classifies every curated and extended workload exactly once and that the
[Joni applicability ledger](../../tools/re2-benchmark/manifests/rebar-joni-applicability.tsv)
covers the same workload and model pairs. The
[inventory builder](../../tools/re2-benchmark/language/rebar_inventory.py)
records the checksums.

The [literal-probe collector](../../tools/re2-benchmark/language/literal_probe.py)
uses a separate manifest to compare uniform and corpus-specific byte
frequencies. The published datasets contain no `literal-probe` rows.

## Adversarial workloads and internal diagnostics

Keep user-facing pathological inputs in the stress results. Give internal
route probes, scaling sweeps, compiler experiments and memory or concurrency
checks a separate inventory, budget and archive. Run them only for a specific
investigation or qualification failure.

`BenchmarkUapCore` runs the uap-core sections of the
[applications](#applications) through the steps of Regulator's `FilteredRe2`
and `Re2Set`, the atom search, the candidate rules, and the full parse, over
the same user agents and a synthetic corpus of atom fragments. It compares no
outside library, so keep it in the diagnostic inventory.

## Evidence gate

Before an AWS campaign, follow the
[language verification gate](LANGUAGE_COMPARISON_PLAN.md#verification-gate)
and complete these checks.

1. validate taxonomy exhaustiveness and manifest checksums
2. run every workload and operation as a correctness test
3. compare every Regulator/Joni result through the pinned Trino implementation
4. compare the separate common RE2 engine intersections with pinned native behavior
5. verify changing input identity, result consumption, and tier-4 compilation
6. calibrate the bounded protocol on one representative from every distinct
   JIT or engine family

AWS remains the only performance authority. Local execution may compile and
verify semantics, manifests, row discovery, and report logic, but local timing
is not retained or used for decisions.
