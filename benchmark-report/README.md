# Benchmark report

This directory contains the source and versioned data for Regulator's static
benchmark report. The build writes a Pages-ready site to
`target/benchmark-report/benchmarks/`.

Each language page compares its Regulator API with the corresponding library:
the pinned Rust `regex` crate through its `str` and bytes APIs, native RE2, JDK
`Pattern`, Joni, or Trino's SQL LIKE route. The default is the Rust page, or
RE2 for captures without Rust, with native memory on R9g for release campaigns
or C9g for the preliminary 1.0 capture. The URL fragment stores the language,
CPU, and memory selection, even when opening a local file.

Local checks require Node.js 22 or newer and Python 3.11 or newer on `PATH`.

The page loads a small `data/manifest.json`, then fetches one immutable JSON
file for the selected language, CPU, and memory setting. There is one page
file for each language, CPU, and memory setting the capture declares: 20 for a
release campaign's five languages on two CPUs, and 24 for the published 1.0
capture's four languages on three CPUs, each in both memory settings. Each
includes the tables and ordinary row details, so expanding a row needs no
further download. Previously visited selections are cached in memory.
After a page request fails, the next attempt revalidates the manifest so an open
tab can recover when a deployment replaces the page files. Cached pages are
identified by selection and immutable filename, not selection alone.
To import an already curated result without changing page code:

```bash
npm ci --prefix benchmark-report
python3 benchmark-report/scripts/report_data.py import path/to/benchmark-data.json
python3 benchmark-report/scripts/report_data.py update-readme
cd benchmark-report
npm run check
```

README generation invokes the report's TypeScript summary through Node.js, so
install the report dependencies before running `update-readme` or `check`.
The summary uses the same workload classification and equivalent-work checks
as the dashboard. It has separate everyday and text-processing columns, each
using R9g native-access measurements for release campaigns or C9g for the
preliminary 1.0 capture. It takes a geometric mean of the eligible row time
ratios, with each row weighted equally. Each row retains its existing
aggregation of paired-host measurements; raw repetitions are not pooled.
Everyday regex results use reused contains/count operations, not find. LIKE uses warmed
matches, excludes `ORDERED_DENSE_FALSE`, and includes both measured DFA settings
where applicable. Text processing follows the visible text-processing section;
LIKE has no separate text-processing summary. Non-comparable, incompatible,
unfinished, compilation, and synthetic-stress results do not enter either column.
All valid numeric rows contribute to the summary, including uncertain near
ties. Current results use mean operation costs and approximate 95% intervals
from paired hosts and whole processes. Historical captures retain their
original estimators and warning labels. See
[measurement quality](../docs/benchmarks/MEASUREMENT_QUALITY.md) and the
[statistical replay](analysis/README.md) for definitions and reproduction.

The README's language comparison uses the same eligible rows, but compares
Regulator's own time in RE2, Java regex, and Trino regex with its Rust language
on the same workload and operation. Everyday rows give a geometric mean with
10th and 90th percentiles on each platform; text processing gives a geometric
mean and median on the first platform. Percentiles interpolate linearly between
ranks. A report without Rust leaves the section empty.

Import checks platform and memory-mode coverage, that the platforms and
languages match one campaign profile, and publication scope; for the frozen
1.0 publication it also checks the pinned workload-source checksum. It stores
the data as deterministic gzip with a hash of the uncompressed JSON and updates
the manifest. Both JSON and `.json.gz` inputs are supported. It preserves
previous publication entries; choosing which reports to publish is a separate
decision.

Compression keeps the checked-in data below GitHub's large-file warning. Import
and CI reject stored files of 50 MiB or larger. The site build derives compact
page files from that evidence without changing the input data. GitHub Pages
compresses JSON responses over HTTP; browsers decompress them automatically.
No client-side compression library is needed.

The footer links directly to a public `.json.gz` download containing every
published row with every configuration, supplied pattern, per-host
measurement, provenance, report classification, and commentary. Browsing never
fetches that file. Original publication captures are also retained as gzip in
the site artifact. Generated page files are not substitutes for the public
evidence download.

For a release campaign, `scripts/build_capture_data.py` first builds the
complete accepted campaign for the private archive. `scripts/publication_data.py`
then publishes every campaign row, unchanged and in campaign order, except a
short hide list: optimizer, engine, and synthetic-scaling probes that do not
represent user work, and LIKE controls that duplicate a public row. To show or
hide rows, edit that list, regenerate the publication with
`scripts/publication_data.py --campaign … --output …`, then import it and
regenerate the README. A campaign of the released artifact publishes as
`Regulator <version> results`. A campaign of a candidate build, run before the
release, publishes as `Regulator <version> preliminary results` with a
`publication` object whose `sourcePolicy` is `candidate-build`; a later
campaign of the released JAR supersedes it as the current report. When a
targeted re-measure of a later candidate replaces some of its published rows,
the report keeps the base campaign's identity in `sources` and marks
`sourcePolicy` as `mixed-development-revisions`. `provenance.targetedRemeasure`
records the re-measure's campaign and build, and lists the replaced rows in
`replacedRowKeys`. Exactly those rows must name that campaign and build in
`measurementSource` and keep the base campaign's result, measured on other
hosts, as `originalResult`. To build such a report, also pass
`scripts/build_capture_data.py` the re-measure's campaign paths as
`--targeted-remeasure`, and a TSV naming the replaced rows by `id`, `language`,
`platform` and `memoryMode` columns as `--replaced-rows`. The re-measure's
campaign paths file has the base campaign's form; its language plans may select
cases, and `baseline.shards` lists its baseline shards. Rows re-measured only as
stability controls keep their base rows and are listed, by the same columns, in
`--control-rows`. The build refuses a released-artifact campaign on either side,
a re-measure of another release, and a re-measure whose collectors built
different commits. It refuses a replaced row either campaign lacks, a control
row the re-measure lacks or that is also replaced, and a re-measured row neither
list names. It refuses a re-measure whose language manifest defines a measured
case differently from the base campaign's, and a replaced row whose report
fields differ from its base row's or that leaves in the base campaign a row the
report compares with it: another variant of its specialized pattern, its
literal-probe distribution partner, or its lifecycle partner.
`publicationScope` records the complete, published, and hidden row counts, the
last as `excludedCampaignRows`, and import validation rejects a publication
that contains a hidden row. The 1.0 publication instead kept the rows of a
frozen workload source, which its validation still checks.

Hidden rows and other campaign-only observations do not enter the report
manifest, Pages artifact, standalone report, or public download. Preserve them
through `docs/benchmarks/results-<version>/raw-archives.json` with raw
diagnostics, failed and superseded attempts, and the complete captured campaign.
The compact measurement summary and applicable timing flags are added to the
public layout. The all-page checks compare every page with the publication data,
render every fold-down, and verify that public measurement evidence is
unchanged; for 1.0 they also compare its frozen workload order and details.

A row that runs at its own memory budget, rather than each engine's default,
shows the budget as a pill beside its name, from its mapping's
`max_memory_bytes`; its details name the engines that budget applies to. The
[methodology](../docs/benchmarks/METHODOLOGY.md#memory-budgets) gives the rule
and each comparator's setting. Captures without budgets show no pills.

Patterns larger than 4,096 UTF-8 bytes have a 240-codepoint preview in the UI,
their full byte size, and a pinned benchmark-source link where available.
Mapping-only captures retain their existing preview and declared byte size.
The download preserves full patterns when supplied by the capture; a preview-only
capture links to its benchmark source where available. Row detail contents are
rendered only while expanded. The largest example is `dictionary/search/english-10` in the
text processing table.

`npm run check` compares every compact table with the original data, verifies
the public download and Pages file inventory, and checks selection caching and
retry behavior. Current
page files must stay below 1,100 KB uncompressed and 210 KB gzipped. These limits
apply to each page's data, not the shared JavaScript and stylesheet.

Keep released-version reports when historical comparisons are useful. The
historical preliminary 1.0 snapshot, candidate-build preliminary reports, and
the preliminary reports a targeted re-measure updated are the only committed
preliminary reports. Other development snapshots belong in an external evidence
archive, not the report manifest. Before removing a snapshot, archive its exact
bytes, manifest entry, and SHA-256 so it can be recovered. Leave the current
dataset and underlying raw evidence unchanged. Schema tests use small synthetic
fixtures instead of old measurement datasets.

## Local standalone report

For language-organized data, the build also produces
`target/benchmark-report/benchmarks/regulator-benchmarks.html`. Open that file
directly in a browser. Its script, styles and public report data are embedded;
it does not need a local server or network access. This offline artifact remains
large by design, and its download button exports the public JSON locally. Normal
site browsing uses the small per-selection files instead.

`npm run check` validates the language-organized data and retained releases,
the README summary, table rendering and numeric sorting. It also builds a
clearly labeled test-fixture standalone file and checks embedded-data escaping.
Fixture results are not benchmark evidence.

Report data uses schema version 2. Earlier development formats are not supported.

## Historical preliminary 1.0 results

The preliminary snapshot combined existing campaign results with targeted
follow-ups. Its page header and README label used a `publication` object
with `status: "preliminary"`, `sourcePolicy: "mixed-development-revisions"`, and
a short `note`.

Keep the base capture identity in `sources` and each replaced row's actual
source and predecessor results. Do not relabel mixed measurements as a run
against one final commit.

Only this mixed-revision snapshot may contain targeted rows with fewer than
three independent hosts, and those rows must identify their measurement source.
Final and candidate-build reports require at least three independent hosts.
Missing data, incompatible work, and verification failures do not become
comparisons.

These historical tables show median estimates with variation in the expandable
row details and raw download. When hosts disagree about the winner, the
comparison says so rather than assigning a faster/slower claim.
Released-artifact results form a separate versioned capture of the same library
release. Keep the preliminary capture's original identity and label.

## Capture requirements

`scripts/build_capture_data.py` builds the language report from a release
campaign: the complete verified language exports and the baseline reduction.
Provide a separate private complete-capture destination. It then estimates
every numeric comparison as a mean cost with a hierarchical bootstrap interval,
with `analysis/estimates.py`, from each host's mean and independent-process
means. A baseline reduction made before the reducer kept those means lacks
them, and the build names the missing fields and stops; reduce the campaign
again from its raw archive. The estimates need NumPy, so run this step in the
analysis environment of [`analysis/README.md`](analysis/README.md). The
baseline is accepted against the row protocols and work units, which are
generated rather than checked in, so generate them first:

```bash
python3 tools/re2-benchmark/baseline/generate-units.py
target/benchmark-analysis/bin/python benchmark-report/scripts/build_capture_data.py \
  --released-campaign campaign-paths.json \
  --complete-output /private/archive/complete-campaign.json \
  --output /tmp/publication.json
python3 benchmark-report/scripts/report_data.py import /tmp/publication.json
```

The public and complete outputs must differ. The complete output is evidence to
archive and index; it is never an input to `report_data.py import`.
Rebuild a campaign from a checkout of its collector commit: the import checks
the baseline against that checkout's rows, shards, platforms, and units, and the
platform manifest's digest against the collector's.
The paths file identifies `release_version`, `candidate_provenance`, both
`language` plan/export pairs, and `baseline` primary, optional confirmation,
reduction, and campaign ID. LIKE lifecycle comes from accepted baseline units.
A baseline reduction made without `--release-version` does not prove a release
JAR, so the import treats the campaign as a candidate build: the baseline
entry's `candidate_provenance`, or the common pin when it has none, names the
measured build, every collector and receipt must measure its production tree,
and no host may carry a release JAR.
Each language entry and the baseline entry may specify its own
`candidate_provenance`, overriding the common collector pin. This permits a
baseline-only protocol repair to retain unaffected language collection. Every
component still requires one exact collector commit and archive, the same
measured production tree, the release JAR when measuring the released artifact,
and its complete independent-host matrix.
A targeted re-measure's paths file needs at least one `language` entry, whose
plan may select cases, and its `baseline.shards` names the baseline shards it
measured, all shards when absent. A re-measure that selects Trino-operations
baseline shards also needs a `language-lifecycle` plan, whose cases give those
rows their input sizes. Every component still needs complete independent-host
coverage of the cases and shards it measured.
The report records collector identities by suite.
The importer checks published-JAR receipts separately from collector identity,
R-family topology, manifest and receipt checksums, independent-host coverage,
and lifecycle pairing. The baseline must be a complete unit campaign: its
`accepted-units.tsv` ledgers pass unit-campaign acceptance and their
`semantic-rejections.tsv` ledgers list no attempt, the reduction's
`output-checksums.tsv` matches every reduced file, its `summary.json` names the
release whose JAR the reducer proved every attempt measured, or, for a candidate
build, has an empty `release_version` while no attempt recorded release
metadata, and its host rows come from exactly the accepted unit attempts,
with the campaign, host, candidate, and evidence identity of their receipts.
Each language export must likewise come from a complete unit campaign of its
plans: the `accepted-units.tsv` beside it passes the same acceptance, its
`semantic-rejections.tsv` lists no attempt, and its hosts are exactly the
accepted attempts, each with the exports its receipt digests and exactly its
unit's rows. Neither the public nor the complete output may lie inside a
language result root, which holds the export beside its ledgers and attempts.
Historical C-family datasets retain their labels.
It rejects missing rows and verification failures. Timeouts and incompatibilities remain
distinct nonnumeric results.

Each comparison's color and symbol follow the [significance
tiers](../docs/benchmarks/METHODOLOGY.md#report-significance). Every threshold,
in ns per byte or per call, lives in the `significance` table at the top of
`src/language-report.tsx`. The page's measurement notes and the rendering tests
read their numbers from that table; the methodology states them for readers.

The report preserves host ranges and timing-precision warnings. A range is not
a confidence interval. Single-use and multi-use results remain separate, and
crossover estimates are suppressed when either phase has unresolved timing
variation. Internal allocation results remain in the separately preserved
complete baseline evidence.

Every API page combines single-use and multi-use timings in its pattern
lifecycle table. The page order is everyday operations, compiled patterns where
measured, pattern lifecycle, Trino-specific operations where available,
applications where measured, text processing, literal-probe distributions, then
collapsed adversarial and synthetic stress groups. Compile-only measurements
remain in the public JSON download, without a separate construction or
compiler-stress table.

The everyday operations table shows each workload's contains, count, and find.
Results collected before the find operation have no find rows; the page lists
each workload's find as not measured yet, with no times or ratio, and the
download holds no find rows for them.

The compiled patterns table has one row per pattern and operation. The
comparator a specialized-pattern catalog row names selects its page: Rust for
the `regex` crate, RE2 for native RE2, Java for JDK `Pattern`, Trino regex for
Joni, and LIKE for Trino SQL LIKE. The table shows the comparator's time, the
uncompiled and compiled times, the uncompiled and compiled ratios against the
comparator, and the compiled gain over uncompiled, which divides their
comparator-relative ratios as the literal-probe table's tuned-versus-default
gain does. Regular-engine rows stay in the page data and downloads, but the
page does not show them, nor any gain computed against them. The variants share
each host's comparator measurement, so baseline import takes the gain's host
variation and direction warnings from each host's own pair of variant times,
not from either variant's comparison with the comparator, and adds the
raw-sample precision warning when either variant's own measurement failed
precision. Baseline import rejects variants with a different host cohort or
comparator measurement, an unknown variant system, a suite or comparator the
specialized-pattern catalog does not name, and any unit other than ns/op on
either the variant or the comparator. Report validation rejects a variant
without its uncompiled row. Compiled times are a best case: each compiled
pattern is const-bound the way Trino binds it, one pattern per call site. Times
are warmed steady-state operations without compilation; each LIKE time scans
the leading rows of a TPC-H column, whose row count comes from the TPC-H corpus
manifest. Any page with `specialized-patterns` rows shows the section; these
rows never enter the README summary.

The applications table has one row per uap-core operation, rule set, and
Regulator system, in that order: browser parse, OS parse, OS parse of browser
agents, browser build, and OS build, each with the rules as written before the
simplified rules, and Regulator's filtered collection before its first-match
loop, a control measured on the Java and Trino regex pages. Each shard's
comparator selects its page: RE2 for native `FilteredRE2`, Rust for the
`regex-filtered` crate, Java for a JDK `Pattern` loop, and Trino regex for a
Joni loop. The Rust page names the table's comparator `regex-filtered`, not the
regex crate the rest of the page compares with. Every row's details say how the
page's comparator runs the rules, and a control row's also say that it is
Regulator without its prefilter. A control row shares its filtered row's
comparator measurement, which the quality summary counts once. Baseline import
rejects a uap-core row compared with another comparator, an unknown system, a
rule set that does not match its row identity, or a time not in nanoseconds per
operation. These rows carry the `applications` population and never enter the
README summary or language comparison.

LIKE's default row order starts with prefix, suffix, exact and contains checks,
then ordered literals and fixed-character gaps, then one-character wildcards.
The dense-false stress case is last. DFA variants stay adjacent, and clicking a
column heading overrides this reading order. Timing results do not determine
the default order.

Display grouping follows the workload's purpose, not its timing or source
directory. `workloadSection` in `src/language-report.tsx` applies the reviewed
exceptions without changing the recorded population or measurements:

- Original I787 keyword search belongs in text processing.
- Unicode codepoint and overlapping-word probes belong in synthetic stress.
- Imported Leipzig/Sherlock I13 variants belong with reported regressions.
- Contiguous-letter captures, empty-pattern line iteration, redundant
  whole-input captures and the experimental I787 rewrite are public-download-only.

The download includes each row's `reportSection` alongside its original
classification. Production-derived tokenization, log parsing, dictionary,
capture and word-search workloads remain visible regardless of performance.
Detailed methodology and source provenance are available in that download,
not as an expandable block in the page footer.

Expanded rows use `src/workload-notes.json` to explain non-obvious workloads and
notable performance results. Workload descriptions come from pinned Rebar
definitions; performance notes come from inspected engine paths and existing
investigations. Qualify plausible explanations rather than presenting them as
proven instruction-level causes. Select notes by workload, language, and
operation, not by whether Regulator wins.

Notes about outlier repairs require measurements of the repair and must not
appear on older results. Lifecycle rows label runtime explanations as multi-use
context. Unsupported cases get descriptions but no performance claims. The raw
download includes the selected notes. Review them whenever the measured
implementation or workload mappings change.

## GitHub Pages

The GitHub Pages workflow publishes the build artifact under `benchmarks/`, so
the repository site URL is:

<https://airlift.github.io/regulator/benchmarks/>

GitHub's ordinary source-file viewer does not execute the report. A repository
administrator must select **GitHub Actions** as the Pages source once. After
that, pushes to `main` that change the report, report data, README summary, or
workflow rebuild and deploy the static artifact. Pull requests build and check
the report without deploying it.
