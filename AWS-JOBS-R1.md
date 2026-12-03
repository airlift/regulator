# AWS timing jobs, PR #289 takeover (BitState class loops), round 1

Written 2026-12-03 PST on dain-1. **The predictions below were written before anything runs.** Nothing is timed on dain-1.

The candidate is outside PR #289 ("Read BitState class runs in one scan", wendigo), rebased onto main `bfcfb99be` as `user/dain/bitstate-class-loops`. BitState now reads a greedy byte-class run from a 256-entry table and sets visited bits a bitmap word at a time (`BitStateImpl.runClassLoop`). Flattening marks the loops (`Prog.markBitStateClassLoops`), and they are charged to the forward DFA allowance last (`Prog.decideBitStateClassLoops`). It adds about +450 production lines. This round decides whether that pays on everyday rows.

## Census (untimed, CENSUS.md in the bundle)

- **42 (row, language) pairs enter class loops: 34 everyday, 8 synthetic.** They are exactly the rows that run BitState at all.
- Route parity holds: **0 of 4,864 rows** differ between main and head in steady-state route, cold route, admitted components or DFA route counts. No program dropped its loops to the budget.
- **Compile side:** 18 compile rows ×4 languages and 12 single-use lifecycle rows ×4 build loops. That is 1 to 200 loops per program and 256 to 1,536 table bytes. 77 compile pairs search for loops and find none.

| Family (everyday unless noted) | Langs | Calls/op | Members/call | BitState steps replaced |
|---|---|---:|---:|---:|
| `curated/11-unstructured-to-json/extract` | 4 | 328 | 23.3 | 14–16% |
| `wild/bibleref/{line,long}` | 4 | 379 | 2.1 | 17% |
| `wild/bibleref/short` | 4 | 19 | 1.3 | 24–26% |
| `wild/ruff/string-quote-prefix` | re2, rust | 3,730 | 13.5 | 43–45% |
| `wild/rustsec-cargo-audit/*` (4 cases) | 4 | ~930 | 6.9 | 79–83% |
| synthetic: specialized `clickbenchHost`, `urlHostPort` regular-engine | 4 | 16 | 15 | 75–80% |

## Method (as the sweep's rounds 1–9)

- **Same-host A/B:** 3 forks per leg, interleaved ABAB fork by fork.
- **JMH:** `-f 1 -wi 5 -w 1s -i 5 -r 1s`, with `-wi 8` on `baseline/*` rows. `language-lifecycle/*` rows use the report's lifecycle settings.
- **Mode:** native only. BitState and the marking are pure Java, and the census numbers are identical in safe mode.
- **Platforms:** r9g and r8i, r9g first.
- **Fork cap:** 15 minutes.
- **Report:**
  - the 3 fork scores and the median;
  - B/A with the fork spread, where B/A = median(loops) / median(main) and above 1 means slower with the loops;
  - the calibration fields;
  - the flip check against the published 2.1 comparator ratios;
  - every answer check.

## Legs: R1-LEGS.tsv (pushed)

| Leg | Full SHA | Branch |
|---|---|---|
| main (A) | `bfcfb99bed98459f2ef757d8eb407f4118bbab18` | `main` |
| loops (B) | `dc547e9f0eddddd67f5c5ad44331ff4169e781bb` | `user/dain/bitstate-class-loops` |

## Rows: R1-ROWS.tsv (206 row-languages, native)

Each row carries its 2.1 ratio and tier for r9g and r8i, plus the census numbers.

| Set | Row-languages | cut_tier | What |
|---|---:|---|---|
| M-target | 34 | never | everyday rows that enter class loops |
| M-target | 8 | 2 | synthetic specialized rows that enter class loops |
| C-compile-loops | 40 | never | compile rows of the target families (`bibleref/compile`, `11-unstructured-to-json/compile`), the 200-loop worst case `10-bounded-repeat/compile-capitals`, `05-lexer-veryl/compile-single`, and lifecycle `everyday/*/compile` ×6 |
| C-compile-loops | 32 | 1 | the other compile rows that build loops |
| U-single-use | 48 | never | everyday `singleUseContains` / `singleUseCount` ×6 cases. Each invocation compiles 8 programs and builds 8–24 loops. |
| K-control | 12 | never | `01-literal/sherlock-en`, `03-date/ascii` (holds loops, no BitState), `12-dictionary/single` |
| K-compile-seek-none | 24 | 1 | compile rows that search for loops and find none (aws-keys, i787, unicode fifty-letters ×2, lifecycle uuid and isoDate) |
| K-holds-loops | 8 | 2 | lifecycle `email` and `googlebotLine` `reusedFind`: these patterns hold loops, but find never runs BitState |

## Predictions (written before the run)

B/A, r9g / r8i.

| Rows | Predicted | Reasoning |
|---|---|---|
| ruff string-quote-prefix re2/rust | **0.75–0.92** both | 45% of steps replaced, 13.5 members a call; the route is DFA + BitState only |
| rustsec-cargo-audit ×4 cases ×4 | **0.82–0.95** both | 80% of steps replaced, 6.9 members a call; BitState covers about 10 KB of each op, the DFA scans the rest |
| 11-unstructured-to-json/extract ×4 | **0.90–0.98** both | 23 members a call, but only 16% of steps |
| bibleref line, long ×4 | **0.97–1.04** | 2.1 members a call: the per-call setup (eight field loads, a bitmap-word probe, a table lookup) costs about as much as the two steps it saves |
| bibleref short ×4 | **±3%** | 19 calls an op on 43 bytes; the row is dominated by other work |
| synthetic clickbenchHost/urlHostPort ×4 | **0.85–0.97** | 78% of steps replaced, on short inputs |
| compile-capitals (200 loops) | **1.02–1.10** | marking, 200 descriptors, and the budget check that each forward DFA still initializes |
| other compile rows that build loops | **1.00–1.05** | |
| single-use lifecycle rows | **1.00–1.04** | 8 compiles an op, but each is dominated by the search |
| compile rows that find no loop | **±3%** | one pass over the lists |
| controls (K-control, K-holds-loops) | **±3%** | no match-path change |

**Wrong if:**
- **Any answer check fails.** Stop and report.
- **ruff, rustsec or unstructured-to-json are not below 0.97 on r9g** (median over the family's languages). The mechanism does not pay where it does the most work, and the PR fails the bar.
- **bibleref line/long come out below 0.95.** The per-call overhead is smaller than I think, and short runs pay too.
- **Any everyday match row is above 1.03 on all 3 forks** on either platform. The loop costs more than it saves on that row.
- **compile-capitals is above 1.15, or any other compile or single-use row is above 1.08.**
- **A ±3% control moves more than ±6%** on all 3 forks of a platform.
- **A comparator win flips to a loss** (the published tiers). Watch rows:
  - match: bibleref/line re2 r9g 0.785 and Trino 0.807/0.758; bibleref/long re2/rust r8i 0.898/0.891; ruff Rust 0.489/0.588;
  - compile: bibleref/compile Rust r9g 0.836 and re2 r9g 0.727; url/compile Rust r9g 0.879;
  - single-use: googlebotLine singleUseCount re2 0.858/0.807; googlebotLine singleUseContains re2 r8i 0.930; trinoDotStarLiteral singleUseContains re2 0.805; whitespace singleUseCount re2 0.810/0.846.

## Grading (the bar)

**Pass** needs all of:
- a measurable win on everyday rows on r9g: at least one everyday family's median B/A ≤ 0.97, outside the fork spread;
- r8i no worse: no everyday row above 1.03 on all forks;
- no comparator win flipping to a loss;
- no major everyday regression. Compile time on everyday patterns is acceptable up to about +5% if it buys match speed; anything larger is a block.

Otherwise the PR is declined with these numbers.

## Size and cost

| | r9g | r8i |
|---|---:|---:|
| Row-languages | 206 | 206 |
| Forks (× 2 legs × 3) | 1,236 | 1,236 |

- **Time:** at the sweep's measured rate (about 0.0034 host-hours per fork, overhead included), about **4.2 host-hours per platform**, 8.4 in all. Lifecycle forks may run longer.
- **Estimate:** **$0.35–0.60** at about $0.046 per host-hour. **Guard cap: $0.90** of the $6 hold.

## Cut order

If projected spend passes $0.75, or Spot capacity runs short, drop rows in this order, first item first:
1. `cut_tier=1` (compile rows other than the targets, and the seek-none compile rows, 56) on **r8i**, then on r9g.
2. `cut_tier=2` (synthetic targets and the holds-loops controls, 16) on **r8i**, then on r9g.

**Never cut** `cut_tier=never` (134): the everyday target rows, the target compile rows, the single-use rows and the core controls. Report any cut with the spend at the moment of the cut.

## Kit

Branch `user/dain/bitstate-class-loops-kit` holds this file, `R1-ROWS.tsv` and `R1-LEGS.tsv`, as an orphan commit.
