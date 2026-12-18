# Verifying language comparisons

Use [How we measure](HOW_WE_MEASURE.md#what-the-clock-includes) for the
comparator and input representation for each language and the possible
results for each engine pair.
The [qualification plan](QUALIFICATION_PLAN.md) defines the release campaign.
Pin each comparator and toolchain, including the exact JDK build.

## Shared regex workload

Give each logical case a stable ID, corpus, operation, required output and
normalized expected result. Record each language's mapping in the manifest.
Keep LIKE outside the shared regex registry. For Trino-specific operations,
use the [Slice output contract](METHODOLOGY.md#comparison-contracts).

For a translation, record the source and translated patterns, reason and
verifier. Preserve the match sequence, boundaries, captures and output that
the operation requests. Check character classes even when the pattern text
is unchanged. RE2's `\s` excludes vertical tab, while Rust, Java and Trino
include it. Check that frozen inputs for identical `\s` or `\S` mappings
contain no vertical tabs.

The [mapping rules](../../tools/re2-benchmark/language/mappings.py) spell out
RE2's ASCII classes for `\d` and `\s` where Unicode mode would widen them.
This covers the Rust and Java bibleref cases and the Rust `trinoPhone` and
`whitespace` lifecycle cases. Unicode-off bulk cases keep their classes.
Preserve byte-oriented semantics where supported. Mark an unrepresentable case
`not-compatible` with a reason. Never replace malformed input to get a timing.

## Lifecycle measurements

Record each engine's matcher construction and reset policy. Keep the input
rotation and result demand the same for single use and reuse. Time input
conversion only in a separate diagnostic. Follow the
[harness protocol](METHODOLOGY.md#harness-protocol) for timed work.

## Result states

Freeze the time limit for each workload class and phase before collection.
Isolate timeout attempts in separate processes. For a reproducible timeout,
record the phase and limit as `did-not-finish`. An incompatible mapping has
no timed comparison.
A `verification-failed` result stops the comparison. Correct the engine,
translation, expected result or harness before publishing. Reject any report
with an unexplained missing row.

## Verification gate

Complete these checks before timing.

1. discover every manifest row and reject duplicate or missing logical IDs
2. classify every engine mapping as identical, translated, or not compatible
3. run each compatible pattern and operation through both engines, recording a
   reproducible `did-not-finish` receipt when the predeclared limit is exceeded
4. normalize boolean results, match counts, boundaries, captures, replacements,
   splits, and errors into a comparator-neutral receipt
5. verify identical pattern and input bytes where the APIs permit them,
   and equivalent text or verified translations where
   [representations differ](HOW_WE_MEASURE.md#what-the-clock-includes)
6. verify result consumption and route parameters for every timed method
7. run timeout calibration separately from the measured campaign

The final manifest and verification receipts are immutable campaign inputs.
Changing a translation, expected result, timeout, operation contract, or
comparator version creates a new campaign identity.

## Collection implementation

The [language collector](../../tools/re2-benchmark/language/README.md)
documents the workloads, the Rebar registry and its translations,
verification, timeout receipts, AWS dispatch, restarts, and aggregation.
Language suites run separately from the baseline shards. Both are required.
