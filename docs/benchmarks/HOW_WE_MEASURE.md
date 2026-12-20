# How we measure Regulator

The [README summary](../../README.md#performance) compares public operations
on prepared inputs with a pattern you reuse. If you compile a pattern for
each input, start with the lifecycle table in the
[interactive report](https://airlift.github.io/regulator/benchmarks/).

For example, on AWS R9g (Graviton5) with native access enabled,
Regulator takes longer than JDK `Pattern` to compile
`unicodeLetters` and test one input for a match. With the pattern warmed up
and reused, Regulator takes less time per test. Both results appear on the
[Java regex page](https://airlift.github.io/regulator/benchmarks/#language=java&cpu=r9g&memory=native).
Only the reused comparison enters the summary.

## What the clock includes

Each pair of engines performs corresponding public operations. The harness
prepares each library's input representation before timing. For example, the
JDK receives a Java `String` even if your application would first have to
decode UTF-8. The timings include work the operation itself requires, such as
resetting a matcher, collecting captures or constructing a replacement.

| Regulator API | Compared with | Input to the other library |
|---|---|---|
| `RustRegexp` | Rust `regex` crate | The same bytes as `str` or through the bytes API |
| `Re2` | Native RE2 | The same bytes |
| `JavaRegexp` | JDK `Pattern` | The same text in a UTF-16 `String` |
| `TrinoRegexp` | Joni as pinned by Trino | The same UTF-8 bytes |
| `TrinoLikePattern` | Trino `LikeMatcher` | UTF-8 input bytes and a `String` pattern |

Regulator receives patterns and inputs as `Slice` values. For bulk workloads
that turn Unicode off or have invalid UTF-8 input, the Rust comparison uses
Regulator's byte mode and the crate's bytes API. Otherwise the crate receives
text validated before timing. The Trino comparisons exclude the SQL wrapper;
for example, the Joni adapter returns lists of `Slice` values for `split` and
`extractAll` so both sides construct the same kind of output.

The regex languages share workloads where their semantics overlap. A mapping
is **identical** when it keeps the source pattern or **translated** when it
rewrites the pattern to preserve the required results. For example, the Rust
version of `wild/bibleref/short` spells out the ASCII classes for `\d` and
`\s` that Unicode matching would broaden. Each mapping applies only to the
specified input and operation.

| Result | Meaning |
|---|---|
| Compared | The results agree and both engines finished. |
| Not compatible | The comparison cannot preserve the operation or input, as when malformed UTF-8 cannot be represented by a JDK string. |
| Did not finish | A compatible case repeatedly exceeded the time limit for compilation or execution. |

Backtracking engines such as JDK `Pattern` and Joni can time out on compatible
adversarial inputs; that is reported as `Did not finish`, not as a language
incompatibility. When only one engine finishes on every host, the report
shows the median of its host medians without a ratio. Expand the row for
the reason. A verification failure blocks publication.

Each engine uses its default memory limits unless the row shows a memory
budget. That budget applies to compilation and execution for each engine
with a limit. The limits cover different resources: for example, Rust's
`regex` crate gives the compiled program and each lazy deterministic finite
automaton (DFA) cache the full budget. See
[Memory budgets](METHODOLOGY.md#memory-budgets) for the exact settings.

## Platforms and memory modes

The default view and the README summary use AWS R9g (Graviton5) with native
memory access enabled. Select R8i (Intel) in the report to see the other
platform. The report also names the exact JDK build, because JDK `Pattern`
and its Unicode data come from that JDK.

With native access, eligible DFAs can store an optional table of transition
pointers off heap. **Pure Java** uses a Java array for that table. The other
transition tables stay on the heap in both modes. Both modes enable the Java
Vector API. LIKE has no native memory route, so both views show the same
measurements.

## How to read the README

The summary keeps two workload groups separate.

- **Everyday expressions** use a warmed pattern on a rotation of short and
  medium inputs. The regex summary includes `contains` (is there a match?)
  and `count` (how many matches?). The report also shows `find`, which
  returns the first match's bounds, without including it in the summary.
  For LIKE, the Everyday expressions column counts warmed whole-input
  matches with both settings of Trino's DFA optimization where applicable.
  It excludes the `ORDERED_DENSE_FALSE` stress case.
- **Text processing** measures work over a corpus, such as searching lines
  in a log, summing match lengths or counting participating capture groups.
  LIKE has no text-processing suite.

For each eligible row, divide Regulator's mean time by the other library's
mean time. Each summary cell is the **geometric mean of those ratios**.
A ratio below 1 favors Regulator; to express a speedup, the README takes
the reciprocal. Each eligible row has equal weight, so a workload family
(a group of related cases) contributes more when it has more eligible rows.
The calculation never pools raw timing repetitions across workloads.

The summary uses the report's grouping and checks for equivalent work. It
includes completed comparisons even when they carry timing warnings, and
excludes incompatible cases and timeouts.

The separate language comparison in the README divides Regulator's time in
each regex language by Regulator's own Rust time on the same case and
operation. For both platforms, the everyday table shows the geometric mean
and the 10th–90th percentile range across workloads. The text-processing
comparison uses R9g. Both use native access.

## Where Regulator loses

A summary ratio describes this benchmark collection; it cannot predict total
time saved in an application with a different mix of calls or patterns.
Regulator can lose in several common situations:

- **Single-use and short-lived patterns.** Compilation costs more than in
  backtracking engines on some patterns. On R9g with native access,
  `unicodeLetters` is slower than JDK `Pattern` for a single use even though
  it is faster once reused.
- **Some reused operations.** On R9g with native access, the Rust `regex`
  crate finds the first match's bounds faster for `logLevel` (shown in the
  report, outside the README summary) and counts captures faster for
  `wild/bibleref/short` (included in the text-processing summary).
- **Text that starts as Java `String`.** Regulator operates on UTF-8 `Slice`
  bytes, and input conversion is outside these timings. If your application
  holds UTF-16 `String` values and has to encode them before matching, that
  conversion cost is not reflected in the JDK comparison.

See [Where Regulator does not win](../WHY_FAST.md#where-regulator-does-not-win)
for more examples and their measured costs.

## Other comparisons in the report

**Pattern lifecycle** pairs single use (compile and run once) with multi-use
(time per operation on a warmed pattern). For regexes, **Break-even uses**
estimates how many uses Regulator needs to catch up. If it starts behind,
divide the first-use deficit by the saving per additional use, round up and
add the first use. Without a per-use saving, Regulator cannot catch up.
If its first use takes no longer than the other library's, the table shows
`first use` even when later uses can put it behind. Hover over the cell for the reason.

The report withholds the estimate if either phase lacks a comparison,
measures different work, has a ratio interval that includes 1 or has a
timing warning without an interval.

The **Compiled patterns** table compares Regulator's
[default interpreted form](../reference/REGULATOR_API.md#generated-bytecode)
with pattern-specific bytecode generated by enabling `setGenerateBytecode`.
Each pattern runs in its own JVM, and the benchmark binds each generated
pattern as a constant at its call site, as a query engine such as Trino
binds a constant pattern. That favorable shape lets the JIT inline the
generated code. Both measurements exclude pattern construction and code
generation. The report divides the compiled pattern's ratio against the
other library by the interpreter's ratio against that library to account
for differences between hosts. Dividing opposite endpoints
of the two intervals gives a conservative range for this gain without a
calibrated confidence level.

The **Trino regex operations** table measures complete calls such as finding
the third match, extracting all matches, splitting and replacing by template
or callback. These rows are separate from the shared everyday cases.

The **Applications** table measures building a user-agent parser or parsing
all the user agents in a test file from the uap-core rule set. The first
matching rule supplies the fields. Regulator groups each section's rules
into a filtered collection. Its literal prefilter skips rules that cannot
match the text. The comparators are native `FilteredRE2`, the Rust
`regex-filtered` crate and loops over JDK `Pattern` or Joni rules. The
Regulator loop rows on the Java and Trino pages disable the prefilter as
a control. Each operation runs on
two [rule sets](WORKLOAD_ORGANIZATION.md#applications) (as written and
simplified), with build time reported separately from parse time.

**Adversarial and stress workloads** include pathological inputs and synthetic
tests. They are not representative of typical application work and are meant
to be read individually. The README summary excludes stress tests,
applications, generated-code comparisons and Trino-specific regex operations.

## Timing and uncertainty

JMH times Java operations and Google Benchmark times native comparators.
For everyday regex operations, each side visits the same inputs in order,
consumes each result and reports time per input. The harness overhead table
shows what a null call that only returns the input length costs.

Each completed comparison estimates mean time per operation. The mean
includes recurring work, such as garbage collection, that a median can hide.
The calculation averages measured iterations within a process, process
means within a host and host means with equal weight. It divides the two
engine means to get the row ratio. The time difference (Δ) is
Regulator's time minus the other library's time.

Each comparison starts on three independent AWS instances per platform,
with both engines measured on each host. For the baseline suites (Trino
operations, LIKE, compiled patterns and applications), a
[host check](METHODOLOGY.md#host-check) excludes slow or noisy hosts and
those with excessive hypervisor CPU steal. Exclusions or unstable ratios
can trigger confirmation on a fourth instance. The estimate includes every
usable pair, sometimes all four.

The approximate 95% intervals use 4,000 reproducible bootstrap draws. Each
draw keeps the engines paired when resampling hosts, then resamples whole
processes within each selected host. Repetitions in one native process stay
together. The intervals describe uncertainty in the means and their ratio.
Individual runs can vary more, and a few hosts cannot capture every machine
or compiler state.

- **No clear difference** means the ratio interval includes 1. The sample
  cannot establish a direction; the engines could still differ.
- An asterisk (`*`) marks a timing whose interval half-width exceeds 5% of
  that engine's mean. This is an uncertainty annotation, not a failed
  measurement. In a lifecycle cell it can apply to either engine; expand the
  row to see which. The measurement quality panel summarizes this uncertainty
  across distinct timings on the selected page.

## Significance tiers

The symbols also account for the size of the difference. A precisely measured
small difference can still be a tie. The report measures the absolute gap per
input byte for text-processing, literal-probe and stress rows when the byte
count is available. Other rows use the gap per call. On short everyday
inputs, dividing a fixed call cost by the input length would make the same
cost look smaller on longer inputs.

| Symbol | Rule, applied in order |
|---|---|
| ≈ Tie | The ratio interval or the range of host ratios includes 1, the ratio is from 0.95 to 1.05 inclusive, or the gap is under 0.1 ns per byte or 2 ns per call. |
| ▲ Clear win or ▼ clear loss | The gap is at least 0.3 ns per byte or 5 ns per call **and** the ratio is at most 0.8 or at least 1.25. |
| △ Modest win or ▽ modest loss | All remaining comparisons, with the arrow pointing up when Regulator is faster. |

Hover over a tie for the conditions it met. Gains between Regulator variants
use only the ratio and its interval.

In the README, a summary cell labeled “within 2%” has a ratio from 0.98
to 1.02 inclusive. The separate language comparison's “within about 2%”
describes the largest departure from Rust among the everyday geometric
means on either platform, rounded to a whole percent.

## What we publish

**Preliminary results** for Regulator 2.4 measure a build of the candidate
source before release, rather than the published Maven JAR. The label is
intended: the report names the candidate commit, and a campaign measuring
the published JAR would supersede those results. If a later candidate
supplies new measurements for selected rows, the report says so and the
download identifies each row's source.

The [hide list](../../benchmark-report/scripts/publication_data.py) excludes
engine and optimizer probes, synthetic scaling tests and duplicate LIKE
controls. This hides the synthetic Folly and RSC cases with one exception,
the adversarial `imported/rsc/no-exponential`. The report download includes
all published rows, even those without a table entry, such as compile-only
measurements and regex controls with scan plans disabled.

The complete campaign, including hidden rows, raw measurements, failed
attempts and profiles, stays in a private archive. Targeted studies such as
the [1.0 measurement-quality study](MEASUREMENT_QUALITY.md) provide separate
evidence about repeatability and uncertainty.
See the [benchmark index](README.md) for the records and reproduction guides.
