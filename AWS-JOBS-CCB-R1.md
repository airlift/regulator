# AWS timing round CCB-R1: grouped class runs on the class counter, main vs fix A

Written 2026-12-03 PST on dain-1. **Every prediction, "wrong if" line, and decision rule below was written before anything ran.** Nothing was timed on dain-1 or the Mac; the dain-1 numbers quoted are routes, retained bytes, match counts, trace checksums, and allocation counts (ThreadMXBean), not time.

**Estimate: about $0.144** (282 forks at $0.00051). **Proposed guard cap: $0.20**, because the M legs at 48 MiB run on the NFA alone and their fork length is unknown (see Cost).

## Why

Main's class-run counter (the compact route) serves capture-free runs of a large Unicode class, such as `\w{200}`, `\w+`, `\w{3,9}`, `\pL{200}` and `\p{L}+`, and alternations of groups around such runs. A pattern whose only group spans the whole run got the full program instead:
- Rust `(\w{200})` fails to compile at the default 24 MiB (it needs at least 39 MiB), and so does `(\pL{200})` (at least 34 MiB).
- Rust `(\w+)`, `(\w{3,9})` and Java `(\p{L}+)` compile on main, and run the program, DFA, reverse DFA and one-pass captures.

Fix A sends that one-group shape to the counter and copies group 0 into group 1 for each match, without counting members. So it changes the route of everyday captured patterns as well as rescuing the large ones. This round decides whether the route change costs anything on the everyday captured rows, and what it gains on the large ones.

## Legs

See `R1-LEGS.tsv`. F's parent is M, so `git diff M F` is exactly the fix; its `src/main` change is `ClassRunAlternationCaptures` and `CompiledPattern` (+47/−19).

| Leg | Commit | Branch |
|---|---|---|
| M | `bfcfb99bed98459f2ef757d8eb407f4118bbab18` | main |
| F | `f2ab9c9cca0cace2bb6bda51df2704f29938612e` | `user/dain/capture-compile-budget` |

Budgets are per workload, not per leg: a workload file carries `max-memory` when its row is not at the default. The large rows run as up to four cells, labelled by leg and budget: **M48**, **M96**, **F48** and **F24** (F at the default 24 MiB).

## Checked on dain-1 (no timing)

Both legs were compiled from `git archive` of each commit into scratch, main and test classes. All checks ran `BenchmarkLanguageBulk`'s own `--execute` and `--trace` entry points on the kit's workload files, plus a small probe for routes, retained bytes and allocation.

- **Compile and run:** every cell in `R1-ROWS.tsv` compiles at its stated budget and returns its expected result on its leg. M fails `(\w{200})` and `(\pL{200})` at 24 MiB ("at least 39 MiB" and "at least 34 MiB"), as expected, so those rows have no M24 cell.
- **Differential:** M and F give byte-identical `--trace` output on every row both legs compile: every match span and, for the capture models, every group's span and bytes. On the large rows, M48, M96, F48 and F24 traces are identical.
- **Routes** (compiled class):

| Pattern | M | F |
|---|---|---|
| Rust `(\w+)` | `RustRegexp`: program 1,496 instructions, one-pass, forward DFA (18 states on English), reverse DFA | `ClassRunRustRegexp`, captures on the class run |
| Rust `(\w{3,9})` | `RustRegexp`: program 13,413 instructions, one-pass, forward DFA (49 states), reverse DFA | `ClassRunRustRegexp`, captures on the class run |
| Java `(\p{L}+)` | `JavaRegexp`: program 1,269 instructions, one-pass, forward DFA (16 states), reverse DFA | `ClassRunJavaRegexp`, captures on the class run |
| Rust `(\w{200})` | 24 MiB: fails. 48 MiB: `RustRegexp`, program 297,806 instructions, no one-pass, no BitState, and **no DFA is built**, so search and captures run on the NFA. 96 MiB: forward DFA (202 states on hex, 61 on English), a reverse DFA for each match's start, and captures on the NFA | `ClassRunRustRegexp` at 24 and 48 |
| Rust `(\pL{200})` | 24 MiB: fails. 48 MiB: `RustRegexp`, program 252,406 instructions, NFA only | `ClassRunRustRegexp` at 24 and 48 |
| Controls `\w+`, `\w{3,9}`, `\w{200}`, `\pL{200}` (Rust), `\p{L}+` (Java) | `ClassRun…Regexp` | the same |
| Control `Sherlock Holmes` (Rust, bytes) | `ExactLiteralRustRegexp` | the same |

- **Count on M:** `count()` of M's three everyday captured patterns, and of `(\w{200})` at 48 MiB, already runs on a class counter, which the count route builds on first use (retained grows by 115 KB for Rust, 33 KB for Java). Only find and the capture matcher change route for those patterns. JMH setup's verification call builds that counter before timing.
- **Retained bytes** (`retainedSizeInBytes`, capture-matcher workloads):

| Pattern | M after compile | M after one English pass | F after compile and after a pass |
|---|---:|---:|---:|
| Rust `(\w+)` | 313,024 | 781,264 (Russian 987,992) | 116,296 |
| Rust `(\w{3,9})` | 2,589,904 | 4,190,776 (Russian 7,173,136) | 116,304 |
| Java `(\p{L}+)` | 283,968 | 724,256 (Russian 921,072) | 34,184 |
| Rust `(\w{200})` | fails at 24; 2,410,920 at 48 and 96 | 48: 2,410,920 (no DFA); 96: 10,995,760, and 13,778,784 after a hex pass | 116,304 |
| Rust `(\pL{200})` | fails at 24; 2,043,776 at 48 | 48: 2,043,776 (no DFA) | 34,200 |

  The capture-free controls retain 116,296 (Rust `\w` runs), 34,192 (Rust `\pL{200}`) and 34,184 (Java `\p{L}+`) bytes on both legs.
- **Allocation per op** (ThreadMXBean after warm-up): 0 B on every cell of both legs, except the M legs of `(\w{200})` on hex, about 61 KB (about 104 B per match on the NFA capture path), and M48 on the no-match rows, 104 B.

## Corpora

| Id | Text | Bytes | sha256 | Source |
|---|---|---:|---|---|
| en | OpenSubtitles English sample, 30,000 lines | 899,232 | `0d40805f…065d76ea` | rebar's `opensubtitles/en-sampled.txt`, the report's `curated/01-literal/sherlock-en` haystack; in the repo as `src/test/resources/io/airlift/regulator/literal-corpus/en-sampled.txt.gzip` |
| ru | OpenSubtitles Russian sample, 30,000 lines | 1,570,556 | `7ffddb21…9e80a90` | rebar's `ru-sampled.txt`, the report's `sherlock-ru` haystack; `literal-corpus/ru-sampled.txt.gzip` |
| hex | NIST CAVP RSA signature test vectors, 761 lines | 162,463 | `392088b4…2c348e2d` | OpenJDK `test/jdk/sun/security/rsa/SigGen15_186-3.txt` followed by `test/jdk/sun/security/rsa/pss/SigGenPSS_186-3.txt`, concatenated byte for byte (openjdk/jdk `816fe33ea`; neither file has changed since `9e8d9fe1e`, 2018) |

**The 200-runs never match the report's text.** By Python's Unicode `\w`, the longest word run is 27 characters in the English sample, 48 in the Russian, and 29 in the Chinese. Even with the Chinese sample's line breaks removed, its longest letter run is 113. Both legs confirm zero matches on English and Russian (rows L3, L4 and C5). So `(\w{200})` and `(\pL{200})` match nothing on the report's corpora, and rows L3 and L4 time the realistic no-match case of a guard pattern that seldom fires.

**For a matching `(\w{200})`, I chose the hex vectors.** They are a published file of real hex blobs: RSA moduli, exponents, messages and signatures: 332 runs of 256, 512 or 768 hex digits. `(\w{200})` finds 590 matches in them, one per 200 digits of each run. No uniform or repeated-token input is used anywhere.

**`(\pL{200})` has no matching row.** Hex has digits in every run, and I found no realistic local text with 200-letter runs (DNA or protein sequences would be the real-world case). I did not synthesize one. On F, a match costs the same group copy for `(\pL{200})` as for `(\w{200})`, and on M the same NFA captures, so row L1 covers that mechanism.

## Conventions

- **Benchmark:** `BenchmarkLanguageBulk.execute`, run as the language-bulk tooling runs it (`collection.py` `jmh_command`):

  ```
  java --add-modules=jdk.incubator.vector -Xms64m -Xmx256m -cp <leg classpath> org.openjdk.jmh.Main \
    '^io.airlift.regulator.BenchmarkLanguageBulk\.execute$' \
    -jvmArgs '--add-modules=jdk.incubator.vector -Xms8g -Xmx8g -XX:+UseG1GC -XX:+AlwaysPreTouch --enable-native-access=ALL-UNNAMED' \
    -p engine=<engine> -p workloadFile=<dir>/<workload_sha256>.klv -p expectedResult=<expected_result> \
    -f 1 -w 1s -r 1s -prof gc -rf json -rff <out.json> -foe true <jmh_extra>
  ```

  `engine`, `workload_sha256`, `expected_result` and `jmh_extra` come from `R1-ROWS.tsv`. JMH setup checks `expectedResult` through one `execute()` call on every fork.
- **Build:** each leg with `./mvnw -Dmaven.gitcommitid.skip=true test-compile`, then `dependency:build-classpath -DincludeScope=test`, as in BC-4. The classpath is the leg's `target/test-classes`, `target/classes`, then the dependency classpath. Put the two legs' checkouts at paths of equal length, such as `~/ccb-r1/M` and `~/ccb-r1/F`.
- **JDK and mode:** Temurin 25.0.4+7 as in PA-R1, native mode, with the language-bulk JVM flags above (as BC-4).
- **Iterations:** the class's defaults, 10 × 1 s warmup and 10 × 1 s measurement, on every cell except **M48, which runs `-wi 1 -i 3`**. M48 searches on the NFA alone, so one op may take seconds, possibly tens of seconds. With 1 s iterations, each of its iterations is then one op, and JIT compiles the NFA loop during the first op. Give every fork a 20-minute timeout. Record an M48 fork that times out as "> timeout", and report that row's M48 ratios as bounds.
- **Forks:** run one fork per JMH invocation (`-f 1`), 3 forks per cell. Interleave a row's cells fork by fork on the same host, rotating the order:
  - two cells: M F, F M, M F;
  - L4's three cells: M48 F48 F24, F48 F24 M48, F24 M48 F48;
  - L1's and L3's four cells: M48 M96 F48 F24, M96 F48 F24 M48, F48 F24 M48 M96.
- **Profiler:** add `-prof gc` to every fork. Record `gc.alloc.rate.norm` (B/op) beside the score.
- **What to record per fork:** the score, the mean of its measurement iterations. The grading uses per-fork scores.
- **Hosts:** one r9g.large Spot host and one r8i.large Spot host, each running every cell.
- **Workloads:** `ccb-r1-workloads.tar.gz` on the kit branch holds the 26 `<sha256>.klv` files, `SHA256SUMS`, and `INDEX.tsv` (row, language, pattern, Unicode flag, corpus, model, budget). Rust rows set `unicode` true. Java rows set it false, which is `JavaRegexp`'s default options. C6 matches the published row: `unicode` false, so Rust compiles in bytes mode.

## Rows

All rows are `BenchmarkLanguageBulk.execute` over one corpus per op. The bulk models are the harness's:
- **cc**, `count-captures`: one matcher with every group over the whole corpus; every match reads `matched(g)` for each group. This is captured find with group 1 reported.
- **gc**, `grep-captures`: the same matcher reset on each of the corpus's 30,000 lines. **This stands in for a `findResult`-style row.** The harness has no `findResult` operation, and no benchmark takes an arbitrary pattern with `findResult`. A short-row captured search is the closest existing model, and adding one would have needed harness commits on both legs.
- **count**: the public `count()`.

### Everyday targets, default 24 MiB

| Id | Pattern | Corpus, model | Matches |
|---|---|---|---:|
| T1-en-cc / -en-gc / -en-count / -ru-cc | Rust `(\w+)` | en cc, en gc, en count, ru cc | en 175,191; ru 145,465 |
| T2-… (same four) | Rust `(\w{3,9})` | as T1 | en 126,016; ru 112,629 |
| T3-… (same four) | Java `(\p{L}+)` | as T1 | en 174,447; ru 144,629 |

### Large rows

| Id | Pattern | Corpus, model | Cells | Matches |
|---|---|---|---|---:|
| L1-hex-cc | Rust `(\w{200})` | hex cc | M48, M96, F48, F24 | 590 |
| L3-en-cc | Rust `(\w{200})` | en cc | M48, M96, F48, F24 | 0 |
| L4-ru-cc | Rust `(\pL{200})` | ru cc | M48, F48, F24 | 0 |

### Controls, default 24 MiB, M and F

| Id | Pattern | Corpus, model | Role |
|---|---|---|---|
| C1-en-cc | Rust `\w+` | en cc | capture-free form of T1, class-run route on both legs |
| C2-en-cc | Rust `\w{3,9}` | en cc | capture-free form of T2 |
| C3-en-cc | Java `\p{L}+` | en cc | capture-free form of T3 |
| C4-hex-cc | Rust `\w{200}` | hex cc | capture-free form of L1 and L3 |
| C5-ru-cc | Rust `\pL{200}` | ru cc | capture-free form of L4 |
| C6-en-count | Rust `Sherlock Holmes` | en count | the published `curated/01-literal/sherlock-en` row, untouched by the change |

## Cost

- **Forks:** 47 cells × 3 forks = **141 forks per host, 282 in total.** At PA-R1's estimating rate of $0.00051 a fork, that is **about $0.144**. PA-R1 realized $0.065 for 252 forks ($0.00026 a fork), which would make this round about $0.07.
- **Risk:** 18 of the 282 forks are M48 forks, and their length is unknown, since nothing was timed here. With `-wi 1 -i 3` each runs five ops including setup's check, so a 30 s op gives a fork of about 2.5 minutes, several ordinary forks' worth.
- **Proposed cap: $0.20.** If the guard nears it, cut in this order:
  1. the M48 cells of L1, the slowest;
  2. the M48 cells of L3 and L4;
  3. the M96 cells;
  4. the T-…-en-gc rows.
- **Already cut, to stay under $0.15:**
  - a `(\w{200})` count row, because M's count at 48 MiB already runs on a class counter (see Checked), so it would time the same algorithm on both legs;
  - the Russian count rows, because T-…-en-count covers the count route change for the everyday patterns.

## Grading

Do this per host and per row, as PA-R1 did:
- **Median ratio:** the median of one cell's three fork scores ÷ the other cell's median.
- **Fastest-fork ratio:** the lowest fork score of one cell ÷ the other's lowest.

The pairs:
- T and C rows: F/M.
- L rows: F48/M48 and F24/M48 (the gain over the cheapest budget that compiles on main), F48/M96 for L1 and L3 (the gain over main with its DFA), and F24/F48 (budget only; graded like a control).
- **Same-leg cross-row checks**, on medians: F(T1-en-cc)/F(C1-en-cc), F(T2-en-cc)/F(C2-en-cc), F(T3-en-cc)/F(C3-en-cc), F24(L1)/F(C4), F24(L4)/F(C5). These test the claim that F runs a captured run like its capture-free form plus a two-int copy per match.

If the median ratio and the fastest-fork ratio of a row disagree about a "wrong if" line, report both and flag the row rather than calling it.

## Predictions (written before the run)

The basis:
- **M's capture matcher, per match:** a forward DFA search to the match's end, a reverse DFA search back to its start, and a one-pass run over the match for the group. Each step has its own per-call setup.
- **F, per match:** one counter span search (a table skip to a member, then the run read), then the two-int group copy, as on the capture-free control.
- **Match density:** English has 175,191 `(\w+)` matches in 899 KB, about 5 bytes per match, so per-match costs dominate. Russian has 145,465 in 1.57 MB, about 11 bytes per match.
- **Evidence from finds:** the counter's group-zero matcher finds took 0.16–0.29 of the DFA's time when finding every `\pL` letter (#91, catalog "Class-run counter"). M here does more per match than that DFA did: a reverse search and a one-pass run besides.
- **Count:** both legs count on the same `BoundedCharacterClassCounter.count` algorithm, M through the count route's lazily built counter and F through the compact counter.
- **Large rows:** M48 runs a 297,806-instruction NFA over the whole corpus. M96 runs the DFA, then NFA captures over each 200-character match.

### Everyday targets, both hosts

| Row | F/M | Wrong if |
|---|---|---|
| T1-en-cc `(\w+)` | 0.10–0.45 | above 0.65 or below 0.05 |
| T1-en-gc | 0.12–0.50 | above 0.70 or below 0.06 |
| T1-en-count | 0.96–1.04 | outside 0.92–1.08 |
| T1-ru-cc | 0.10–0.45 | above 0.65 or below 0.05 |
| T2-en-cc `(\w{3,9})` | 0.10–0.45 | above 0.65 or below 0.05 |
| T2-en-gc | 0.12–0.50 | above 0.70 or below 0.06 |
| T2-en-count | 0.96–1.04 | outside 0.92–1.08 |
| T2-ru-cc | 0.10–0.45 | above 0.65 or below 0.05 |
| T3-en-cc Java `(\p{L}+)` | 0.10–0.45 | above 0.65 or below 0.05 |
| T3-en-gc | 0.12–0.50 | above 0.70 or below 0.06 |
| T3-en-count | 0.96–1.04 | outside 0.92–1.08 |
| T3-ru-cc | 0.10–0.45 | above 0.65 or below 0.05 |

The gc rows sit a little higher than cc because both legs pay the same per-line reset and a final failed search on each of the 30,000 lines.

### Same-leg cross-row checks (F medians)

| Ratio | Predicted | Wrong if |
|---|---|---|
| F(T1-en-cc)/F(C1-en-cc), F(T2-en-cc)/F(C2-en-cc), F(T3-en-cc)/F(C3-en-cc) | 1.00–1.10 | above 1.20 |
| F24(L1)/F(C4) | 1.00–1.05 | above 1.10 |
| F24(L4)/F(C5) | 0.98–1.02 | outside 0.95–1.05 |

### Large rows, both hosts

| Row | Pair | Predicted | Wrong if |
|---|---|---|---|
| L1-hex-cc `(\w{200})`, 590 matches | F48/M48 | 0.0002–0.02 | above 0.10 |
| | F48/M96 | 0.002–0.10 | above 0.30 |
| | F24/F48 | 0.98–1.02 | outside 0.97–1.03 on both ratios |
| L3-en-cc `(\w{200})`, no match | F48/M48 | 0.0005–0.03 | above 0.10 |
| | F48/M96 | 0.40–1.10 | above 1.40 or below 0.25 |
| | F24/F48 | 0.98–1.02 | outside 0.97–1.03 on both ratios |
| L4-ru-cc `(\pL{200})`, no match | F48/M48 | 0.0005–0.03 | above 0.10 |
| | F24/F48 | 0.98–1.02 | outside 0.97–1.03 on both ratios |

L3's F48/M96 is the one large-row cell where F could lose. M96's forward DFA walks English with 61 states and no match to resolve, while the counter must read every run. Letter-run counts took 0.55–0.62 of the DFA's time on r9g (#144), but a no-match find has no per-match work for the counter to save. This cell is informational: main cannot compile the pattern at the default budget.

### Controls, both hosts

| Row | F/M | Wrong if |
|---|---|---|
| C1–C6 | 0.98–1.02 | outside 0.97–1.03 on both the median and the fastest-fork ratio |

A control outside its band on both ratios makes that host's round suspect. Report it before grading the rest of that host. The F24/F48 cells of L1, L3 and L4 count as controls for this purpose.

### Allocation

On the gc profiler, every F cell and every M cell of the T and C rows should show 0 B/op, within the profiler's noise, as on dain-1. The M cells of L1 should show about 61 KB/op. Wrong if any F cell shows more than 64 B/op.

## Decision rule (the coordinator's, written before the run)

1. **Accept fix A** unless a captured everyday row (any T1, T2 or T3 row) is slower on F than M beyond its "wrong if" line on r9g, on both the median and the fastest-fork ratio:
   - for the cc and gc rows, whose upper lines sit below 1.00, that means F/M above 1.00;
   - for the count rows, F/M above 1.08.
2. **r9g is weighted over r8i.**
3. **If a row loses that way,** find out why it loses before considering a failure-only fallback (fix B: try the counter only after the program fails to compile).
4. **A control** outside its band on both the median and the fastest-fork ratio makes that host suspect.

A row that misses its prediction while F still wins (F/M between the upper "wrong if" line and 1.00, or a count row below its band) is reported with its likely cause and does not block. The same goes for L3's F48/M96. The large rows give the gain to state for the change: the default-budget compile that main lacks, and F24 against M48 and M96.

## What to send back

For each host, a table of every row × cell with:
- the 3 fork scores and their median;
- the median and fastest-fork ratios for each pair above, and the gc B/op of each cell;
- the cross-row checks;
- which "wrong if" lines tripped;
- any M48 fork that timed out.

Also send the guard's final cost and which cuts, if any, were taken.
