# Benchmark report

Build the [interactive report](https://airlift.github.io/regulator/benchmarks/)
from the checked-in [publication data](data/manifest.json). See
[How we measure](../docs/benchmarks/HOW_WE_MEASURE.md) for the comparison
rules, timing intervals and README summaries.

## Build, check and preview

Use Node.js 22 or newer and Python 3.11 or newer. From the repository root,
run these commands in a subshell so the remaining examples start at the root.

```bash
(cd benchmark-report && npm ci && npm run check)
```

`check` type-checks the site, runs the rendering tests, builds the site,
checks every page and download, generates the benchmark unit tables, runs
the Python tests and verifies both generated README sections. For a rebuild
alone after installing dependencies, run `(cd benchmark-report && npm run build)`.

### Local standalone report

Open `target/benchmark-report/benchmarks/regulator-benchmarks.html` directly
in a browser. It embeds the current report, script, styles and downloadable
evidence. No server or network is needed. The adjacent `index.html` is the
Pages entry point and loads its data over HTTP.

## Publish a campaign

Start from [release qualification](../docs/benchmarks/QUALIFICATION_PLAN.md).
Build the capture with the current tooling, even for an older campaign.
Validation checks the baseline against the rows, shards, platforms and work
units in its collector's frozen archive, and each language plan against the
units it froze. The baseline rows take their pattern catalogs from that
archive too. The capture records the reducer checksum the reduction's
`summary.json` names, or for a reduction from before reducers recorded
themselves, the checksum of the archive's reducer. Restore the verified raw
root with [finish and fetch](../tools/re2-benchmark/aws/README.md#finish-and-clean-up),
including each collector's `regulator.tar.gz` beside its pin. Keep it, the
frozen plans and the complete capture outside the public site.

### 1. Build the complete and public files

Prepare [campaign-paths.json](#campaign-paths) in a private directory.
Use the [analysis environment](analysis/README.md) with Python 3.12 or newer
and the pinned NumPy for this step. Set `archive` to the private directory.
Choose fresh output paths outside the campaign inputs and result roots.

```bash
scripts=benchmark-report/scripts
target/benchmark-analysis/bin/python "$scripts/build_capture_data.py" \
  --released-campaign "$archive/campaign-paths.json" \
  --complete-output "$archive/complete-campaign.json" \
  --output "$archive/publication.json"
```

The builder checks the raw evidence and reduction, estimates the comparisons,
then calls [publication_data.py](scripts/publication_data.py) to filter the
complete capture. It validates both outputs before writing them.

- **Archive `complete-campaign.json` privately.** Record retrieval details
  and checksums with the raw evidence in
  `docs/benchmarks/results-<version>/raw-archives.json`.
- **Import only `publication.json`.** Check `publicationScope` and the release
  label. Do not derive this file from HTML or compact site pages.

### 2. Regenerate the publication if needed

Skip this step for a fresh build. To publish again from a saved complete
capture, for example after reviewing a change to the
[hide list](scripts/publication_data.py), run the filter directly.

```bash
python3 benchmark-report/scripts/publication_data.py \
  --campaign "$archive/complete-campaign.json" \
  --output "$archive/publication.json"
```

The filter preserves the order and measurements of the retained rows.
Check the published and excluded row counts before importing. A change to
the underlying measurements requires a new verified capture.

### 3. Import, regenerate and check

Run these commands in the checkout that will publish the report. Install
the site dependencies first because README generation calls the TypeScript
summary through Node.js. If you already have a verified publication, start
here with `archive` set to its directory.

```bash
(cd benchmark-report && npm ci)
python3 benchmark-report/scripts/report_data.py import "$archive/publication.json"
python3 benchmark-report/scripts/report_data.py update-readme
(cd benchmark-report && npm run check)
```

Review the new gzip file, [manifest](data/manifest.json), archive index
and both generated sections of the [repository README](../README.md).
Check the standalone report and download. Review
[workload notes](src/workload-notes.json) against the measured implementation
and mappings. Choose notes by workload, language and operation, regardless
of which engine wins. Label hypotheses and require measured evidence for
repair claims. Keep repair notes off results measured before the repair.
Commit the publication files and README changes together.
Leave build output, hidden rows and diagnostics out of the commit.

### 4. Verify deployment

A repository administrator selects **GitHub Actions** as the Pages source
once. The [CI workflow](../.github/workflows/ci.yml) checks pull requests.
The [Pages workflow](../.github/workflows/pages.yml) builds on pushes to
`main` touching `benchmark-report/**`, `docs/logo/**`, the root `README.md`
or the Pages workflow itself. It also supports manual dispatch. Only a run
on `main` deploys `target/benchmark-report`.

After deployment, check the [live report](https://airlift.github.io/regulator/benchmarks/)
and its public download against the publication. A change only to
[measurement quality](../docs/benchmarks/MEASUREMENT_QUALITY.md) does not
trigger Pages, although the build copies it to `measurement-quality.txt`.

## Data reference

### Campaign paths

`--released-campaign` takes a JSON file for either a released JAR or a
candidate build. Paths resolve from the command's working directory. This
example uses the candidate name `release` and the default language shard
names. Replace the placeholders and omit `confirmation` if no jobs ran.

```json
{
  "release_version": "<version>",
  "candidate_provenance": "<root>/release/candidate/provenance.tsv",
  "language": [
    {
      "plan": "<lifecycle-plan>",
      "export": "<root>/release/lang/primary/language-lifecycle-results.json"
    },
    {
      "plan": "<bulk-plan>",
      "export": "<root>/release/lang/primary/language-bulk-results.json"
    }
  ],
  "baseline": {
    "campaign_id": "<campaign>.release",
    "primary": "<root>/release/primary",
    "confirmation": "<root>/release/confirmation",
    "reduction": "<root>/release/reduction"
  }
}
```

Each language entry and `baseline` may override `candidate_provenance`.
For example, a baseline collector repair can retain unaffected language
exports. Pin one exact collector commit and archive per component. All must
measure the same production tree and, for a release, the same JAR.

### Capture requirements

[release_capture.py](scripts/release_capture.py) checks the evidence before
building a schema 2 report.

| Input | Required evidence |
|---|---|
| Baseline | Complete accepted units against the rows, shards, platforms, generated units and protocols in the collector's archive, `regulator.tar.gz` beside the pin. Its specialized-pattern and TPC-H LIKE catalogs come from that archive, and its reducer checksum from the reduction's `summary.json`, else the archive's reducer. The reduction's `output-checksums.tsv` must verify and `host-rows.tsv` must identify exactly the accepted attempt groups. LIKE lifecycle comes from baseline. |
| Language | Complete lifecycle and bulk plans. Each export matches its plan, the units the plan froze, accepted group receipts, instance types, row ownership and export digests. Keep `accepted-units.tsv` and `semantic-rejections.tsv` beside each export. |
| Both | No semantic rejection. Verify R8i and R9g coverage, memory modes, independent instances, paired operations, build provenance and checksums. |

The baseline reduction's `summary.json` determines which source was measured.

- A nonempty `release_version` must match the version in `campaign-paths.json`
  and requires proof of the published JAR. The release manifest supplies
  the source commit, engine tree and artifact
  checksum. Language hosts must carry matching release receipts.
- An empty `release_version` requires a candidate build with no recorded
  release metadata. The baseline collector identifies the measured source.
  The paths file still names the intended release version.

[estimates.py](analysis/estimates.py) requires `meanNs` and `epochMeansNs`
for each side on each compared host. If missing, reduce again from raw
evidence. Preserve nonnumeric incompatibilities and timeouts. Verification
failures block publication.

### Targeted remeasurement

Only a preliminary report can replace rows with a later candidate's results
for the same release. Add these options to the capture command.

| Option | Input |
|---|---|
| `--targeted-remeasure` | Second paths file. Include at least one language plan. It may select cases. Several exports of one suite, each from its own campaign, may share the work if each comparison comes from one export. `baseline.shards` selects baseline shards and defaults to all. Include lifecycle inputs for Trino operations. |
| `--replaced-rows` | TSV with `id`, `language`, `platform` and `memoryMode`. Each key must occur in both campaigns. |
| `--control-rows` | Optional TSV with the same columns for measured controls whose base results stay in place. |

List each remeasured key exactly once across the two TSVs. The new
collectors must all identify one new build. Keep case definitions and
nonmeasurement fields unchanged. Replace entire
[comparison groups](scripts/language_data.py) together, including specialized
variants, literal-probe distributions, filtered and loop application rows,
and paired single-use and reused operations.

Require three independent hosts per row. Replacements use different hosts
from their originals. `sources` keeps the base identity. Each replacement
records `measurementSource`, naming the campaign that measured it, and
`originalResult`. Rows the report compares come from one campaign.
`provenance.targetedRemeasure.campaignIds` lists the replacements' campaigns. The published
`provenance.targetedRemeasure.replacedRowKeys` lists only visible replacements.
If all replacements are hidden, the publication identifies the base build alone.

### Publication and site files

- `publicationScope` records the policy, `completeCampaignRows`,
  `publishedRows`, `excludedCampaignRows` and private index path. Import
  rejects hidden rows under the current policy. Frozen publications keep
  their own inventory and validation rules.
- A released JAR publishes as `Regulator <version> results`. Candidate builds
  publish as `Regulator <version> preliminary results` with
  `publication.sourcePolicy` set to `candidate-build` or
  `mixed-development-revisions`. A preliminary import cannot supersede a
  released-artifact report for the same version.
- [report_data.py](scripts/report_data.py) accepts JSON or gzip JSON. It
  hashes the uncompressed encoding, writes gzip with a fixed timestamp
  and rejects files of 50 MiB or larger. Import makes the new file current
  in the schema 1 manifest and replaces any entry for the same candidate.
  Archive the exact bytes, manifest entry and SHA-256 before removing a
  snapshot. Keep exploratory builds private.
- [build.mjs](scripts/build.mjs) includes the versioned public captures and
  builds the current selection pages and `full-results-*.json.gz` download.
  Each page must stay under 1,100,000 bytes uncompressed and 210,000 bytes
  gzipped. The [site tests](scripts/test-site-data.mjs) compare the compact
  pages and download with the publication. Keep the versioned capture as
  the source for future builds.
