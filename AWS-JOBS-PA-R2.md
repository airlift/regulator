# AWS timing round PA-R2: confirm the reviewed prefilter tree against #291 as timed

Written 2026-12-03 PST on dain-1. **Every prediction, "wrong if" line, and decision rule below was written before anything ran.** Nothing was timed on dain-1 or the Mac; the dain-1 numbers quoted are allocation counts (ThreadMXBean), not time.

**Proposed guard cap: $0.15** (estimate about $0.07, PA-R1's 252 forks cost $0.065).

## Why

PA-R1 timed #291 as submitted (H = `7dc15d941`), and every number in the drafted PR body and replies comes from it. Both reviews then changed match-time code in `PrefilterTree` and `FilteredRe2`:
- the single-atom route is gone, so calls that find exactly one atom take the atom-only or tree route;
- the matched-entry set picks the bitset at equal size (`>=` where it was `>`), and its expected-size caps moved to the callers (allocation unchanged, per the polish repair audit);
- the compiled tree keeps a boolean for byte counters instead of the widest AND's child count, and the flat counter size is a method;
- the result-merge and finish helpers derive lengths from their arrays, and a few guards were removed;
- the builder hands out its atom list as a view, so `FilteredRe2` copies each atom once.

This round re-measures the head (F) against main (A) and #291 as timed (H), so the published numbers come from the code that ships.

## Legs

See `R2-LEGS.tsv`.

| Leg | Commit | Branch |
|---|---|---|
| A | `8b551e355d3fbcfaade991d4c555df322aefc293` | ancestor of F |
| F | `bc7e17feffd22ad9626aaa1e83182bfe2904d79a` | `user/dain/prefilter-allocation` |
| H | `7dc15d941528d3fdfe1b2015348ddf9a7128eab0` | `user/dain/prefilter-allocation-pa-r1-h` (pushed for this round; same commit as PA-R1's H) |

- `git diff origin/main A -- src/main` is empty. A's `src/main` and `pom.xml` are identical to PA-R1's A (`2a141519e`).
- `git diff H F -- src/main` touches only `PrefilterTree.java` and `FilteredRe2.java`.
- The benchmark classes (`BenchmarkUapCore`, `BenchmarkPatternCollections`, `TestingUapCoreParser`) are identical in all three legs apart from one doc comment in `BenchmarkUapCore`.
- Checked on dain-1 (no timing): F passes `TestFilteredRe2`, `TestRetainedSize`, and `TestBenchmarkUapCore` and the module's static checks; A test-compiles, and its changes since PA-R1's A are tests, docs, tools and one benchmark comment; H passed them for PA-R1. The polish repair audit found F's candidates identical to main's on 422,654 queries.

## Conventions

Unchanged from PA-R1 (`AWS-JOBS-PA-R1.md`), with leg S replaced by F:
- Temurin 25.0.4+7, native mode, the UAP-1 template's JVM flags.
- Each class's JMH warmup and measurement defaults (`BenchmarkUapCore` 10 × 1 s + 7 × 1 s; `BenchmarkPatternCollections` 10 × 1 s + 10 × 1 s).
- One fork per JMH invocation (`-f 1`), legs interleaved fork by fork on the same host, rotating A F H, F H A, H A F. Jars at paths of equal length.
- `-prof gc` on every fork; record `gc.alloc.rate.norm` (B/op) beside the score.
- One r9g.large Spot host and one r8i.large Spot host, each running all three legs.

## Rows

PA-R1's 14 rows, unchanged:

| Id | Class and row | Parameters | Role |
|---|---|---|---|
| U1 | `BenchmarkUapCore.browserPotentialPatternIds` | `corpus=UA_TESTS` | target: browser prefilter step |
| U2 | `BenchmarkUapCore.osPotentialPatternIds` | `corpus=UA_TESTS` | target: OS prefilter step |
| U3 | `BenchmarkUapCore.parseBrowser` | `corpus=UA_TESTS` | target: whole first-match parse |
| U4 | `BenchmarkUapCore.parseOs` | `corpus=UA_TESTS` | target: whole first-match parse, OS |
| C1 | `BenchmarkUapCore.rule51FindResult` | `corpus=UA_TESTS` | control |
| C2 | `BenchmarkUapCore.browserAtomSetMatchingPatternIds` | `corpus=UA_TESTS` | control |
| P16 / P128 | `BenchmarkPatternCollections.potentialPatternIds` | `sourceLength=1024`, `patternCount` 16 / 128 | dense step |
| F16 / F128 | `BenchmarkPatternCollections.firstMatchingPatternId` | same | report-style |
| M16 / M128 | `BenchmarkPatternCollections.matchingFilteredPatternIds` | same | report-style |
| K16 / K128 | `BenchmarkPatternCollections.compileFilteredRe2` | same | compile |

**Forks:** 14 rows × 3 legs × 3 forks = 126 per host, 252 in total. If the guard nears the cap, drop K16/K128 first, then F16/M16.

## Grading

As PA-R1: per host and row, for each pair (F/A, F/H, H/A), the median ratio (median of three fork scores) and the fastest-fork ratio. A row whose two ratios disagree about a "wrong if" line is reported with both and flagged, not called.

## Predictions (written before the run)

### What should move between H and F

Only the single-atom route changes which work a call does. It served 45 of the 1,601 browser texts and 19 of the 1,601 OS texts. Those calls now build a small matched-entry set and, for the tree route, AND counters, and walk the one atom's parents, instead of merging one entry's patterns with the unfiltered list. I estimate 30–80 ns more per such call: about 1.4–3.6 µs per op on U1 (0.6–1.5% of PA-R1's 235.6 µs on r9g) and 0.6–1.5 µs on U2 (0.9–2.3% of 65.8 µs). The other changes alter no allocation and no loop shape on the hot path; I expect them to be invisible. The dense rows pass every atom ID, so they never used the single-atom route.

### Allocation (`gc.alloc.rate.norm`), exact, both hosts

| Row | A | F | H | Basis |
|---|---:|---:|---:|---|
| U1 per op ÷ 1,601 | 35,777 | 428.8 | 424.3 | dain-1 ThreadMXBean (PA-R1, AR2, polish audit) |
| U2 per op ÷ 1,601 | as PA-R1 | 182.6 | 180.7 | dain-1 ThreadMXBean (AR2) |
| P, F, M rows | as PA-R1 | = H | as PA-R1 | atom-only route and storage switches unchanged |
| K rows | as PA-R1 | ≤ H by 0–3% | as PA-R1 | one atom copy at build instead of two |

Wrong if U1 or U2 B/op differs from the table by more than 1% for F or H, if F ≠ H on any P, F or M row, or if F > H on a K row.

### Time, both hosts

| Row | F/H | F/A | Wrong if |
|---|---|---|---|
| U1 browser step | 1.00–1.02 | 0.04–0.06 | F/H above 1.05; F/A above 0.08 |
| U2 OS step | 1.00–1.03 | 0.025–0.045 | F/H above 1.06; F/A above 0.07 |
| U3 parseBrowser | 0.99–1.01 | 0.52–0.60 | F/H outside 0.97–1.03 |
| U4 parseOs | 0.99–1.01 | 0.30–0.42 | F/H outside 0.97–1.03 |
| P16, P128 | 0.97–1.03 | as PA-R1 H/A (0.13–0.24) | F/H outside 0.95–1.05 |
| F16, F128, M16, M128 | 0.99–1.01 | as PA-R1 H/A (0.69–0.81) | F/H outside 0.97–1.03 |
| K16, K128 | 0.98–1.01 | 0.92–0.96 | F/H above 1.04 |

H/A should reproduce PA-R1's H/A within ±0.02 on U1–U4 and within ±0.05 on the collection rows (same commits, new hosts). A larger drift says the hosts differ from PA-R1's; report it, and grade F against A and H from this round only.

### Controls

| Row | Every pair | Wrong if |
|---|---|---|
| C1, C2 | 0.98–1.02 | outside 0.97–1.03 on both the median and the fastest-fork ratio |

PA-R1's r9g C1 tripped on noise (identical code and B/op in every leg). If a control trips here, report it with both ratios and the B/op before grading that host.

## Decision rule (written before the run)

1. **Every F/H line passes on both hosts:** publish F's numbers. F/A replaces H/A as the headline in the PR body and replies; the smaller-fix comparison (S/H) stays from PA-R1, stated as measured against #291's code.
2. **F/H trips on U1 or U2 only, and U3, U4 and the dense rows pass:** the single-atom route's removal costs more than estimated on the isolated step. Publish F's numbers anyway (the step stays at roughly 0.05× main), record the measured cost in IDEAS I7, and say in the PR that the route was dropped at that cost. Reinstating it needs a whole-parse loss, not a step loss.
3. **F/H trips on U3, U4 or a dense P, F or M row on r9g, or on two such rows on r8i:** stop. Send the forks and B/op to the prefilter-allocation thread; the cause is then bisected between the route removal and the polish changes before anything is published.

Dain's weighting applies: r9g counts more than r8i, and whole-parse and dense rows more than the isolated step.

## What to send back

For each host, a table of every row × leg with the three fork scores and their median; the median, fastest-fork and B/op ratios for F/A, F/H and H/A; and which "wrong if" lines tripped. Also the guard's final cost.
