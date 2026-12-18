# Maintaining Regulator

Match the validation effort to the change. A documentation edit needs different
checks from a parser repair, a Unicode update, or a change to a DFA loop where
one extra instruction can affect performance.

## Release and measurement policy

Breaking public API changes wait for a major version, as
[Implementation Standards](../AGENTS.md#implementation-standards) describes.

The [benchmark report](https://airlift.github.io/regulator/benchmarks/)
records the latest published campaign: its measured coverage, findings, and
remaining limitations. Any production repair belongs to a version after the
measured one and to a separately identified measurement campaign. Record
collector revisions separately from the library artifact and tagged
production source.

Do not start speculative optimization work. A new optimization requires either
a material gap in the latest published release campaign or representative
production evidence.

An optimization that meets the bar below adds an entry to the
[optimization catalog](reference/OPTIMIZATION_CATALOG.md) in the same change:
a `###` section in the category that fits it, giving its Origin, Where,
Applies when, and What it does. Search for prior art before writing the
Origin, and credit any earlier source with the labels the catalog defines. An
entry cites the [registry](reference/OPTIMIZATION_REGISTRY.md) IDs of the RE2
mechanisms it ports or changes, adding a registry entry when a mechanism has
none. An RE2 mechanism used as ported is listed under
[RE2 optimizations used as ported](reference/OPTIMIZATION_CATALOG.md#re2-optimizations-used-as-ported)
with where it lives, which leaves its trigger to the registry. A change that
alters or removes an optimization updates or deletes its entry.

An entry needs all three of these:

- It is a mechanism: it skips work, does work in bulk, or swaps in a cheaper
  method.
- It has a measured win on a family of benchmark rows, cited in the entry.
- Someone building another regex engine would want to know about it.

Lean toward an entry when another engine's author would recognize the
technique as theirs, so the catalog credits it rather than appearing to claim
it; a small borrowed detail does not count. A gate, guard, or fallback is a
clause of the Applies when of the entry it serves, and a variant of an idea
joins that idea's entry, keeping its credit in the Origin. What the JVM
provides, such as the choice of vector width, gets a sentence in its section's
introduction. Defaults, budgets, limits, safety bounds, and other
configuration go in the [API guide](reference/REGULATOR_API.md). A minor
technique that misses the bar gets no entry.

A change that adds, removes, or reorders a route, or changes when one is
chosen, what bounds it, or what runs when it declines, updates the
[engine map](reference/ENGINE_MAP.md) in the same change.

## Protected areas

Treat these as performance-sensitive unless analysis proves otherwise:

- DFA transition, state-cache, and start-state loops
- NFA, OnePass, and BitState execution loops
- candidate-byte and literal scanners
- engine selection and capture-boundary recovery
- Slice range and UTF-8 decoding paths used by matching
- generated Trino, RE2, Java, and Rust pattern classes, their search driver,
  the operation entries they declare, the scan helper copies they call, the
  code that emits them, and the `TrinoRegexp` and `CompiledPattern` calls that
  the generated pattern classes override or call
- generated Trino LIKE pattern classes, the helper copies they call, and the
  code that emits them

Comments in these paths explain where performance depends on generated code.
Do not extract helpers, introduce polymorphism, reorder loads, add logging, or
make naming-only edits inside a protected loop without inspecting generated
code and running the relevant benchmarks.

When changing a helper marked "Copied as", change the copy it names. When that
copy is in `ScanKernelSupport` or `VectorScanKernelSupport`, also run
`TestScanKernel`, `TestRe2ScanPlan`, `TestJavaScanPlan`, and
`TestRustScanPlan`; when it is in `TrinoLikeKernelSupport`, run
`TestTrinoLikeKernel` and `TestTrinoLikeCorpus`.
Code whose comment names `TrinoLikeKernelGenerator` has its copy in the emitter
rather than in Java source; change the emitter with it and run the same tests.

A generated pattern class is the pattern a caller binds, so a caller holding a
constant pattern can inline the class's public entries. Keep each entry within
HotSpot's 325-byte inline size, which `TestHotMethodSize` checks, and read
per-pattern state on an entry's hot path from class data, never from a field of
the hand-written base class or through a virtual call on an object read from
such a field: HotSpot folds final instance fields only of hidden classes,
records, and system classes, so such a load is not a constant and a call
through it dispatches. The decision record allows base fields only on cold
paths, such as the ordinary-engine handoff, and for the mutable
replacement-template cache.
`TestGeneratedPatternInlining` checks, for every language, that a constant
caller reaches the pattern's own search with no dispatch between them. C2
inlines the entry or, when its size heuristics decline a large entry, calls it
directly, so the test reads the entry's own compile in that case, and the
compile of each method of the class that C2 calls rather than inlines. It trusts
a call into shared hand-written code that C2 leaves out of line and does not
read its body; shared code that C2 inlines into a checked compile is still
checked for dispatch. Its probe covers RE2, Java, and Rust `find`, `count`, and
`matches`, every public Trino operation that the generated class declares, LIKE
`matches` for every plan, and a search of each regex language that hands off to
the ordinary engine.

## Parser frontends

`RegexpParser`, `TrinoRegexpParser`, `JavaRegexpParser`, and `RustRegexpParser`
each handle their language's grammar, state, and errors. Every parse gets a
private parser instance, so there is no shared mutable parser state to
synchronize.

The parsers share small, stateless utilities in `RegexpParserSupport` and
`Utf8` where all calling languages need the same behavior.
Keep these utilities free of dialect flags, callbacks, and per-token dispatch.
If one frontend needs different semantics, move that behavior back into the
frontend rather than obscuring the difference inside the shared helper.

When changing duplicated parser mechanics, assess all four frontends and run
their focused syntax and differential tests. Extract another shared helper only
when it has a clear language-neutral contract and makes each parser easier to
read; duplicated dialect logic is preferable to a parameterized parser core.

## Change classification

### T0: Mechanical

Examples: documentation, comments, test names, cold variable names, and dead
code outside execution paths.

Required:

- focused tests for changed code
- `git diff --check`
- no benchmark unless the change reaches generated code or dispatch

### T1: Semantic but cold

Examples: parser validation, error messages, options, public API behavior,
Unicode generation, and compiler logic outside hot loops.

Required:

- focused unit and differential tests
- complete RE2 test suite
- allocation or compile benchmarks when the change plausibly affects them

### T2: Routing or representation

Examples: engine selection, expression plans, capture workspace ownership,
DFA budgets, and scanner eligibility.

Required:

- a deterministic route or representation test
- affected semantic and allocation tests
- the exact affected benchmark and important protected controls
- focused before/after AWS measurements on R9g and R8i

### T3: Protected execution loop

Examples: DFA transitions, NFA queue processing, OnePass actions, BitState
jobs, and vector/SWAR scanning loops.

Required:

- upstream-grounded correctness tests
- direct-engine and public-path benchmarks
- scaling and dense/sparse controls
- generated-code inspection when the mechanism depends on JIT shape
- AWS confirmation on R9g and R8i

## Correctness gate

Every behavior change must identify its authority:

- pinned upstream RE2 for RE2 syntax and matching
- the current JDK release's code for the supported Java frontend, applied to
  the pinned Unicode database, apart from the
  [differences from the JDK](integrations/UNICODE.md#differences-from-the-jdk)
  and the exceptions
  [Java Regular-Subset Frontend](../REGULATOR_DECISIONS.md#java-regular-subset-frontend)
  records
- Trino's Joni fork and Trino function tests for `TrinoRegexp`
- Trino LIKE semantics on valid UTF-8, and the malformed-input rule in
  `REGULATOR_DECISIONS.md`, for `TrinoLikePattern`, through the corpus checked
  by [`tools/trino-like-golden`](../tools/trino-like-golden/README.md)
- the pinned Rust `regex` crate for `RustRegexp`, through the fixtures
  generated by [`tools/rust-regex-golden`](../tools/rust-regex-golden/README.md),
  subject to the documented Unicode version and resource limits

[Language Authorities](../REGULATOR_DECISIONS.md#language-authorities) states
how strictly each authority binds.

For a Trino call on whether a fork behavior is a bug or Trino's intent, start
with the fork's history:
[airlift/joni 2.1.5.3](https://github.com/airlift/joni/commits/2.1.5.3) and
[airlift/jcodings 1.0.12.1](https://github.com/airlift/jcodings/commits/1.0.12.1).
Each is JRuby's upstream code plus a few Trino commits: packaging under
`io.airlift`, Java syntax and properties Trino kept from the Java regular
expressions it used before Joni, such as `\pL` without braces, named captures,
and Java's blocks and character properties, and two upstream word-boundary
fixes picked onto the fork. A behavior one of those Trino commits introduced is
Trino's intent. Any other behavior came from upstream, so whether modern Joni
and Oniguruma changed it, and why, informs the call.

Before changing behavior, add a failing deterministic test based on the
appropriate authority. Exercise the public or engine path that failed, not just
a helper. For an optimization, verify route selection or data representation
directly rather than asserting a timing threshold. Build and test commands are
in [testing.md](testing.md).

## Performance gate

Use focused measurements during development:

1. pin the exact source revision used as the control
2. measure the exact benchmark the change is intended to affect
3. isolate and explain the intended mechanism
4. include important unaffected and fallback paths as protected controls
5. check allocation and retained memory where relevant
6. inspect scaling, not only one input size
7. confirm a retained T2 or T3 change on R9g and R8i

A 2% change calls for investigation, not automatic acceptance or rejection.
Weigh these together for every material difference:

- baseline time, candidate time, ratio or percentage, and absolute delta
- normalized delta per byte, match, capture, state, or other scaling unit
- fixed overhead separately from a change in scaling slope
- the complete public operation, even when an isolated kernel improves
- instruction count, dependent loads, allocation, code size, and the selected
  algorithm or representation
- architecture differences and whether a microbenchmark's branch distribution
  represents changing production inputs
- the complexity and future maintenance cost of the candidate

Explain a regression even when its absolute cost is small. Identify the extra
instructions, loads, allocations, or work. A small fixed cost may be worth a
larger general win, simpler branch-free code, or better integration. A small
percentage can also hide an important per-byte or per-match cost, so check how
the difference grows with input size.

Do not use an aggregate win to excuse a regression that grows with the workload.
Record each accepted trade-off in a protected path in
[`REGULATOR_DECISIONS.md`](../REGULATOR_DECISIONS.md), keeping the evidence its
introduction asks for: one representative measurement, one line per rejected
alternative, the source of the idea, and every known case where Regulator loses.

[`benchmarks/METHODOLOGY.md`](benchmarks/METHODOLOGY.md) defines the measurement
protocol. Broad routing, representation, or execution-loop changes require the
affected qualification shards or complete qualification matrix in addition to
focused measurements. Do not commit exploratory outputs. A preliminary report
is an explicitly labeled publication snapshot, not an exploratory campaign log.

### Normative Trino rows gate

Judge a change to a path Trino calls once per row, such as a literal scan, on
the [normative Trino rows](benchmarks/METHODOLOGY.md#normative-trino-rows),
with Joni measured on the same rows. Start each host with an A/A run of the
base against itself. A difference is real only when every candidate fork falls
outside the base fork range and the ratio exceeds that host's A/A spread.

Two rules are hard on each host the change's
[classification](#change-classification) requires:

1. each workload's geomean over its grid literals and functions is no worse
   than base beyond noise
2. no cell turns from a win against Joni into a loss

List every cell that loses to base beyond noise in the change's
description, with its absolute ns/row, and weigh it against the wins; the
reviewer decides. GH Archive's long rows are a normative workload, not an edge
control. Hand-picked query literals, ordered pairs, and dot-star cells are each
reported as their own flagged group and never enter a workload's grid geomean;
each group may be summarized by its own geomean.

Judge a change to a LIKE path Trino calls once per row, such as the contains
search, the same way on the
[normative Trino LIKE rows](benchmarks/METHODOLOGY.md#normative-trino-rows),
with Trino's LIKE measured on the same rows in place of Joni. Both Regulator
methods, interpreted `matches` and generated `matchesGenerated`, are held to
the two rules separately: each has its own workload geomeans over the grid
literals, and neither may turn a cell from a win against Trino's LIKE into a
loss.

The edge controls of a regexp change are `BenchmarkTrinoRegexp`'s
`literalSparse` cases, which search long inputs, and
`BenchmarkEverydayTrinoRegexp`'s `trinoLiteral`. The edge controls of a LIKE
change are `BenchmarkTrinoLike`'s `CONTAINS_ABSENT`, `CONTAINS_LATE`,
`ORDERED_LATE`, and `WILDCARD_CHAIN` scenarios and `BenchmarkTrinoLikeTpch`'s
`Q13_ORDER_COMMENT`, each judged separately for interpreted and generated
execution. Judge them the same way, outside the geomean. An edge loss that grows
with input size fails the gate. Record any accepted edge loss, with its cause,
in `REGULATOR_DECISIONS.md`. An edge win never offsets a normative loss.

## Validating a performance change

Use this sequence for a focused repair or optimization. Full release collection
is a separate decision, not the default development loop.

1. Record the baseline and candidate revisions, the
   public operation, pattern/options, input distribution, and expected result.
   Trace the public entry point through planning, matching, capture recovery,
   and output construction. Identify other languages and APIs sharing the
   changed path, including fallback and nonzero Slice-offset cases.
2. Include the exact motivating case, representative
   affected workloads, and unchanged controls. Cover both memory modes on
   both R8i and R9g for routing or hot-loop changes. Set a round limit and
   machine-hour budget before execution. Use the cost guidance in the
   [AWS guide](../tools/re2-benchmark/aws/README.md#machine-hours-and-cost).
3. Add the deterministic path or behavior test and
   run the checks required by the change classification above. If changing
   collection tools, also run the offline gate in [testing.md](testing.md).
   Prepare pinned comparators and verify equivalent requested work before
   collecting either side's timings.
4. Name each measured source revision as a candidate commit; the campaign
   [freezes it from Git](../tools/re2-benchmark/aws/README.md#freeze-a-candidate),
   and [runs several candidates side by side](../tools/re2-benchmark/aws/README.md#run-a-campaign).
   Keep the campaign root and manifests outside `target`. Plan without
   `--execute`; inspect the work items, selected cases, unit estimates, host
   limits, and cost allowance before launching. The plan is complete only when
   every affected path and protected control has an identified measurement.
5. Qualify the affected cases with the normal campaign protocols, and run
   profiles separately from timings. A language fleet accepts a frozen
   `--selection` of case/language pairs. Baseline follow-ups use repeated
   `--shard` arguments and the same selection during validation and reduction.
   The [collector guide](../tools/re2-benchmark/language/README.md#aws-dispatch-and-recovery)
   documents both.
6. Compare absolute and normalized cost, ratios,
   allocation, scaling, and host variation using the performance gate above.
   List wins and losses separately for ordinary workloads and stress cases.
   Record accepted trade-offs in `REGULATOR_DECISIONS.md` as described in the
   [performance gate](#performance-gate). Retain raw evidence and verify cloud
   cleanup. Stop at the agreed decision or round limit.

For example, this plans two baseline shards on both platforms without
launching machines. Choose shards based on the changed path, not this example:

```bash
python3 tools/re2-benchmark/baseline/run-campaign.py smoke focused-change \
  --candidate change=<commit> --shard trino-operations --shard trino-like \
  --campaign-root /durable/path/focused-change
```

Execution runs inside the campaign's controller:
`run-campaign.py campaign <campaign> --execute` with the phase's candidate,
once the candidate's build phase is accepted, as the AWS guide describes.
Primary collection requires the accepted smoke and the same selection. Resume
an interrupted campaign with its original inputs; do not change source, heap,
or selection inside a resumed run.
A new code change starts a new candidate and invalidates its affected results.

## Final qualification

Run the complete publication campaign only after:

- source, API, tests, and documentation are frozen
- the full correctness matrix passes
- the worktree is clean
- comparator revisions and workload manifests are pinned
- no additional cleanup is planned

A campaign of the released JAR publishes final results. It needs the
release's manifest `tools/re2-benchmark/baseline/releases/<version>.json`: the
release's `source_commit`, its `src/main` tree as `engine_tree`, and the
published JAR's `jar_sha256`. Once the tag and the Maven Central artifact
exist, record it from them; the command refuses to replace a manifest:

```bash
python3 tools/re2-benchmark/language/released_artifact.py --root . --record <version>
```

Commit the manifest before freezing the collector revisions: workers load it
from the collector commit. The campaign's `--release-version <version>` option
reads that manifest. Then run the R9g and R8i publication campaign, using the
published artifact for public-API measurements and recording its checksum and
release tag. The public report is built by
`benchmark-report/scripts/build_capture_data.py --released-campaign` from the
language exports and the baseline unit campaign. Measure both native-memory
and pure-Java routes. Run internal diagnostics only when a qualification
failure or explicit measurement-quality question requires them; use the same
tagged source and give them a separate inventory, budget, and private archive.
A later change invalidates at least the affected publication shards; a broad or
hard-to-isolate change invalidates the complete publication campaign.

Commit one final public report and download containing the exact candidate
commit, hosts, JDK, compiler flags, comparator revisions, public workload
identities, final measurements, aggregation rules, and separately listed
limitations. Index the private complete campaign, diagnostics, failed attempts,
and superseded cohorts without adding them to the public download. If the
candidate changes afterward, its affected results are no longer final.
A campaign of a candidate build before the release publishes as preliminary
results for that release version; a later campaign of the released JAR
supersedes it as the current report. Preliminary results may instead replace
some rows with a targeted re-measure of a later candidate, provided the report
says so, preserves each row's actual source, host coverage, and uncertainty, and
measures the re-measured rows on three independent hosts. Mixed-revision
results do not qualify one released artifact, so they do not satisfy the final
campaign's replication requirements.

## Release checklist

1. Confirm the intended `main` revision passed the full CI matrix, including
   both native-access settings on the supported JDKs. Check public contracts,
   dependency versions, and the README/report consistency gate. A preliminary
   report keeps its explicit label until the released-artifact collection is
   complete.
2. Check the [release workflow](../.github/workflows/release.yml) and
   [Maven publication settings](../.mvn/settings.xml). The workflow requires
   the GPG key/passphrase and Maven Central credentials named there, plus
   permission to push release commits and tags to `main`. Verify credentials
   are configured without copying their values into logs or documentation.
3. An authorized maintainer runs **Release new version** on `main`. It prepares
   and performs the Maven release, validates and publishes through Njord,
   pushes commits and tags, and creates a GitHub release. This is a publication
   operation, not a test run. Agents need explicit authorization to dispatch it.
   The separate snapshot workflow does not produce a final release.
4. Verify the resulting Git tag and release, Maven Central artifact, signatures,
   POM, and next development version. Check that a small downstream project can
   resolve the published coordinates and run the documented public API.
   If the workflow fails after staging or publication, inspect its logs, Njord
   state, repository tags, and Central before choosing a recovery step. Do not
   blindly rerun a potentially completed publication.
5. Record the release manifest, which holds the artifact checksum, and commit
   it before freezing the collector revisions. Then run the publication
   qualification against the released artifact and tagged source following
   [final qualification](#final-qualification). Write the complete capture to
   the private archive, and import only the public output, which drops the
   hidden rows, using the [report instructions](../benchmark-report/README.md).
   Regenerate the README and run `npm run check`. Verify the deployed Pages
   report and public download after those changes are merged. Its refresh is
   separate from publishing the library artifact.

## Benchmark reproduction

The repository keeps benchmark source, frozen public workload inputs, native
build scripts, AWS orchestration, the public release data, and summary tools.
It indexes the private archive that holds exploratory outputs and the complete
campaign evidence.

A benchmark change must preserve:

- byte-identical Java and native inputs
- explicit warmup and measurement settings
- architecture and JDK identity
- native compiler optimization flags
- clean-source and checksum checks
- exact workload identities and checksums, and for the 1.0 publication its
  frozen workload source's checksum
- clear separation between publication, measurement-quality, and diagnostic runs

## Trino adoption evidence

A Trino proposal needs more than throughput numbers. It must include:

- the supported Trino language and explicit unsupported constructs
- function-level differential coverage against Trino's Joni fork
- malformed UTF-8 behavior
- Slice-relative byte offsets and zero-copy capture behavior
- concurrency, memory-budget, and cancellation expectations
- final Intel and Graviton comparisons against Joni
- migration and fallback decisions owned by Trino

See [`integrations/TRINO.md`](integrations/TRINO.md). Wiring this library into
the Trino repository is a separate project.

## Upstream and JDK changes

When updating upstream RE2 or the supported JDK:

1. update the pinned revision or JDK contract explicitly
2. regenerate authoritative fixtures or Unicode data; keep the pinned
   database's Unicode version at least as new as every supported JDK's, and
   when it must advance, follow the generator's
   [version procedure](../tools/unicode-database/README.md#moving-to-a-new-unicode-version)
3. review semantic differences before changing expected results
4. run the complete differential suite
5. rerun affected performance layers if code generation or tables changed

Never accept regenerated output solely because the generator completed.
