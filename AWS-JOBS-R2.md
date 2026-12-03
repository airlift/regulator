# AWS timing jobs, PR #289 takeover (BitState class loops), round 2

Written 2026-12-03 PST on dain-1. **The predictions below were written before anything runs.** Nothing is timed on dain-1.

BCL-R1 found real everyday match wins but failed the bar. Everyday compile and single-use rows were 1.10–1.46 slower, compile-capitals was 1.64–1.70, five comparator wins flipped to losses, and bibleref/short was 1.065–1.075 slower on r9g. The coordinator chose one fix round under the same bar. The fixes are two commits of ours on top of wendigo's two:

- **`4a7dcf9f0` Build BitState class loop tables from byte sets (B8).** Compile-only. Each loop's members are a 256-bit set built with word operations, and tables are told apart by their sets and written once at their final size.
  - Loops, tables and output lists are identical to dc547e9f0 on the 757-pair corpus: 735 programs, 3,318 loops, 0 mismatches.
  - The per-method javap diff of all 541 classes changes only `Prog.markBitStateClassLoops`, plus new Prog helpers and a key record. Nothing in BitState, Dfa, CompiledPattern or any search method changes.
  - Untimed, per compile against main: method entries +1.4–2.1% (was +31–81%); allocation +1.3–1.7 KB (was +2.5–4.6 KB); `instMatches` calls 0 (was 1,044–2,610).
- **`b40534847` Take the ordinary step for short class runs (B5).** This changes match-time code.
  - A 118-byte `enterClassLoop` sits at the four call sites, small enough for C2 to inline. It enters `runClassLoop` only when the byte at the position and the next one are both members. Otherwise it takes the instruction step.
  - The equivalence test (visited bitmaps against the instruction-by-instruction search) passes.

Details are in R2-FIXES.md in the bundle.

## Method (as BCL-R1)

- Same-host A/B, 3 forks per leg, interleaved ABAB fork by fork, native.
- r9g and r8i, r9g first.
- JMH settings as in R1:
  - bulk: `-f 1 -wi 5 -w 1s -i 5 -r 1s`;
  - `baseline/*`: `-wi 8`;
  - `language-lifecycle/*`: the 2.1 report protocol, `-wi 10 -i 10`.
- Fork cap: 15 minutes.
- The report has the same layout as RESULTS-BCL-R1.md.
- **No R1 number is carried over.** Every row is re-timed against main.

## Legs: R2-LEGS.tsv (pushed)

| Leg | Full SHA | Branch |
|---|---|---|
| main (A) | `bfcfb99bed98459f2ef757d8eb407f4118bbab18` | `main` |
| fixed (B) | `b40534847663d0a7c7593aa3afb7902ce053b245` | `user/dain/bitstate-class-loops` (wendigo ×2 + B8 + B5) |

## Rows: R2-ROWS.tsv (180 row-languages per platform)

The R1 row set, minus two groups:
- rustsec ×4 Trino, which has no answer check (as in R1);
- the seek-none compile rows that stayed within ±3%, except Trino isoDate and uuid, which drifted to 1.03–1.055 and are kept.

| Set | Row-languages | cut_tier |
|---|---:|---|
| M-target: every row-language that enters class loops (30 everyday + 8 synthetic; the synthetic rows feed the flip check) | 38 | never |
| C-compile-loops: target compile rows, compile-capitals, veryl, lifecycle `everyday/*/compile` ×6 (incl. the email compile Rust flip) | 40 | never |
| C-compile-loops: other compile rows that build loops (03-date, ruff-noqa, unicode-character-data, bounded-repeat context, i988, match-every-line ×2, url) | 32 | 1 |
| U-single-use: everyday single-use ×12 cases (incl. the four single-use flips) | 48 | never |
| K-control (sherlock-en, 03-date/ascii, 12-dictionary/single) + K-holds-loops (email/googlebotLine reusedFind) | 20 | never |
| K-compile-seek-none: Trino isoDate, uuid compile | 2 | never |

## Predictions (written before the run)

B/A = median(fixed) / median(main), r9g / r8i.

| Rows | Predicted | Reasoning |
|---|---|---|
| everyday lifecycle compile ×6 | **1.00–1.05** both | entries +1.4–2.1%, allocation +1.3–1.7 KB, about 0.9 KB of it retained loop data |
| single-use ×12 | **1.00–1.04** both | the same compile work, diluted by the search |
| **compile-capitals (200 loops)** | **1.03–1.09** both | R1 paid about 0.5 µs a loop (+95 µs); the set build plus a key of 8 longs a loop should cost about a tenth of that, plus 200 descriptors and the budget check |
| other compile rows that build loops (incl. unicode-character-data, was 1.42) | **1.00–1.06** | R1's cost there was the per-byte table build |
| rustsec-cargo-audit ×4 cases | **0.84–0.91 / 0.77–0.84** | R1 0.867 / 0.791; 6.9 members an entry, so a few more ordinary steps; B5's guard adds two table reads an entry |
| 11-unstructured-to-json extract | **0.92–0.97 / 0.82–0.92** | R1 0.941 / 0.870; 23 members an entry, B5 barely touches it |
| ruff string-quote-prefix | **0.96–0.99 / 0.89–0.98** | R1 0.978 / 0.937 |
| bibleref line, long | **0.98–1.02** both | R1 flat |
| **bibleref short** | **r9g 0.97–1.04, r8i 0.96–1.00** | R1 1.07 / 0.976. B5 removes the call on 1.3-member entries. Uncertain: the platform split in R1 suggests r9g JIT layout, which B5 may not change. |
| synthetic clickbenchHost/urlHostPort | **0.35–0.70** | R1 0.34–0.65; 15 members an entry |
| controls, Trino isoDate/uuid compile | **±3%** | |

**Wrong if:**
- **An answer check fails.** Stop and report.
- **Any everyday compile or single-use row has a median above 1.05** on either platform. B8 did not remove the cost, and the PR is declined.
- **compile-capitals is above 1.10.** The bar line fails, and the PR is declined.
- **bibleref short is above 1.03 on r9g on all forks.** B5 did not fix it; the cause is layout rather than per-entry setup.
- **The rustsec or unstructured-to-json family median on r9g is above 0.95.** B5's guard cost the long-run rows their win.
- **Any comparator win flips to a loss anywhere** (projected ratio = 2.1 ratio × B/A above the tie band), on any row including synthetic. Watch rows:
  - email compile Rust (r9g 0.782, r8i 0.825);
  - googlebotLine singleUseCount RE2 (0.858 / 0.807) and singleUseContains RE2 r8i (0.930);
  - whitespace singleUseCount RE2 (0.810 / 0.846);
  - trinoDotStarLiteral singleUseContains RE2 r9g (0.804);
  - bibleref/compile Rust r9g (0.836); url/compile Rust r9g (0.879);
  - bibleref/line RE2 and Trino; ruff Rust.
- **A control moves more than ±6% on all 3 forks.**

## The round 2 bar (coordinator, 2026-12-03)

Pass needs all of these:
1. **Everyday win on r9g.** At least one everyday family's median is at or below 0.97, outside the fork spread.
2. **r8i no worse.** No everyday row is above 1.03 on all forks.
3. **No comparator flip anywhere.**
4. **Compile cost.** Every everyday compile and single-use row is at or below 1.05.
5. **bibleref short** is at or below 1.03 on r9g.
6. **rustsec and unstructured-to-json keep their wins.**
7. **compile-capitals** is at or below 1.10.

If any line misses, the PR is declined with both rounds' numbers.

## Size and cost

- 180 row-languages × 2 legs × 3 forks = **1,080 forks per platform**: 82 lifecycle rows at about 0.34 min a fork, 98 bulk or baseline rows at about 0.18.
- R1's rate ($0.606 for 202 rows, 88 of them lifecycle) scales to about **$0.53**.
- **Estimate: $0.48–0.56. Guard cap: $0.60.** Cumulative is $0.606 + R2, at or under $1.21 of the $6 hold.

## Cut order

If the projection passes **$0.55**, or Spot capacity runs short:
1. Cut `cut_tier=1` (the 32 other compile rows that build loops) on **r8i**.
2. Then cut the same rows on **r9g**.

Never cut the 148 `never` rows. Report any cut with the spend at the moment of the cut.

## Kit

Branch `user/dain/bitstate-class-loops-kit` holds this file, `R2-ROWS.tsv` and `R2-LEGS.tsv`, in a new orphan commit. The R1 files stay in the kit commit's history only through its earlier SHA, `d9ff1ebe9`.
