# Maintaining Regulator

Find your change in the [classification table](#change-classification).
See the [testing guide](testing.md) for commands and the
[test map](porting/TEST_MAP.md) for oracles.
Before committing, check [which docs to update](#documentation-updates).

## Change classification

| Change | Correctness checks | Performance checks |
|---|---|---|
| **T0 · Mechanical** — docs, comments, test names, cold local names, dead code outside execution paths | `git diff --check` and focused tests for changed code | None unless the change reaches generated code or dispatch |
| **T1 · Semantic but cold** — parser validation, errors, options, public behavior, Unicode generation, cold compiler logic | Focused unit and differential tests and the complete Regulator suite | Allocation or compile benchmarks if those costs might change |
| **T2 · Routing or representation** — engine selection, plans, capture workspace ownership, DFA budgets, scanner eligibility | Deterministic route or representation test and affected semantic and allocation tests | Exact affected benchmark and protected controls, before and after on AWS R9g and R8i |
| **T3 · Protected execution loop** — DFA transitions, NFA queues, OnePass actions, BitState jobs, vector or SWAR loops | Correctness tests grounded in the language authority | Direct-engine and public-path benchmarks, scaling and dense/sparse controls, JIT inspection for code-shape dependencies, confirmation on AWS R9g and R8i |

For example, changing a parser error message is T1. If the change also
makes a scanner eligible for new patterns, apply T2 to that route.

## Correctness gate

Before changing behavior, identify the authority and add a failing,
deterministic test. Exercise the public call or engine path that failed.
For an optimization, assert the route or representation directly. Keep
timing thresholds out of correctness tests.
Cover every affected configuration, including the default UTF-8 mode.

[Language Authorities](../REGULATOR_DECISIONS.md#language-authorities)
defines the contract and exceptions. The four regex languages use the
pinned Unicode database.

| Language | What to check |
|---|---|
| RE2 | [Pinned upstream RE2](README.md#upstream-source) and its native goldens. RE2 also governs the shared engines by default. |
| Java | The current JDK release's code for the supported subset, subject to [frontend exceptions](../REGULATOR_DECISIONS.md#java-regular-subset-frontend) and [Unicode differences](integrations/UNICODE.md#differences-from-the-jdk). |
| Rust | The pinned `regex` crate through [generated fixtures](../tools/rust-regex-golden/README.md), subject to [documented limits](../REGULATOR_DECISIONS.md#rust-frontend). |
| Trino regexp | Trino's Joni fork and Trino function tests, with the [documented exceptions](reference/languages/TRINO_REGEXP.md). |
| Trino LIKE | On valid UTF-8, check against Trino's `LikeMatcher` with optimization disabled using the [corpus generator](../tools/trino-like-golden/README.md). Regulator [matches supplementary literals](reference/languages/TRINO_LIKE.md#utf-8-and-malformed-input) that Trino's NFA misses between wildcards. Apply the [malformed-input rule](../REGULATOR_DECISIONS.md#malformed-like-input) separately. |

For Trino regexp, check the histories of
[airlift/joni](https://github.com/airlift/joni/commits/2.1.5.3) and
[airlift/jcodings](https://github.com/airlift/jcodings/commits/1.0.12.1).
Treat behavior that Trino's forks of JRuby's Joni and jcodings added as
intentional: Java syntax and properties such as `\pL`, named captures and
Java blocks, and two upstream word-boundary fixes the forks adopted. Engine
defects those changes introduced, which the decisions file lists, are not
intent. For inherited behavior, check what modern Joni and Oniguruma changed
and why before classifying it as a bug.
Record the judgment in the decisions file and the Trino regexp reference.

For a Trino adoption proposal, see
[Trino adoption proposals](#trino-adoption-proposals).

For duplicated parser mechanics, check
[all four frontends](coding-standards.md#parser-frontends).

### Upstream and JDK changes

When updating upstream RE2 or a supported JDK, change the pin or JDK
contract explicitly. Regenerate affected fixtures or Unicode data and
review semantic differences before accepting new expectations. Keep the
database's Unicode version at least as new as every supported JDK's.
To advance it, follow the
[version procedure](../tools/unicode-database/README.md#moving-to-a-new-unicode-version).
Run the complete differential suite and repeat affected performance checks
if tables or code generation changed.

## Performance gate

Start an optimization only for a material gap in the
[latest published campaign](https://airlift.github.io/regulator/benchmarks/)
or representative production evidence. Check the
[decisions](../REGULATOR_DECISIONS.md) for accepted trade-offs.

### Protected areas

Treat these paths as performance-sensitive unless analysis shows otherwise.

- DFA transitions, state caches, and start states, plus NFA, OnePass, and
  BitState execution loops
- candidate-byte and literal scanners, engine selection, capture-boundary
  recovery, and matching's Slice range checks and UTF-8 decoding
- generated patterns for all five languages, their emitters, entries, and
  helper copies
- for the four regex languages, the search driver and the `TrinoRegexp`
  and `CompiledPattern` methods the generated classes override or call

Read the comments about generated code. Inspect the generated code and run
the relevant benchmarks before extracting helpers, adding dispatch or
logging, reordering loads, or even renaming identifiers inside protected loops.

When a helper says "Copied as", update the named copy with it.

| Copy | Tests to run |
|---|---|
| `ScanKernelSupport` or `VectorScanKernelSupport` | `TestScanKernel`, `TestRe2ScanPlan`, `TestJavaScanPlan`, `TestRustScanPlan` |
| `TrinoLikeKernelSupport` or code emitted by `TrinoLikeKernelGenerator` | `TestTrinoLikeKernel`, `TestTrinoLikeCorpus` |

If the comment names the LIKE generator, change the emitter itself.

A caller holding a constant pattern can inline its generated public entries.
Keep each within the 325-byte hot inline limit checked by `TestHotMethodSize`.
Read per-pattern state on hot paths from class-data constants. HotSpot does
not fold final fields of the hand-written base class, so calls through
those fields lose the constant target.
Reserve base fields for cold paths such as the ordinary-engine handoff
and for the mutable replacement-template cache.

`TestGeneratedPatternInlining` checks that a caller holding a constant
pattern reaches the generated code without dispatch. It covers RE2, Java,
and Rust `find`, `count`, and `matches`, public operations declared by
generated Trino classes, LIKE `matches` for every plan, and
ordinary-engine handoffs for all four regex
languages. C2 may inline an entry or call it directly. The test inspects
separately compiled generated methods and inlined shared code. It skips
the caller's replacement callback and the bodies of shared methods C2
leaves out of line.

### Measuring a change

1. Pin the control and candidate commits. Record the operation, pattern,
   options, input distribution, and expected result. Trace planning, matching,
   capture recovery, and output construction. Include other languages and
   APIs sharing the path, fallbacks, and nonzero Slice offsets.
2. Run `run-campaign.py` without `--execute` to plan a measurement for
   each affected path and protected control. Check equivalent work with
   pinned comparators. Set round and
   [machine-hour limits](../tools/re2-benchmark/aws/README.md#machine-hours-and-cost),
   and inspect the work items, selected cases, unit estimates, host limits,
   and cost allowance before launching. For tooling changes, run the
   [offline checks](testing.md#benchmark-tooling-tests).
3. Measure the exact motivating benchmark, representative workloads, and
   unaffected controls. Isolate the mechanism, check scaling, and measure
   allocation and retained memory where relevant. Cover both memory modes
   on R8i and R9g for routing and hot-loop changes. Broad routing,
   representation, or execution-loop changes also need the affected
   [qualification shards or full matrix](benchmarks/QUALIFICATION_PLAN.md).
4. Before primary collection, get an accepted smoke run with the same
   selection. Profile separately from timings. Resume with unchanged
   inputs. A code change starts a new candidate and invalidates affected
   results. Stop at the agreed decision or round limit, retain raw
   evidence, and verify cloud cleanup.

Keep campaign files outside `target/`. Use the
[measurement protocol](benchmarks/METHODOLOGY.md#measurement-protocol) and
[AWS campaign guide](../tools/re2-benchmark/aws/README.md#run-a-campaign)
for execution and recovery. Select baseline shards with repeated `--shard`
arguments. For language runs, select case and language pairs with
`fleet.py prepare --selection` as the
[collector guide](../tools/re2-benchmark/language/README.md#aws-dispatch-and-recovery)
describes.

A 2% change triggers investigation. It sets no acceptance threshold.
Explain every regression, even one with a small absolute cost.

- Report baseline and candidate times, ratio or percentage, absolute delta,
  and delta per byte, match, capture, state, or other scaling unit. Separate
  fixed overhead from a change in slope.
- Check the complete public operation. Explain extra work, instructions,
  dependent loads, allocation, code size, and algorithm or representation
  changes. Check whether the microbenchmark's branch distribution
  represents changing production inputs. Account for architecture,
  complexity, and maintenance cost.
- List wins and losses separately for ordinary workloads and stress cases.
  A larger general win, simpler branch-free code, or better integration
  may justify a small fixed cost. An aggregate win cannot excuse a regression
  that grows with the workload.

Record each accepted trade-off in a protected path under the
[evidence policy](../REGULATOR_DECISIONS.md). Credit the source, name every
known loss, give each rejected alternative one line, and include at most
one representative measurement with its host and release.

### Normative Trino rows gate

For a path Trino calls once per row, compare the candidate with base on
the [normative rows](benchmarks/METHODOLOGY.md#normative-trino-rows).
Measure the same cells with Joni for regexp or Trino's own matcher for
LIKE. Apply the LIKE gate separately to interpreted `matches` and generated
`matchesGenerated`.

On each host required by the [change classification](#change-classification),
start with an A/A run of base against itself. Count a difference only when
every candidate fork falls outside the base fork range and the ratio exceeds
that host's A/A spread. On each host, enforce both rules.

1. Each workload's geometric mean over its grid literals and applicable
   functions must stay within noise of base or improve.
2. No cell may turn a win against the comparator into a loss.

Include GH Archive's long rows as a normative workload. Report hand-picked
query literals, ordered pairs, and dot-star cells as separate flagged groups.
Each can have its own geometric mean. Exclude them from the grid means.
List every cell that loses to base beyond noise in the change description
with its absolute ns/row. The reviewer weighs these losses against the wins.

Judge the following edge controls separately under the same rules, outside
the grid means. Again, check both LIKE modes separately.

- Regexp uses `BenchmarkTrinoRegexp`'s `literalSparse` cases and
  `BenchmarkEverydayTrinoRegexp`'s `trinoLiteral`.
- LIKE uses `BenchmarkTrinoLike` scenarios `CONTAINS_ABSENT`, `CONTAINS_LATE`,
  `ORDERED_LATE`, and `WILDCARD_CHAIN`, plus `BenchmarkTrinoLikeTpch`'s
  `Q13_ORDER_COMMENT`.

An edge loss that grows with input size fails the gate. Record any accepted
edge loss and its cause in the decisions file. An edge win never offsets a
normative loss.

## Documentation updates

Update the following references in the same change as the code.

| Change | Where it belongs |
|---|---|
| Add, remove, or reorder routes, or change selection, bounds, or fallback | [Engine map](reference/ENGINE_MAP.md) |
| Add a qualifying mechanism, change it, or remove it | Add, update, or delete its [catalog entry](reference/OPTIMIZATION_CATALOG.md) using the [catalog criteria](#what-belongs-in-the-catalog) |
| Change defaults, budgets, limits, safety bounds, or other configuration | [API guide](reference/REGULATOR_API.md) |
| Implement an intentional deviation or accept a protected-path trade-off | [Design decisions](../REGULATOR_DECISIONS.md) |

## Release and measurement policy

Reserve public API breaks for major versions. Bringing behavior into line
with a language's authority is a bug fix. See the
[implementation standards](../AGENTS.md#implementation-standards).

### What belongs in the catalog

Add an entry when all three conditions hold.

- The mechanism skips work, batches it, or uses a cheaper method.
- It has a measured win on a family of benchmark rows. Cite it in the entry.
- Another regex engine author would want to know about it.

If another engine's author would recognize the technique as theirs, favor
an entry that credits their work. Minor borrowed details get no entry.

Add a `###` section in the appropriate category with **Origin**, **Where**,
**Applies when**, and **What it does**. Search for prior art and use the
catalog's credit labels. Add variants to the original entry and credit
each variant's source in **Origin**. Include gates, guards, and fallbacks
under **Applies when**.
Describe JVM facilities such as vector width in the section introduction.

Cite [registry](reference/OPTIMIZATION_REGISTRY.md) IDs for RE2 mechanisms
ported or changed. Add missing registry entries. For a mechanism used
unchanged, list its location under
[RE2 optimizations used as ported](reference/OPTIMIZATION_CATALOG.md#re2-optimizations-used-as-ported)
and leave its trigger in the registry.

### Reproducible measurements

Preserve byte-identical Java and native inputs, workload identities and
checksums, clean-source checks, warmup and measurement settings, architecture,
JDK, and native compiler flags. For the 1.0 publication, retain the frozen
workload's source checksum. Track collector revisions separately from the
library artifact and tagged source. A production repair after a release
belongs to a new version and a separately identified campaign.

Keep exploratory results private. Separate publication, measurement-quality
checks, and internal diagnostics. During release qualification, run
diagnostics only for a qualification failure or explicit measurement-quality
question. Use the same tagged source with a separate inventory, budget,
and private archive.

## Final qualification

Run the complete publication campaign only after source, API, tests, and
docs are frozen on a clean tree, the full correctness matrix passes,
comparators and workloads are pinned, and no further code cleanup is planned.
Follow the [qualification plan](benchmarks/QUALIFICATION_PLAN.md#entry-gate)
and [workload guide](benchmarks/WORKLOAD_ORGANIZATION.md). A code change
starts a new candidate. Repeat at least the affected shards, or the entire
campaign for broad changes or effects that are hard to isolate.

**Final results** require the published JAR. Once the release tag is local
and the artifact is on Maven Central, set `version` to the release number
and run this from the repository root.

```bash
python3 tools/re2-benchmark/language/released_artifact.py \
    --root . --record "$version"
```

The command refuses to overwrite an existing manifest. Commit
`tools/re2-benchmark/baseline/releases/<version>.json` before freezing the
collector revisions. Workers read the manifest from the collector commit.
It identifies the tag's `source_commit`, its `src/main` tree (`engine_tree`),
and the published JAR's `jar_sha256`. Pass the release number to
`run-campaign.py` with `--release-version` to select that artifact.
Measure it on R9g and R8i in both native-memory and pure-Java modes.

**Preliminary results** identify a candidate build and keep that label
until the released-JAR campaign supersedes them. A targeted remeasurement
may replace rows with a later candidate's results if it uses three
independent hosts and discloses each row's source, host coverage, and
uncertainty. Mixed revisions cannot qualify a single released artifact.

Commit one [report and download](../benchmark-report/README.md#capture-requirements).
Include the same public rows in both. Identify the measured commit, hosts,
JDK, compiler flags, comparators, workloads, measurements, aggregation rules,
and limitations. Keep the complete campaign, diagnostics, failed attempts,
and superseded cohorts in the private archive. Index them from the repository
and exclude them from the public download.

## Trino adoption proposals

Trino owns migration and fallback decisions. A proposal must meet the
[integration requirements](integrations/TRINO.md#adoption-requirements) and
state Slice-relative offsets, zero-copy capture behavior, and cancellation
expectations.

Before adoption, run differential coverage against the exact Joni fork and
Trino revision selected for the proposal. Cover:

- every Trino regexp function
- every Trino LIKE function and escape mode
- compile success and failure for the published language
- find, looking-at, and full-match behavior
- numbered and named captures
- empty matches and zero-length progress
- replacement and split corner cases
- non-zero Slice offsets
- malformed UTF-8 inputs, and rejection of malformed UTF-8 patterns
- concurrency and memory-budget failures

The final performance comparison must use the frozen library candidate and the
exact Trino Joni fork. Measure:

- compile cost separately from repeated execution
- contains, count, position, extract, extract-all, replace, and split
- matching with and without captures
- short, medium, page-sized, and large inputs
- match absent, early, middle, late, and dense-candidate inputs
- ASCII and representative UTF-8 data
- constant and dynamic pattern lifecycles
- retained memory and DFA reset behavior

Run on current Intel and AWS Graviton systems. Report normal workload classes
separately from extreme outliers. The
[qualification plan](benchmarks/QUALIFICATION_PLAN.md) is the authoritative
execution and acceptance protocol.

A Trino proposal should contain:

1. the exact library commit and dependency coordinates
2. the supported-language document
3. the complete differential result matrix
4. final Intel and Graviton performance tables
5. memory and concurrency behavior
6. unsupported-pattern and documented-incompatibility migration policy
7. the Trino-side adapter and function-test changes

The proposal must explain compatibility, resource limits, and diagnostics as
well as performance.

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
   pushes commits and tags, and creates a GitHub release. Agents need
   explicit authorization to dispatch this workflow. The separate snapshot
   workflow does not produce a final release.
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
   In `benchmark-report/`, run `npm ci`, regenerate the README, and run
   `npm run check`. After merge, verify the Pages report and public download.
   The site refresh runs separately from library publication.
