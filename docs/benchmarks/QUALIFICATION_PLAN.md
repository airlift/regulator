# Release qualification

Use this procedure for a complete benchmark publication. For an individual
performance change, start with [investigating performance](METHODOLOGY.md)
and the [maintenance gate](../MAINTAINING_REGULATOR.md#performance-gate).

A final report measures the published JAR. A campaign built from candidate
source produces **preliminary results**, even when that source matches a
release. Keep the measured library identity separate from the collector
commits in both cases.

## Entry gate

Follow [final qualification](../MAINTAINING_REGULATOR.md#final-qualification)
and the [release checklist](../MAINTAINING_REGULATOR.md#release-checklist).

- Freeze the source, API, tests and documentation in a clean checkout after
  review. Check the complete build and CI matrix, including native access
  enabled and disabled.
- Verify the [language oracles](../porting/TEST_MAP.md), including RE2
  differential, exhaustive, randomized and golden coverage, Java differential
  and Unicode agreement, Rust goldens, Trino compatibility and the LIKE
  corpus checked against Trino.
- Reproduce the [comparator pins](../../tools/re2-benchmark/baseline/comparators.tsv).
  Run the [workload evidence gate](WORKLOAD_ORGANIZATION.md#evidence-gate)
  and the [offline tooling checks](../testing.md#benchmark-setup). Verify
  every parameter and classify unsupported work before timing.

For a released artifact, wait for its tag and Maven Central JAR. From the
repository root, set `version` to the release number and record its manifest
once.

```bash
python3 tools/re2-benchmark/language/released_artifact.py --root . --record "$version"
```

Verify `source_commit`, the `src/main` tree (`engine_tree`) and `jar_sha256`
in `tools/re2-benchmark/baseline/releases/<version>.json`. Commit the
manifest before freezing the collector. If the manifest exists, check it
against the tag and artifact. The recorder refuses to overwrite it.

## Freeze the inventory

Use the same production tree for both collections. Keep the plans,
manifests, checksums and versioned collector provenance outside `target`.

| Collection | Required coverage |
|---|---|
| [Baseline](../../tools/re2-benchmark/baseline/shards.tsv) | All shards, including Trino operations, specialized patterns, uap-core applications and LIKE matching, compilation and single use. |
| [Language lifecycle](../../tools/re2-benchmark/language/README.md#local-verification) | All 14 cases and all lifecycle operations across the four regex languages. |
| [Language bulk](../../tools/re2-benchmark/language/README.md#bulk-preflight) | All 238 cases with their mappings, expected results and work contracts. |

Prepare and validate [one fleet plan per language suite](../../tools/re2-benchmark/language/README.md#plan-preparation).
Use distinct shard IDs, both platforms and the complete matrix. Omit
`--selection`. Supply `--duration-evidence` from a compatible report when
preparing the complete bulk plan. Keep the original plans for report assembly.

Include user-facing stress cases. Collect internal diagnostics separately,
only for a failed gate or a specific measurement-quality question. Give them
their own inventory, budget and archive. Filter hidden rows at publication,
after capturing the complete campaign.

## Host matrix

Check the [platform pins](../../tools/re2-benchmark/baseline/platforms.tsv)
and [regional images](../../tools/re2-benchmark/baseline/platform-regions.tsv)
before approving the [worker budget](../../tools/re2-benchmark/aws/README.md#machine-hours-and-cost).
Price every type and check regional capacity and purchase allowances.

| Platform | Baseline and bulk | Language lifecycle |
|---|---|---|
| Intel R8i | `r8i.large` | `r8i.large` |
| Graviton R9g | `r9g.large` | `r9g.2xlarge` |

Use dedicated workers and CPU affinity `0`. Keep competing tasks off the
sibling thread. The measured JVM heap is `8g`. A forked JMH launcher uses
`-Xms64m -Xmx256m` and passes the full heap and memory-mode flags to the
fork. Keep the heap fixed through resume and reduction.

Check both native-access and pure-Java coverage. LIKE shares one measurement
between the two views. Record the host ID, type, region, zone, AMI, kernel,
CPU model and topology, cache, frequency, microcode and vector capabilities.
Preserve the exact JDK, JVM flags, compiler packages, native release flags,
build receipts and input checksums. Follow the
[measurement protocol](METHODOLOGY.md#measurement-protocol) for each route.

## Run the campaign

Use the [AWS guide](../../tools/re2-benchmark/aws/README.md) for account
setup, credentials, settings, planning and launch. Set `campaign` to a fresh
ID, `commit` to the collector commit available on GitHub, and `lifecycle`,
`bulk` and `settings` to the two plan directories and the settings file.
For a released JAR, run the following from the repository root in Bash.

```bash
runner=tools/re2-benchmark/baseline/run-campaign.py
run=(python3 "$runner" campaign "$campaign" --candidate "release=$commit"
     --release-version "$version" --language-plan "$lifecycle" --language-plan "$bulk"
     --settings "$settings" --ssh-public-key "$HOME/.ssh/id_ed25519.pub")
"${run[@]}"
```

For a candidate build omit `--release-version "$version"`. Leave `--shard`
unset for the complete baseline. Check the resolved candidate and
[plan each smoke](../../tools/re2-benchmark/aws/README.md#run-a-phase)
separately to inspect work items. Once the plans and budget are approved,
`"${run[@]}" --execute` starts paid resources.

1. Check the accepted build on both platforms. Baseline and language phases
   share those builds.
2. Require accepted smoke for each primary. Baseline smoke uses a shortened
   protocol unless you add `--smoke-protocol qualification`. Language smoke
   runs a subset with full timing settings.
3. Require three independent replicas **of each primary unit per platform**.
   Different units can share an instance. No instance can contribute to two
   replicas of one unit. Keep each comparator paired with its candidate.
4. Check the preliminary baseline reduction's `confirmation-jobs.tsv`.
   The controller runs replica 4 on a fresh instance for each listed unit
   and performs the final reduction even when the list is empty.
   Language primary exports each plan's accepted results directly, with no
   confirmation phase.

## Acceptance criteria

Inspect [status and results](../../tools/re2-benchmark/aws/REFERENCE.md#status)
and the [acceptance receipts](../../tools/re2-benchmark/baseline/ACCEPTANCE.md).
Check every required phase, verified cleanup, the final reduction's
`output-checksums.tsv` and both complete language exports. A successful
`finish` alone establishes none of these.

- Reject missing coverage, changed inputs, checksum or work-contract
  mismatches and semantic failures. A later successful attempt cannot clear
  a semantic rejection. A partial language export is diagnostic only.
- Apply the [host check](METHODOLOGY.md#host-check) and
  [confirmation rules](../../tools/re2-benchmark/baseline/REPORTING.md#aggregation).
  Require three usable independent hosts. Preserve timing warnings and
  distinguish incompatible work from reproduced timeouts.
- Review material losses as well as gains on each architecture. Investigate
  unexpected allocation, input copies, scaling changes and compile-budget
  violations. Report comparable losses even when the aggregate improves.

A code change creates a new candidate. Rerun affected shards, or the full
matrix for a broad or hard-to-isolate change. Keep the actual measured
identity on every result. A targeted replacement in a preliminary report
cannot qualify a released JAR.

### Performance criteria

Require allocation-free matching for non-capturing boolean calls and no
per-match result allocation for caller-owned captures or reusable matchers.
Slice and Trino paths must avoid copying the input or converting it to a
`String`. Check compile budgets against their documented limits.

| Comparator | Criterion |
|---|---|
| Native RE2 | Match the scaling class on every common case. The public Slice API must be at least as fast on every supported case. Each loss requires explicit approval with a quantified cause. |
| JDK `Pattern` | `JavaRegexp` must be faster than JDK `Pattern` on the agreed common workload. Report unrepresentable cases and timeouts separately. |
| Joni | The Trino adapter must be faster than Joni on the agreed common workload. Report syntax unavailable to RE2 separately. |
| Rust `regex` | Report every supported case beside `RustRegexp`. Matching or beating the crate is a goal without a fixed acceptance threshold. |
| Trino SQL LIKE | `TrinoLikePattern` must be faster than Trino's SQL LIKE route for warmed matches with both DFA settings where applicable. Report the dense-false stress case separately. |

Report every applicable curated Rebar workload and supported model. Keep
individual results alongside any geometric mean. Apply the
[performance gate](../MAINTAINING_REGULATOR.md#performance-gate) on each
architecture and record accepted trade-offs with their measured causes.

## Required artifacts

[Finish and fetch](../../tools/re2-benchmark/aws/README.md#finish-and-clean-up)
the root. Retain the complete raw campaign privately, including host
manifests, receipts, build logs, raw samples, failed and superseded attempts,
reduction tables, checksums and supporting profiles. For each gap, record
its status, cause, evidence and disposition in the private gap ledger.
Keep diagnostic archives separate. Verify the archive before teardown.

Follow the [report publication steps](../../benchmark-report/README.md).
Archive the complete capture and index private evidence with retrieval
information and checksums in `docs/benchmarks/results-<version>/raw-archives.json`.
Commit the filtered report data, its manifest, the index and the regenerated
README. Verify the deployed report and public download after publication.
