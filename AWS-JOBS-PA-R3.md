# AWS timing round PA-R3: does restoring two #291 shapes close PA-R2's r9g P128 gap?

Written 2026-12-03 PST on dain-1. **Every prediction, "wrong if" line, and decision rule below was written before anything ran.** Nothing was timed on dain-1; the inlining logs below are C2's `-XX:+PrintInlining` output from a short JMH run whose scores were not read.

**Proposed guard cap: $0.08** (estimate about $0.035: 80 forks at PA-R2's $0.0004 per fork).

## Why

PA-R2 stopped on rule 3. Two rows tripped F/H:
- r9g P128: 1.156 median, 1.144 fastest, with identical B/op. r8i P128 was 0.997.
- r8i U3: 1.044 median, 1.043 fastest. r9g U3 was 1.024 median, 0.994 fastest.

The untimed bisect found the following.

**P128's path is not bytecode-identical, and C2 compiles it differently.** P128 passes every atom ID to a 128-pattern collection with no operators, so each call takes `regexpMatches` → `atomOnlyMatches`. Between H and F, that path changes in four places:
- `regexpMatches` loses the one-atom check (the route removal); the method shrinks from 101 to 40 bytes. It is inlined hot in both.
- The `EntrySet` constructor loses the early return for sets of at most two words (polish T1), so each call now computes `tableCapacity` to reach the same bitset choice.
- `finishResult` loses the `unfilteredCount > 0` guard (polish T1), so it always calls `mergeInPlace`, whose loop exits at once when no pattern is unfiltered.
- `atomOnlyMatches` gains one `Math.min` (polish L4).

No field, array shape or allocation changes on this path. The maximum-AND-width and counter changes are only on the tree route, which P128 never takes.

C2's inlining logs (dain-1 aarch64, Temurin 25.0.5, `inline-{H,F,G}.prefilter.txt` beside this file) differ in two ways in the tier-4 compile of `atomOnlyMatches`:
- **H:** inlines `EntrySet::<init>` (84 bytes) and `finishResult` (26 bytes). The never-taken guard keeps `mergeInPlace` out of the compiled method.
- **F:** inlines `EntrySet::<init>` (55 bytes) with `tableCapacity`, `Integer.highestOneBit` and `numberOfLeadingZeros` under it, and `finishResult` with the 88-byte `mergeInPlace` (merge loop plus `arraycopy`) inside it.

The executed difference is a handful of scalar instructions per call. The compiled method is larger, though, and its hot bitset loop sits in different code. That is a plausible r9g-only layout or register-allocation effect, and it does not show on r8i.

**Leg G** is F with H's two shapes restored: the small-bitset early return and the guard that skips the merge when no pattern is unfiltered. That is 8 lines in `PrefilterTree`. Its tier-4 tree matches H's: `EntrySet::<init>` inlined with no `tableCapacity` under it, and `finishResult` inlined with no `mergeInPlace`. G keeps the route removal and every other polish change.

**r8i U3 cannot come from the prefilter step.**
- On r8i, U1 (the browser step alone, over the same 1,601 texts) differs F − H by 11.8 µs per op (423.5 against 411.7). U3 differs by 478 µs (11,459 against 10,981), 40 times the step's whole difference.
- H's own U3 forks span 10,954 to 11,717, and its first fork sits at F's level.
- On r9g, the U3 step difference is 6.1 µs against a parse difference of 189 µs.

U3 is in this round only to check the r8i result once more.

## Legs

See `R3-LEGS.tsv`.

| Leg | Commit | Branch |
|---|---|---|
| A | `8b551e355d3fbcfaade991d4c555df322aefc293` | ancestor of F |
| F | `bc7e17feffd22ad9626aaa1e83182bfe2904d79a` | `user/dain/prefilter-allocation` |
| H | `7dc15d941528d3fdfe1b2015348ddf9a7128eab0` | `user/dain/prefilter-allocation-pa-r1-h` |
| G | `dee01d18f719d23c12a9be3ecc1638f915303239` | `user/dain/prefilter-allocation-pa-r3-g` (experiment; F plus 8 lines) |

`git diff F G` is the two restored guards. G compiles, including its tests, on dain-1. The guards return before work that would produce the same result, so G's candidates and allocation equal F's.

## Conventions

As PA-R2, with leg G added and more forks, because PA-R2's r9g P128 forks settled at per-fork levels:
- Temurin 25.0.4+7, native mode, the UAP-1 template's JVM flags, each class's JMH defaults, `-f 1` per invocation, `-prof gc`.
- **5 forks per leg per row**, interleaved fork by fork, rotating A F H G, F H G A, H G A F, G A F H, A F H G. Jars at paths of equal length.
- One r9g.large Spot host and one r8i.large Spot host.

## Rows

| Id | Class and row | Parameters |
|---|---|---|
| P128 | `BenchmarkPatternCollections.potentialPatternIds` | `patternCount=128`, `sourceLength=1024` |
| U3 | `BenchmarkUapCore.parseBrowser` | `corpus=UA_TESTS` |

**Forks:** 2 rows × 4 legs × 5 forks = 40 per host, 80 in total. No controls: both rows ran in PA-R2 next to passing controls. The comparison is within this round only.

## Grading

As PA-R2: per host and row, for each pair (F/H, G/H, G/F, F/A, G/A), give the median ratio (median of five fork scores) and the fastest-fork ratio. Also list the five fork scores per leg, so per-fork levels show.

## Predictions (written before the run)

**B/op:** P128 is 560.0 for F, G and H. U3 is about 23,573,000 for F and G and 23,566,000 for H, and G = F. Wrong if G's B/op differs from F's by more than 0.1% on either row.

**P128, r9g:** I expect the gap to belong to the compiled shape.
- G/H 0.97–1.03.
- G/F 0.84–0.93.
- F/H 1.05–1.18, reproducing PA-R2's level.

The prediction is wrong if G/F is above 0.97 on both the median and the fastest-fork ratio. That would mean the restored shapes are not the cause.

**P128, r8i:** F/H, G/H and G/F all 0.97–1.03, as in PA-R2.

**U3, both hosts:** F/H, G/H and G/F all 0.97–1.03. U3's F/A and G/A should be 0.50–0.56. A U3 F/H outside 0.97–1.03 again on r8i is reported with its fork levels, but per the step bound above it is not attributed to the prefilter code.

## Decision rule (written before the run)

1. **r9g P128 G/F ≤ 0.95 and G/H 0.97–1.03 on both the median and the fastest-fork ratio, with r8i P128 G/H 0.97–1.03:** the polish removed two guards that pay in compiled code. Fold G's 8 lines into W, each guard with a comment on why it stays (it keeps the work out of the compiled walk), and record the reversal in the polish report as a finding repair. Publish G's numbers (G/A) as the headline; no new full round.
2. **r9g P128 G/F 0.97–1.03 and F/H > 1.05 on both ratios:** the restored shapes are not the cause. What remains is the route removal's smaller `regexpMatches` or layout. Report it and do not chase it (coordinator's rule for an r9g-only layout effect). Publish F's numbers, with r9g P128 stated from this round.
3. **r9g P128 F/H 0.95–1.05 on both ratios:** PA-R2's P128 was a fork-level mode. Publish F's numbers.

**U3 on r8i:**
- F/H inside 0.97–1.03: the PA-R2 trip was noise.
- F/H outside on both ratios again: report the fork levels. The step bound rules out the prefilter code, so it does not block publishing.

## What to send back

For each host and row:
- the five fork scores per leg, with their median and gc B/op;
- the median and fastest-fork ratios for F/H, G/H, G/F, F/A and G/A;
- which lines tripped and which decision branch applies.

Also the guard's final cost.
