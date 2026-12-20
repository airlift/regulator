# Regulator Project

Regulator is a high-performance regular-expression engine for Slice. Its core
matching algorithms are a faithful Java port of Google RE2, with separate
frontends for RE2, Trino regular expressions, Java regular expressions, Rust
regular expressions, and Trino SQL LIKE.

## Key Principle

**Follow each language's authority.** RE2 and the shared matching engines follow upstream RE2 by default; the other languages follow the authorities in Language Authorities of `REGULATOR_DECISIONS.md`. When deviating, document in `REGULATOR_DECISIONS.md`.

## Documentation

**Root directory (frequently used):**
- `REGULATOR_DECISIONS.md` -- Language authorities and documented deviations from them

**docs/ directory (reference):**
- `docs/README.md` -- Documentation index and authority rules
- `docs/porting/WORKFLOW.md` -- Development workflow and conventions
- `docs/reference/REGULATOR_API.md` -- Public API, ownership, matching, captures, and resources
- `docs/reference/ENGINE_MAP.md` -- Every engine and kernel, how one is chosen for each operation, and what runs when it declines
- `docs/integrations/TRINO.md` -- Trino compatibility boundary and adoption requirements
- `docs/benchmarks/METHODOLOGY.md` -- Investigating performance gaps, checking equivalent work and profiling
- `docs/benchmarks/QUALIFICATION_PLAN.md` -- Final candidate benchmark plan

## References

ALWAYS SEE:

- `docs/coding-standards.md`
- `docs/testing.md`
- `docs/git.md`
- `docs/MAINTAINING_REGULATOR.md`

## Build & Test

Use the single-module Maven wrapper commands in
[`docs/testing.md`](docs/testing.md) for builds, tests, and benchmark setup.

## Verification

Before considering work complete:

Run checks appropriate to the changed paths as defined in
`docs/MAINTAINING_REGULATOR.md` and `docs/testing.md`. Every commit must build
cleanly and pass its tests.

Machine-specific preferences can be added to `CLAUDE.local.md` or `AGENTS.override.md` (neither checked in).

## Performance Work

Before investigating performance gaps, designing benchmarks, or changing hot
paths, read [`docs/MAINTAINING_REGULATOR.md`](docs/MAINTAINING_REGULATOR.md) for
correctness and qualification gates and
[`docs/benchmarks/METHODOLOGY.md`](docs/benchmarks/METHODOLOGY.md) for comparison
contracts, target-host measurements, and analysis procedures. Check
`REGULATOR_DECISIONS.md` for accepted trade-offs affecting the proposed change.
These project rules apply without requiring any personal agent skills.

Before planning or publishing a release benchmark, also read
[`docs/benchmarks/WORKLOAD_ORGANIZATION.md`](docs/benchmarks/WORKLOAD_ORGANIZATION.md).
The public report and download publish every campaign row except a short,
editable hide list of probes and duplicates. Targeted measurement-quality
evidence and internal diagnostics keep their separate inventories and archives,
and the complete campaign is preserved privately.

## Implementation Standards

- **Public API breaks wait for a major version.** The `pom.xml` version names the next release, and an `X.0-SNAPSHOT` version names a major one, where breaking changes are allowed. Otherwise preserve public API compatibility, and suggest a major version bump for a significant break. A fix that brings a language's behavior in line with its authority, listed under Language Authorities in `REGULATOR_DECISIONS.md`, is a bug fix, not a breaking change, even when it changes public API behavior.
- **Features must be fully implemented.** A fix that only works for one mode (e.g., LATIN1) but not the default mode (UTF-8) is NOT complete. Do not claim something is "fixed" unless it works for all supported configurations.
- **Verify against the actual benchmark.** If a plan targets a specific benchmark, the fix must improve that exact benchmark, not a variant of it.
- **Default mode is UTF-8.** Most patterns compile with UTF-8 encoding by default. Any optimization must work for UTF-8 programs, not just LATIN1.
- **Respect each language's contract.** Follow the per-language authorities in `docs/MAINTAINING_REGULATOR.md`, the language references, and accepted deviations in `REGULATOR_DECISIONS.md`. Fully implement behavior within those contracts. A difficult repair does not authorize adding a new compatibility gap or reopening an accepted difference.
- **Test-first for optimizations.** Before fixing any performance issue:
  1. Write a failing test that demonstrates the problem
  2. Test must directly verify the code path (e.g., sentinel returned), not timing
  3. Base expected behavior on the affected language's authority and accepted decisions; use pinned C++ RE2 goldens for RE2 semantics
  4. Implement the fix
  5. Test must pass - fix is NOT complete until test passes
  See `docs/MAINTAINING_REGULATOR.md` for the correctness and performance gates.
- **Catalog every optimization worth knowing.** An optimization that meets the catalog's bar (a mechanism, with a measured win cited, that someone building another engine would want to know) adds its entry to `docs/reference/OPTIMIZATION_CATALOG.md` in the same change, crediting any earlier source found by a prior-art search, and a change that alters or removes an optimization updates or deletes its entry. Gates, fallbacks, and variants extend the entry they serve; defaults, budgets, limits, and other configuration go in `docs/reference/REGULATOR_API.md`; minor techniques get no entry. See Release and measurement policy in `docs/MAINTAINING_REGULATOR.md`.
- **Keep the engine map with route changes.** A change that adds, removes, or reorders a route, or changes when one is chosen, what bounds it, or what runs when it declines, updates `docs/reference/ENGINE_MAP.md` in the same change.

## Upstream Source

- Pinned commit: `972a15cedd008d846f1a39b2e88ce48d7f166cbd`
- Reproducible fetch/build: `tools/re2-golden/build.sh`
- Fetched source location: `target/re2-golden-dependencies/re2/`
