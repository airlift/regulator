# Benchmark workload organization

Classify workloads by what they measure, not by whether Regulator wins. Keep
ordinary application work separate from stress tests and engine diagnostics.

The report uses language as its top-level navigation, as defined in
[`LANGUAGE_COMPARISON_PLAN.md`](LANGUAGE_COMPARISON_PLAN.md). Each regex page
compares Regulator with the corresponding library: the Rust `regex` crate,
native RE2, JDK `Pattern`, or Trino's Joni. LIKE has its own page against Trino
SQL LIKE. The workload groups below have separate weighting and summary rules
within each language.

## Questions answered separately

The benchmark data has seven workload populations. They are never combined
into a row-count-weighted overall score.

| Population | Purpose | Comparators | Headline use |
|---|---|---|---|
| Application-shaped scalar operations | Reused patterns applied to changing, short and medium inputs | The `regex` crate, native RE2, JDK `Pattern`, or Joni for the selected language; Joni for additional Trino operations | Primary everyday view |
| Compiled patterns | Representative patterns uncompiled and compiled, as warmed steady-state operations; Rust, RE2, Java, Trino regex, and LIKE today | The page comparator: the `regex` crate for Rust, native RE2 for RE2, JDK `Pattern` for Java, Joni for Trino regex, Trino SQL LIKE for LIKE | Separate report section; excluded from headlines |
| Applications | One application's whole rule collection: uap-core's user-agent rules parsing uap-core's test user agents, and building each section's parser | Each library as its users run the rules: FilteredRE2 with an atom set for RE2, the `regex-filtered` crate for Rust, a JDK `Pattern` loop for Java, a Joni loop for Trino regex | Separate report section; excluded from headlines |
| Bulk text search | Whole files, books, source trees, dictionaries, and large logs | The `regex` crate, native RE2, JDK `Pattern`, or Joni for the selected language, where supported | Separate throughput view |
| Compilation | Cold and repeated pattern compilation | Comparator for the pattern language | Integrated lifecycle view; compile-only data in raw downloads |
| Literal-probe distributions | One literal counted over a pinned corpus with Regulator's default and a corpus-matched byte-frequency distribution | The `regex` crate, native RE2, JDK `Pattern`, or Joni for the selected regex language | Separate report section; excluded from headlines |
| User-relevant adversarial and stress | Pathological inputs, reported failures, quadratic cases, and resource pressure that users can encounter | Applicable public APIs | Folded report section; excluded from headlines |

Internal route probes, compiler experiments, synthetic scaling sweeps, memory
censuses, and capacity checks are diagnostic evidence rather than an eighth
publication population. Run them only when a qualification result or an
explicit investigation requires them. Give that work its own frozen inventory,
budget, and archive; do not make it part of every release campaign.

Trino SQL LIKE remains a separate Trino-specific population. It compares
Regulator with Trino's optimized and reference LIKE implementations and does
not participate in regular-expression summaries.

The LIKE lifecycle view compares against Trino `LikeMatcher`. Its `optimize`
argument permits DFA execution for eligible patterns; it is not a lifecycle
selector. Those patterns have adjacent DFA-enabled and disabled rows. Each row
uses the same setting for single use, which measures construction plus first
match, and multi-use, which measures warmed reuse. Patterns that cannot use the
DFA optimization are not duplicated.

## Application-shaped scalar operations

An application-shaped workload compiles one pattern and applies it to a frozen
rotation of independent Slice values. It must not repeatedly benchmark one
unchanging haystack. Each workload records:

- a stable identifier and workload family
- the source and license or an explicit `designed-control` origin
- exact pattern and input bytes
- input byte-length distribution and nonzero-Slice-offset coverage
- observed no-match, one-match, and repeated-match counts
- ASCII, Latin-1, or multi-byte UTF-8 content
- the operations and engines with equivalent semantics
- a checksum over inputs and normalized operation results

The suite models application operations, not a measured production distribution.
Its match rates, value sizes, and pattern mix are design choices, not claims
about Trino deployments. Production telemetry may later supply weights without
changing the underlying cases.

The shared everyday suite measures contains, count, and the first match's
bounds (find) against each regex language's comparator, using a common logical workload and an explicit input
and output-consumption contract. Regulator receives Slice inputs; JDK `Pattern`
receives prepared Java strings with input conversion outside timing.

The additional Trino operation intersection covers contains, count, first or
Nth position, extract, extract-all, split, template replacement, and lambda
replacement.
Trino benchmark cases may be translated into this suite when Regulator and
Joni implement equivalent semantics. The manifest records the exact Trino
commit and source case. A case that cannot be translated without changing its
meaning is excluded with a reason; it is not converted into a performance
failure. The `googlebotLine` workload's inputs are lines 24 to 31 of the
`apache_logs` sample in elastic/examples at commit 6d86454e, the eight lines
ending at the first one that holds Googlebot, used under the Apache-2.0 license;
[`THIRD-PARTY-NOTICES.md`](../../src/test/resources/io/airlift/regulator/THIRD-PARTY-NOTICES.md)
carries their notice.

The additional Trino operations compare only against Joni. Native RE2 has no
identical Slice-list, SQL-position, split, or lambda-replacement API. The shared
everyday suite and RE2 bulk workloads provide native RE2 comparisons without
inventing a C++ facade for Trino-specific operations.

### Compiled patterns

Specialized-pattern workloads show what the opt-in compiler does for
representative patterns that get a scan plan. Uncompiled is the default: the
compile turns an eligible pattern into a scan plan and interprets it; code calls
it the interpreter. Compiled is the opt-in compiler, enabled with
`setGenerateBytecode`, which turns that plan into bytecode generated for the
pattern; code and benchmark names call it generated. Each workload measures one
ordinary operation uncompiled and compiled beside the page's comparator. The
uncompiled pattern makes the public call; the compiled pattern is
[const-bound](SCAN_PLAN.md#benchmarks) the way an engine like Trino binds it,
the best case such an engine sees. Each pattern runs in its own JVM, so no call
site sees another pattern. The page compares uncompiled with the comparator,
compiled with uncompiled, and compiled with the comparator.

The regex shards also measure the regular engine, Regulator with scan plans
off. Its rows stay in the page data and downloads, but the page shows neither
them nor any gain computed against them. LIKE has no regular-engine variant.

The regex languages share the Trino workloads. Each language applies a
workload's operation through its own public API, and its comparator applies it
through the comparator's nearest public call, in its own process on the same
host:

- RE2's `replace` and `extract` are `replaceAll` and `extract` with the
  rewrite `\N` of the workload's group, and its `extractAll` collects the group
  of every match from one reused matcher. Native RE2 times `GlobalReplace`,
  `Extract`, and a `Match` loop. `GlobalReplace` rewrites its string in place,
  so native RE2 copies every source before the call, even one that does not
  match; Regulator returns such a source unchanged. Native RE2 records no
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

Case `rust-specialized/<workload>` is the uncompiled pattern for Rust,
`re2-specialized/<workload>` for RE2, `java-specialized/<workload>` for Java,
`trino-specialized/<workload>` for Trino regex, and
`trino-like-specialized/<workload>` for LIKE. Appending `/generated` gives the compiled pattern, and
`/regular-engine`, where measured, the regular engine.

This population answers what a pattern gains from the opt-in compiler and how
both forms compare. It reports warmed steady-state operations only;
compile and generation costs are not part of it. These rows carry their own
`specialized-patterns` population and never enter a headline summary. Rust,
RE2, Java, Trino regex, and LIKE have them today. `COMPARATOR_LANGUAGES` in
`benchmark-report/scripts/baseline_data.py` maps each comparator a catalog row
can name to its language page, so another workload for these languages needs
no report change: it adds its catalog rows to `specialized-patterns.tsv`, with
the comparator and case prefix, and its inputs and benchmark methods. A
language the report does not yet map needs its comparator added to
`COMPARATOR_LANGUAGES` as well, and the campaign code that measures it: a
benchmark class, its suite in `generate-manifest.py`, its shards in
`shards.tsv` and `shard-dispatch.tsv`, and, for a comparator `run-shard.sh`
does not yet run, a branch of the `specialized-patterns` handler. A new
comparator also needs:

- its system in `COMPARATOR_SYSTEMS` of
  `tools/re2-benchmark/baseline/row_protocol.py`, and in `NATIVE_SYSTEMS` or
  `FORKED_SYSTEMS` there, which set its rows' execution kind for both
  `generate-manifest.py` and `run-shard.sh`;
- if it is native, a case in the comparator switch of
  `SpecializedPatternNativeInputs`, and the runner's operations.

A new workload or language then reruns `generate-manifest.py`, which writes
both `rows.tsv` and its `rows.sha256` checksum, and updates the row and shard
counts in `validate-manifest.py` and the `--expected-manifest-rows` default of
`aggregate_results.py` by hand. The rows' protocols and work units are
generated when the candidate is frozen.

## Applications

Application rows run one application's whole rule collection. They use the
`user_agent_parsers` and `os_parsers` sections of `regexes.yaml` in
ua-parser/uap-core at commit 73e7340c, used under the Apache-2.0 license;
[`uap-core/README.md`](../../src/test/resources/io/airlift/regulator/uap-core/README.md)
carries their notice. Every engine parses a text the same way: the rules are
tried in order, the first whose expression finds a match fills the result
fields through its replacements, and a text no rule matches parses as `Other`.
Each language has five operations: a browser parse of every user agent in
uap-core's `tests/test_ua.yaml`, an OS parse of every user agent in
`tests/test_os.yaml`, an OS parse of the browser test user agents, as a full
parse runs the OS rules, and building each section's parser from its rules.
Each operation runs over two rule sets, both from a port of uap-rust's rewrite,
adapted so every engine accepts them. The rules as written are uap-core's with
`\d`, `\w`, `\D` and `\W` spelled as ASCII classes, and `\d` and `\w` as bare
ranges inside a class, where uap-rust nests a class. uap-core means these
classes as ASCII, as RE2, Java and Trino regex read them; Rust regex reads them
as Unicode, which would compile different and much larger rules. The simplified
rules also make long bounded repeats unbounded, completing uap-rust's rewrite.
Both keep `\s` and `\b` as written, as uap-rust does.

Regulator runs each section as one filtered collection, whose literal
prefilter skips the rules a text cannot match. Each comparator uses its
library the way its own users do, over the same rules: the `regex-filtered`
crate gets uap-rust's whole rewrite in the simplified rules, and only its ASCII
classes, with bounded repeats kept, in the rules as written. A library with a
grouped, prefiltered approach uses it, and a library without one runs a plain
loop over the rules.

- RE2 compares with native `FilteredRE2` behind an atom set, as RE2's Python
  binding builds one, at the RE2 pin in `comparators.tsv`.
- Rust compares with the `regex-filtered` crate, which uap-rust uses, at its
  own `rust-regex-filtered` pin.
- Java compares with a loop of JDK `Pattern`s, as uap-java runs the rules.
- Trino regex compares with a loop of Joni, each rule compiled as pinned Trino
  compiles it, as Trino runs a regexp.

Java and Trino regex also measure a Regulator first-match loop over the same
rules, a direct-capture baseline that shows what the filtered collection saves:
each rule runs its capture search in turn, without the prefilter or the
collection's find before capturing a start-anchored candidate. It compares with
the same comparator measurement. Each comparator's parse of every text must equal
Regulator's byte for byte before its own timings are collected, and the gate
tests check Regulator's parses against uap-core's expected fields.

Case `uap-core/<rule-set>/<operation>` is the filtered collection and
`uap-core/<rule-set>/<operation>/loop` the control. These rows carry their own
`applications` population and never enter a headline summary. Each row runs in
its own JVM and its comparator in its own process, like a compiled pattern.
`UAP_CORE_SUITES` in `generate-manifest.py` lists the suites, and the
`uap-core` handler of `run-shard.sh` runs the `re2-uap-core`, `rust-uap-core`,
`java-uap-core`, and `trino-uap-core` shards.

## Bulk text search

Rebar workloads over books, source code, dictionaries, and production-derived
corpora answer whole-corpus throughput questions, not scalar SQL-value latency
questions. Ordinary document searches, tokenization, and log parsing appear in
the report's text processing section. Synthetic inputs such as exhaustive
Unicode code-point sequences belong in adversarial and stress results.

The pinned Rebar definitions and expected results remain unchanged. The
checked-in taxonomy rules classify every curated and extended workload before
measurement. Exhaustiveness and uniqueness are tested so a new Rebar case
cannot silently inherit a headline role.

A separate checksummed Joni applicability ledger classifies every Rebar
workload/model identity as compatible or not compatible. Compatible rows
receive same-host measurements; a row that exceeds the semantic timeout is
reported as a runtime `did-not-finish` outcome. Neither incompatibility nor a
timeout manufactures a numeric comparison.

### Literal-probe distributions

Literal-probe workloads show what a caller gains by describing its input's
byte frequencies. Each counts every match of one literal over a pinned,
checksummed corpus twice: once with Regulator's default uniform distribution
and once with a distribution matched to the corpus, either a preset or one
learned from separate sample lines of the same kind of log. The `regex` crate,
native RE2, JDK Pattern, and Joni have no such option and run unchanged
against both. The learned distribution is built during benchmark setup, outside
timing.

These rows carry their own `literal-probe` population. They are a small,
deliberately chosen set rather than a sample of bulk text, so they never enter
the text-processing summary. LIKE has no byte-frequency option and no
literal-probe rows.

## Adversarial workloads and internal diagnostics

The public adversarial and stress population contains cases that help users
understand behavior they may encounter, even when the input is deliberately
pathological. Examples include reported regressions, ReDoS-shaped inputs,
quadratic replacement cases, and bounded cache pressure exercised through a
public API.

The internal diagnostic inventory includes:

- optimizer and engine-route probes
- synthetic RSC and Folly cases, apart from the public ReDoS-shaped
  `imported/rsc/no-exponential`
- fixed-size and parameterized scaling sweeps
- compiler, cache, memory, concurrency, and fallback probes
- generated-code investigations

Public adversarial and stress results remain visible in folded sections.
Internal diagnostics stay in the private evidence archive and are absent from
the public report and its download. Neither population's count, median, nor
direction changes an everyday or bulk-text summary.

`BenchmarkUapCore` runs the uap-core sections of the
[applications](#applications) through the steps of Regulator's `FilteredRe2`
and `Re2Set`, the atom search, the candidate rules, and the full parse, over
the same user agents and a synthetic corpus of atom fragments. It compares no
outside library, so it is diagnostic evidence, not a publication row.

Classify by purpose. The public report publishes every campaign row except a
short hide list in `benchmark-report/scripts/publication_data.py`. Hide
optimizer, engine, and synthetic-scaling probes, except
`imported/rsc/no-exponential`. Also hide LIKE controls that duplicate public
rows. A reviewed change to that list publishes or hides a workload, based on
whether it represents user work.

## Reporting and weighting

Rows retain their workload identity, operation, source, and comparator. The
report identifies which engine is incompatible, or which did not finish, and
places the explanation in the row details. Neither status is a numeric loss.

Within each regex language page, report in this order:

1. application-shaped scalar operations
2. compiled patterns where measured
3. integrated single-use and multi-use pattern lifecycle
4. Trino-specific operations where available
5. applications
6. text processing workloads
7. literal-probe distributions
8. folded adversarial and synthetic stress workloads

LIKE has its own integrated lifecycle table, preceded by compiled patterns
where measured. Put ordinary prefix, suffix, exact, and contains shapes first
and dense-false stress last, keeping DFA variants adjacent. Compile-only rows
remain in the public download rather than a separate table.

Each literal-probe row pairs the default and tuned measurements of one
workload. It shows both ratios against the comparator and the
tuned-versus-default ratio, computed by dividing those two comparator-relative
ratios so that differences between the hosts that measured them cancel. Its
interval divides the far ends of the two ratio intervals, so a gain that
neither interval clearly supports reads as no clear difference.

Each compiled-pattern row pairs the uncompiled and compiled variants of one
pattern and operation. It shows both times, both ratios against the comparator,
and the compiled gain over uncompiled, computed and bounded like a
literal-probe gain from the host-paired warnings of those two variants. Every
language, LIKE included, gets the same columns.

Display grouping follows the workload's purpose, not its timing or source
directory. Reviewed display exceptions do not alter recorded populations or
measurements; the renderer and its tests define those exceptions.

The README shows separate everyday-expression and text-processing summaries for
R9g with native access enabled, or C9g for the preliminary 1.0 capture. It uses
the dashboard's classification and equivalent-work checks, then computes the
geometric mean of the eligible row candidate/comparator time ratios. Each row
has equal weight. Family and collection labels do not change that weight;
families with more eligible rows contribute more to the summary. This describes
the benchmark collection, not an application workload distribution or total
elapsed time saved.

Each row keeps its existing aggregation of paired-host measurements. Do not
pool raw timing repetitions across workloads. Compute the geometric mean in
log space to avoid overflow and underflow. Only completed, comparable results
contribute; a timeout never becomes a numeric speedup. Timing variation and
host disagreement do not invalidate otherwise comparable measurements, so
those row ratios remain eligible. Individual report rows retain their warnings;
the aggregate is not a claim that every workload wins on every host.

Everyday regex summaries use reused contains and count; the everyday section
also shows find, which no summary includes. The LIKE summary uses
warmed matches, including both measured DFA settings where applicable, but
excludes the dense-false stress case. DFA-enabled and disabled rows each
contribute one ratio, just like other eligible rows.
LIKE has no separate text-processing suite. Its text-processing cell shows a dash.
Compilation and diagnostics have no headline aggregate.

## Evidence gate

Before an AWS measurement campaign:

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

## Release evidence tiers

A release keeps three deliberately separate artifacts:

1. The public report and public download publish every campaign row except
   the rows on the hide list. The download has the same rows as the report
   data, including rows the page layout omits; it does not contain the hidden
   campaign rows.
2. Measurement-quality evidence supports statements about uncertainty,
   repeatability, and platform controls. Keep it narrowly scoped to the claims
   it tests and link the resulting assessment from the report.
3. The private campaign archive preserves internal diagnostics, failed and
   superseded attempts, raw process data, profiles, receipts, and the complete
   capture needed for later audit.

The publication generator drops the hidden rows from the complete capture
before import, and validation rejects a publication that contains one. The
public download is a reproducible user-facing data product while the private
archive preserves the complete campaign and the broader investigation record.
