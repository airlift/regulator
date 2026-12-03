# AWS timing round PA-R1: FilteredRe2 prefilter allocation (issue #290), main vs small fix vs PR #291

Written 2026-12-03 PST on dain-1. **Every prediction, "wrong if" line, and decision rule below was written before anything ran.** Nothing was timed on dain-1 or the Mac; the dain-1 numbers quoted are allocation counts (ThreadMXBean), not time.

**Hold:** $1.50. **Proposed guard cap: $0.25** (estimate about $0.13).

## Why

Issue #290: `FilteredRe2.potentialPatternIds` allocated two tables sized to every prefilter node and a result sized to every pattern, and scanned all of them, on every call. On the uap-core browser rules (433 rules, 1,601 test user agents) the issue reports 35,777 B and 3.1 µs per call on r9g, 72% of the bytes and 36% of the time of a first-match parse. Two fixes compete:
- **S, the small fix** (+158/−101 in `PrefilterTree`): freeze the tree into arrays at compile, drop the build maps, and propagate from the matched atoms with a growable open-addressed count map, as upstream's `PropagateMatch` does.
- **H, PR #291** (+819/−244): a CSR compiled tree with contiguous ATOM/OR/AND ranges, a single-atom path, an atom-only path, and a sparse set and count table that switch to a bitset and flat arrays when those are smaller.

This round decides between them on time. Allocation is already settled on dain-1.

## Legs

See `R1-LEGS.tsv`. All three legs share P1 and P2, so `git diff A S` and `git diff A H` are exactly each design. A's `src/main` is identical to main bfcfb99be.

| Leg | Commit | Branch |
|---|---|---|
| A | `2a141519eea711b3f9bed167683653e1cd2231c8` | ancestor of both branches below |
| S | `d3d56b8075df388cf6530aa9b499472b73fd48d5` | `user/dain/prefilter-allocation-small` |
| H | `7dc15d941528d3fdfe1b2015348ddf9a7128eab0` | `user/dain/prefilter-allocation` |

**Checked on dain-1 (no timing):**
- Every leg: `TestFilteredRe2`, `TestBenchmarkUapCore`, `TestRetainedSize`, and `TestSparseIntArray` pass, and the module's static checks pass.
- The new rows' checksums are pinned in `TestBenchmarkUapCore`. A, S and H give the same checksums.
- Differential: main, S and H return byte-identical `potentialPatternIds` arrays on 57,604 queries (uap-core real and random atom sets, 3,000 random collections).

**Allocation, B/call (ThreadMXBean, dain-1):**

| Row | A (= main) | S | H |
|---|---:|---:|---:|
| uap browser `potentialPatternIds` | 35,777 | 1,187 | 424 |
| uap browser `firstMatchResult` (whole call) | 49,744 | 15,154 | 14,397 |
| #290 reproducer, no atom, 10,000 patterns | 520,128 | 16 | 0 |
| Retained prefilter tree, uap browser (bytes) | 543,608 | 55,256 | 14,496 |
| Retained prefilter tree, 10,000 patterns (bytes) | 6.67 MB | 760,128 | 80,096 |

uap browser per UA: 5.72 distinct atoms found on average (p95 17); 5.65 candidates on average (p95 10).

## Conventions

- **JDK and mode:** Temurin 25.0.4+7, native mode (`--enable-native-access=ALL-UNNAMED`), with the JVM flags of the uap-core rounds' (UAP-1) template.
- **Iterations:** each class's JMH warmup and measurement defaults. `BenchmarkUapCore` uses 10 × 1 s warmup and 7 × 1 s measurement. `BenchmarkPatternCollections` uses 10 × 1 s and 10 × 1 s.
- **Forks:** run one fork per JMH invocation (`-f 1`). Interleave the legs fork by fork on the same host, rotating the order A S H, S H A, H A S. Put the legs' jars at paths of equal length.
- **Profiler:** add `-prof gc` to every fork. Record `gc.alloc.rate.norm` (B/op) beside the score.
- **What to record per fork:** the score, which is the mean of its measurement iterations. The grading uses per-fork scores.
- **Hosts:** one r9g.large Spot host and one r8i.large Spot host, each running all three legs.

## Rows

### uap-core: `BenchmarkUapCore`, `-p corpus=UA_TESTS`

The default `ruleMemoryMiB=24` and `atomSetMemoryMiB=24` apply. A row's score covers one pass over the 1,601 UAs, so per UA = per op ÷ 1,601.

| Id | Row | Role |
|---|---|---|
| U1 | `browserPotentialPatternIds` | target: the prefilter step alone (the row P2 adds) |
| U2 | `osPotentialPatternIds` | target: the prefilter step alone, OS section (204 rules) |
| U3 | `parseBrowser` | target: the whole first-match parse |
| U4 | `parseOs` | target: the whole first-match parse, OS section |
| C1 | `rule51FindResult` | control: one `Re2`, untouched by the change |
| C2 | `browserAtomSetMatchingPatternIds` | control: the `Re2Set` atom search, untouched |

### Collections: `BenchmarkPatternCollections`, `-p sourceLength=1024`

These run at `patternCount` 16 and 128. Every pattern has one atom, and the rows pass all atom IDs, so every node is reached. This is the dense case, where per-call hashing has the least to skip.

| Id | Row | Role |
|---|---|---|
| P16 / P128 | `potentialPatternIds` | dense-case risk for S and H |
| F16 / F128 | `firstMatchingPatternId` | report-style FilteredRe2 operation |
| M16 / M128 | `matchingFilteredPatternIds` | report-style; carries the in-place compaction both S and H share |
| K16 / K128 | `compileFilteredRe2` | compile cost of the new freeze / CSR build |

**Forks:** 14 rows × 3 legs × 3 forks = **126 forks per host, 252 in total**. Earlier uap-core rounds averaged $0.00051 per fork, so this is about **$0.13**. Cap: $0.25. If the guard nears the cap, drop K16/K128 first, then F16/M16.

## Grading

Do this per host and per row, for each pair (S/A, H/A, S/H):
- **Median ratio:** the median of the three fork scores of one leg ÷ the other leg's median.
- **Fastest-fork ratio:** the lowest fork score of one leg ÷ the other leg's lowest.

r9g uap-core parse rows have shown fork-level modes in earlier rounds (UAP-1 to UAP-3). If the median ratio and the fastest-fork ratio of a row disagree about a "wrong if" line, report both and flag the row rather than calling it.

## Predictions (written before the run)

The basis:
- 3.1 µs/call for main's step on r9g (the issue's JMH).
- The prefilter step is 36% of the first-match time.
- Allocation per call from dain-1.
- S does one hash-map increment per reached node, plus `Arrays.sort` of the candidates and one result copy. H's bitset paths are cheapest when every node is reached.

### Targets, both hosts

| Row | S/A | H/A | S/H | Wrong if |
|---|---|---|---|---|
| U1 browser step | 0.06–0.18 | 0.04–0.12 | 1.2–2.5 | H/A or S/A above 0.25 |
| U2 OS step | 0.08–0.25 | 0.05–0.18 | 1.1–2.5 | H/A or S/A above 0.35 |
| U3 parseBrowser | 0.64–0.80 | 0.62–0.78 | 1.00–1.04 | H/A or S/A above 0.85; or S/H above 1.05 |
| U4 parseOs | 0.70–0.92 | 0.68–0.90 | 1.00–1.04 | H/A or S/A above 0.95 |

On the gc profiler, B/op ÷ 1,601 should be within 5% of the dain-1 numbers above for U1 (A 35,777, S 1,187, H 424 per UA). Wrong if any leg is off by more than 10%.

### Dense collections, both hosts

| Row | S/A | H/A | Wrong if |
|---|---|---|---|
| P16 | 0.7–1.3 | 0.4–0.9 | H/A above 1.0 |
| P128 | 0.8–1.6 | 0.3–0.8 | H/A above 1.0; S/A below 0.7 (I expect S's hashing to cost about what main's dense scan does here) |
| F16, F128, M16, M128 | 0.95–1.03 | 0.95–1.03 | outside 0.92–1.06 (time goes to the candidates' finds over 1 KiB) |
| K16, K128 | 0.97–1.05 | 0.97–1.06 | above 1.10 |

### Controls

| Row | Every pair | Wrong if |
|---|---|---|
| C1, C2 | 0.98–1.02 | outside 0.97–1.03 on both the median and the fastest-fork ratio |

A control outside its band on both ratios makes that host's round suspect. Report it before grading the rest of that host.

## Decision rule (written before the run)

The rule assumes the controls pass and both fixes pass every "wrong if" line on U1–U4.

1. **Recommend S (the small fix)** when all three of these hold:
   - U3 and U4 S/H ≤ 1.02 on r9g and ≤ 1.03 on r8i, so the rewrite's extra speed is invisible in the whole parse.
   - P128 S/A ≤ 1.10 on both hosts, so S is no slower than main in the dense case.
   - The M rows show no S/H gap above 1.03.

   I would still state H's standing memory advantage: about 4× less retained tree on uap and about 10× less at 10,000 patterns.
2. **Otherwise recommend H**, and spend the adversarial and polish reviews on simplifying it where the numbers show a part does not pay. For example, drop the single-atom or atom-only path if U1–U4 and P rows show no gain from it. Those would be follow-up measurements, not part of this round.
3. **If either fix fails a target "wrong if" line,** stop and send the forks and the gc B/op to the prefilter-allocation thread before any decision.

Dain's weighting applies: r9g counts more than r8i in a trade-off. The whole-parse rows (U3, U4) and dense rows count more than the isolated step (U1, U2), which both fixes already cut by an order of magnitude.

## What to send back

For each host, a table of every row × leg with:
- the 3 fork scores and their median;
- the median, fastest-fork and gc B/op ratios for S/A, H/A and S/H;
- which "wrong if" lines tripped.

Also send the guard's final cost.
