# Regulator benchmarks

## Reading the results

- [How we measure](HOW_WE_MEASURE.md) explains the README summary, pattern
  reuse, comparisons, uncertainty and the symbols in the report.
- The [interactive report](https://airlift.github.io/regulator/benchmarks/)
  shows the current results by language, platform and memory mode. Expand
  individual workloads or download the published data.
- [Versioned report data](../../benchmark-report/data/) includes earlier
  releases. The [manifest](../../benchmark-report/data/manifest.json) identifies
  the current capture.

## Maintaining the benchmarks

- [Investigating Regulator performance](METHODOLOGY.md) covers comparison
  contracts, target hosts, profiling and performance investigations.
- See [workload organization](WORKLOAD_ORGANIZATION.md) to add cases and
  [language comparisons](LANGUAGE_COMPARISON_PLAN.md) to verify them.
- [Benchmark inventory](../../tools/re2-benchmark/baseline/BENCHMARK_INVENTORY.md)
  lists the executable modes and their roles.
- [Qualification plan](QUALIFICATION_PLAN.md) and the
  [AWS guide](../../tools/re2-benchmark/aws/README.md) cover preparing and
  running a release campaign.
- [Report build and publication](../../benchmark-report/README.md) and
  [reproducing timing intervals](../../benchmark-report/analysis/README.md)
  describe how to verify the results.
- [Scan plans](SCAN_PLAN.md) and the [ClickBench diagnostic](CLICKBENCH_REGEXP.md)
  describe specialized matching and its benchmarks.

## Release records

- Regulator 1.0 has a [results write-up](RESULTS_1.0.md),
  [measurement-quality evidence](MEASUREMENT_QUALITY.md) and
  [supporting files](results-1.0/README.md).
- Private archive indexes list checksums and retrieval locations for
  [1.0](results-1.0/raw-archives.json), [2.0](results-2.0/raw-archives.json),
  [2.1](results-2.1/raw-archives.json), [2.2](results-2.2/raw-archives.json),
  [2.3](results-2.3/raw-archives.json) and [2.4](results-2.4/raw-archives.json).
