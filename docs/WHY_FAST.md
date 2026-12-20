# Why Regulator is fast

Regulator is a pure-Java regular-expression engine. Its matching algorithms
come from RE2: a lazily built DFA, a one-pass engine (OnePass), a bounded
backtracker (BitState), and an NFA, all with bounded memory and linear time
per search by default (see the
[execution contract](reference/languages/UNSUPPORTED_FEATURES.md#current-execution-contract)).
Regulator builds on these engines in three ways.

1. Fast scans can skip most of the input when possible match starts are
   rare. Cheap checks reject some inputs before a search begins.
2. Specialized tables let a DFA advance one or two bytes per lookup.
3. Compilation spends effort choosing a route for each pattern, and the JIT
   then compiles that route with the running workload's profile.

Few of these mechanisms began in Regulator. Most were first built in RE2, the
Rust `regex` crate and its companion crates, Hyperscan, ClickHouse, .NET,
Trino, and the string-matching literature, and the
[optimization catalog](reference/OPTIMIZATION_CATALOG.md) credits the main
ones; if a credit there is wrong, please
[send a pull request](https://github.com/airlift/regulator/edit/main/docs/reference/OPTIMIZATION_CATALOG.md)
that corrects it. The hard part is making them work together across four regex
languages without changing any language's results, and making them fast on the
JVM, where a technique that wins in C or Rust often has to take another form.

This page explains those mechanisms for a curious engineer, and where
Regulator does not win. The catalog lists the main optimizations with their
thresholds, locations, and origins, and the
[benchmark report](https://airlift.github.io/regulator/benchmarks/) has the
measurements.

## Skip what cannot match

**Early rejection.**
[Compilation records facts](reference/OPTIMIZATION_CATALOG.md#engine-selection-and-early-rejection)
that can rule out a match, such as the minimum match length and the possible
first bytes of a start-anchored match. A pattern anchored at both ends may
also have a maximum length. On short inputs a check for a required literal
or one of a few bytes can reject the input before any engine starts.

**Literal scans.** For a case-sensitive prefix of at least two bytes, an
unanchored search can look for a
[pair of its bytes](reference/OPTIMIZATION_CATALOG.md#front-and-back-prefix-scan),
usually the first and last. Only candidates with both bytes need a full
comparison. With the Vector API and a window of at least 1 KiB, a scan
that probes the literal's first byte tests 16 to 64 positions per step.
On shorter windows or without vectors, it scans 8-byte words (SWAR). For an
ASCII first byte it looks for that byte and checks the other per candidate.
Otherwise it can test both bytes in each word. A
[byte-frequency table](reference/REGULATOR_API.md#byte-frequencies) can move
the probe to a rarer byte, selecting a single-byte scan.

For a required literal inside a pattern such as `\w+@example\.com`, Regulator
can search for the literal first, then
[run a reverse DFA to find the start and a forward DFA from that start](reference/OPTIMIZATION_CATALOG.md#reverse-inner-literal-search).
This strategy comes from `regex-automata`, which implements the Rust `regex`
crate's engines. When Regulator can prove that every match ends at the
literal's end, `count` can
[skip the forward pass](../REGULATOR_DECISIONS.md#inner-literal-counts-to-the-literal-end).

**Multi-literal and byte-set filters.** Patterns that begin with one of a few
literals can use a
[nibble-table filter](reference/OPTIMIZATION_CATALOG.md#start-literal-filter)
adapted from Hyperscan's Teddy algorithm by way of the `aho-corasick` crate.
It checks up to eight literal groups at three byte positions per vector step
and can use a single load and byte permutes on eligible Linux x86 systems.
Large literal alternations can use an Aho-Corasick automaton ported from the
same crate. Patterns that can start with only a few bytes can scan for that set.

**Staying linear.** Dense near-misses can make repeated comparisons expensive.
The literal search for `contains` and case-sensitive prefix scans can switch to a
[Knuth-Morris-Pratt search](reference/OPTIMIZATION_CATALOG.md#kmp-handoff-for-dense-false-candidates)
once failed candidates compare more than 64 bytes beyond what the scan has
covered, keeping the search linear. Some candidate scans sample the input
first and run only when candidates are sparse, and an unanchored scan plan
whose failed attempts in one search exceed its work budget hands the rest of
that search to the ordinary engine.

## Run the cheapest engine for the question

A boolean search can stop as soon as it knows a match exists. Returning a
span or captures can require more work.

- **Boolean matches.** When no specialized matcher answers, an unanchored
  search can stop at the first match in the forward DFA. An end-anchored
  pattern can run backward from the end. If a DFA cannot run, the
  [ordinary engine](reference/ENGINE_MAP.md#the-ordinary-engine) can use
  OnePass, BitState, the position automaton, or the Pike NFA.
- **Match starts without a reverse pass.** Finding where a match starts
  usually needs a reverse DFA pass.
  [Regulator skips it](reference/OPTIMIZATION_CATALOG.md#match-starts-without-a-reverse-dfa)
  when the answer is already known: a fixed-width match starts its width
  before the end, a nullable pattern without assertions starts where the
  search started, and a one-character match that ends in a valid UTF-8 character
  starts at that character's lead byte.
- **Extended OnePass captures.** An anchored capture pass can use OnePass
  when each step has only one possible path and the tables fit the budget.
  RE2's OnePass handles at most 4 explicit groups.
  [Regulator's handles up to 31](reference/OPTIMIZATION_CATALOG.md#onepass-past-re2s-limits)
  (the Rust crate extended one-pass captures first, to 16). Beyond RE2's line
  and word assertions, Regulator's OnePass checks Rust's CRLF anchors and word
  boundaries and Java's and Trino's word boundaries. It also checks for a
  final line terminator with Java's `$` and `\Z` and a final LF with Trino's `$`.
- **Direct bounded backtracking.** For a program that cannot use OnePass,
  an unanchored leftmost-first matcher search requesting explicit captures
  can run one BitState pass on windows from 4 KiB up to the backtracker's
  unanchored limit. This saves separate forward, reverse and capture
  passes. The same idea appears in
  [Go's regexp](https://github.com/golang/go/blob/go1.20.14/src/regexp/exec.go#L534-L536)
  and, for anchored searches, in
  [RE2](https://github.com/google/re2/blob/972a15cedd008d846f1a39b2e88ce48d7f166cbd/re2/re2.cc#L825-L847).
  Keeping upstream's
  [256 Kibit visited bitmap](reference/REGULATOR_API.md#limits-and-defaults)
  limits this route to small programs (at most 63 lists) and keeps the pass
  linear.

## Use a specialized plan for a common shape

Many real patterns follow a handful of shapes: extract a URL's host, split
`key=value`, count runs of a character class, or test for one of a dozen
words. Compilation can recognize these shapes and build dedicated routes.

- **[Scan plans](reference/OPTIMIZATION_CATALOG.md#bounded-scan-plan)**,
  adapted from ClickHouse's regular-expression JIT, handle literals, character
  runs, optional pieces, and captures in a short, bounded program. A plan
  accepts a variable-length run only when no byte of the run can begin what
  follows it, so the run stops exactly where a backtracking match would.
  Plans also limit optional branches. Each unanchored search has a work
  budget and falls back to the ordinary engine if it exhausts that budget.
- **[Specialized matchers](reference/OPTIMIZATION_CATALOG.md#specialized-matchers)**
  cover literal alternations, fixed-width spans, ordered literals with gaps,
  word runs, and runs of one byte.
- **SQL `LIKE`** has its
  [own planner](reference/OPTIMIZATION_CATALOG.md#plan-per-pattern-shape). An
  exact match, prefix, suffix, contained literal or sequence of ordered
  literals gets a dedicated routine. Some patterns with `_` gaps qualify
  for a literal-gap matcher. More general patterns use a wildcard matcher.

Every specialized regex route must give the same results as the ordinary
engine, even on malformed UTF-8. Patterns without a specialized route run
on the shared engines.

## Make each DFA step cheap

A DFA step uses the current input byte to look up the next state. The table
layout determines how much work that lookup takes.

**A pointer table.** Eligible DFA searches keep a
[flat table of 64-bit entries](reference/OPTIMIZATION_CATALOG.md#absolute-pointer-table)
naming the next row. Tags in the low bits identify the state kind so a match
can stay in the loop. Its entries hold row addresses or
offsets, never compressed object references. With
`--enable-native-access=ALL-UNNAMED`, the table lives in native memory (JDK
Foreign Function & Memory API storage, not native code) and stores row
addresses; without it, the table is a Java `long[]` storing row offsets,
costing one more addition per step. See
[Runtime flags](GETTING_STARTED.md#runtime-flags) for setup and the
[FAQ](FAQ.md#should-i-enable-the-vector-api-or-native-access) for measurements.

**Object rows behind it.** Each DFA state is also a Java array of references
to the next states' arrays
([the Java form of RE2's pointer rows](reference/OPTIMIZATION_CATALOG.md#object-rows-with-an-integer-sidecar)).
Searches can step directly on these rows when no pointer table or paired
row is used. In both the object-row and pointer-table loops, an unbuilt
transition sends the search to a cold path that builds the state.

**Two bytes at a time.** For small DFAs on inputs of at least 256 bytes,
forward searches can use a
[bounded paired table](reference/OPTIMIZATION_CATALOG.md#bounded-paired-table)
holding composed transitions for pairs of byte classes. Bytes the pattern
treats alike share a class. A single table load advances the search by
two bytes. Brodie, Taylor, and Cytron first described this technique in 2006
for hardware DFAs; among RE2, `regex-automata`, PCRE2, and Hyperscan, none
builds a general two-byte transition table (Hyperscan's McClellan wide states,
which collapse linear chains, are the closest analog). Regulator can
build a bounded full table or pair two eligible rows. Repeated short matches
can disable pairing. Paired rows and a pointer table never run together.

**Self-loops.** Many searches spend long runs in a state that loops on itself,
such as `\C*` in RE2's `a\C*b` or UTF-8 `[^\n]*`. With the Vector API, a state
that exits on one to three bytes (or all non-ASCII bytes plus up to three
ASCII bytes), or stays on up to four byte ranges, can
[scan ahead to the next exit byte](reference/OPTIMIZATION_CATALOG.md#self-loop-exit-byte-scan)
instead of stepping byte by byte—the same idea as Hyperscan's McClellan
acceleration and the Rust crate's DFA acceleration. Regulator uses this for
counts, forward searches in a matching self-loop, reverse skips (on exit
bytes), and sampled long end-anchored or full-match searches. Counts of a
repeated character class such as `\w+` have a dedicated loop. See the catalog
for the exact eligibility and sampling thresholds.

**No lock on warm-cache reads.** Threads searching a pattern share its DFA
caches. RE2 takes a reader lock on each search. Regulator's readers load
one published table generation and
[take no lock](reference/OPTIMIZATION_CATALOG.md#copy-on-reset-readers), as in
read-copy update. A cache reset publishes new tables and leaves old ones to
searches already reading them. A reader that needs a missing transition
retries under the cache write lock.

## Why a JIT-compiled engine can compete

A JIT does not make code fast by itself. What it gives Regulator is
specialization after the pattern and workload are known.

**Each pattern shape gets its own code path.** Each regex language's
[compiled-pattern class is sealed](reference/OPTIMIZATION_CATALOG.md#sealed-language-classes-and-shapes),
with subclasses for shapes such as an exact literal, literal alternation,
fixed-width span, or scan plan. A call site that sees one pattern sees one
implementation, letting the JIT inline the route rather than dispatching
through a strategy switch.

**Generated bytecode goes further.** With `setGenerateBytecode(true)`, an
eligible pattern can compile to
[its own hidden JVM class](reference/OPTIMIZATION_CATALOG.md#generated-class-is-the-pattern):
plan operations become straight-line code and plan data become constants,
inspired by ClickHouse's regex JIT and similar to .NET's per-pattern code
generation. When a caller binds the compiled pattern as a constant
`MethodHandle`, the JIT can inline the pattern into its own loop—typically
about 1.5–2× faster than the default interpreted form once warmed up (see the
[README](../README.md#generated-bytecode)). See
[Generated bytecode](reference/REGULATOR_API.md#generated-bytecode) and
[Binding a compiled pattern](reference/REGULATOR_API.md#binding-a-compiled-pattern).

**The JIT targets the CPU it runs on.** Vector API scans compile to the
running CPU's SIMD instructions where supported. Some loops vary by
architecture, with [separate implementations](reference/OPTIMIZATION_CATALOG.md#one-compare-candidate-masks)
for Graviton's SVE and Intel x86.

**Reusing memory.** Matching reads the input `Slice` directly. Capture slices
share its storage, and a matcher reuses its capture buffer and
[workspaces](reference/REGULATOR_API.md#matching-apis) across matches, as the
Rust crate's
[`Cache`](https://github.com/rust-lang/regex/blob/regex-automata-0.4.18/regex-automata/src/meta/regex.rs)
and Go's
[pools](https://github.com/golang/go/blob/go1.22.0/src/regexp/backtrack.go)
do.

## Where Regulator does not win

The [README summary](../README.md#performance) puts Regulator ahead of every
comparator on Graviton with native access and reused patterns. Those are
geometric means, and the
[benchmark report](https://airlift.github.io/regulator/benchmarks/) shows the
rows where a comparator is faster. In the Regulator 2.4 preliminary results
below, ratios give Regulator's time divided by the comparator's time, with
native access enabled.
[Significance tiers](benchmarks/HOW_WE_MEASURE.md#significance-tiers) says
when the report calls a difference clear, modest, or a tie.

- **A single `find` on a short row.** The README summary covers `contains` and
  `count`, and on both platforms every reused everyday `contains` and `count`
  row against the crate is a Regulator win or a tie. A single `find` on a short
  everyday row is the clearest everyday loss. On Graviton the crate is clearly
  faster on 4 of the 14 everyday patterns (`delimiter`, `email`, `logLevel`,
  and `whitespace`), where Regulator takes 1.4 to 3.6× as long, the most on
  `logLevel` and `delimiter`. On Intel the crate is clearly faster on the same
  four and on `keyValue` (1.27×). The benchmark asks for the first match's
  bounds with `findInto`. On those four patterns this can run a forward DFA
  and sometimes a reverse DFA. The benchmark's `contains` and `count`
  operations and matcher iteration can use specialized paths, such as a
  byte table for `delimiter` or a literal matcher for `logLevel`.

  For `keyValue`, a single `find` uses the specialized scan plan. The cause of
  the Intel gap is unknown. The crate is also modestly faster on
  `trinoLiteral` (1.4× on Graviton, 1.5× on Intel), a gap
  under 5 ns per call on both. Regulator uses its exact-literal route here.
  The cause of this gap is also unknown.

  The JVM and native harnesses' own costs per call differ by under 1 ns,
  as the report's harness overhead table shows, so they explain little of
  these gaps.
- **Text processing against the Rust crate.** Of 104 text-processing rows on
  Graviton, the crate is clearly faster on 2 and Regulator on 31; most of the
  rest are ties. On Intel the crate is clearly faster on those same two rows
  and on `wild/bibleref/line`. On each platform the 104 rows exclude the two
  incompatible Sherlock workloads.
  - `wild/bibleref/short` (1.50× on Graviton, 1.95× on Intel) and
    `curated/11-unstructured-to-json/extract` (1.35× on both) involve
    capture searches on the bounded backtracker (BitState), which steps
    through character-class runs one byte at a time.
  - `wild/bibleref/line` (a modest 1.25× on Graviton, 1.41× on Intel) runs
    a capture search on each line. The matcher is reused, but each line
    requires a reset and a new search.
- **Other comparators.** On the report's everyday, text and stress rows
  with reused patterns, native RE2 is clearly faster only on
  `curated/11-unstructured-to-json/extract` and the adversarial
  `imported/rsc/no-exponential`. The JDK is clearly faster on a few
  capture-heavy text workloads, such as
  `curated/11-unstructured-to-json/extract` (2.7 to 3.4×) and
  `wild/bibleref/short` (1.6 to 2.3×). It is also faster on a greedy `.*` over
  a whole book (`imported/sherlock/everything-greedy`, 3.2 to 4.8×) and on a
  single `find` with `delimiter` or with `whitespace`. Joni is clearly faster
  on `imported/rsc/no-exponential` and, on Intel, `wild/bibleref/short`.
- **Adversarial patterns.** Rows built to stress backtracking engines are
  mostly large Regulator wins, but `imported/rsc/no-exponential` runs faster
  on the crate (2.1× on Graviton, 2.4× on Intel), native RE2 (1.8×, 1.9×), and
  Joni (3.6×, 3.0×). Regulator's candidate search verifies, falls back, and
  reads the input forward again. Summing the spans in its 25-byte input also
  builds a Regulator matcher for each call. The Joni harness does too.
  These timings include matcher setup without isolating its cost.
  The report groups these cases separately because they stress engines
  in ways most applications do not.
- **Compilation.** Regulator spends compile time on analysis and plans,
  building the bounded-repeat position automaton and the fixed-width
  rare-class scan up front where each applies. On the 14 everyday
  patterns it compiles more slowly than the JDK and Joni on every one,
  than native RE2 on 13, and than the crate on 3. A pattern used only a few
  times may never earn that back. See
  [How many uses does a pattern need to pay back its compile time?](FAQ.md#how-many-uses-does-a-pattern-need-to-pay-back-its-compile-time).
  The report also builds uap-core's user-agent parsers, each compiling all the
  browser rules or all the OS rules. Excluding the Regulator loop rows
  (a control that tries the rules in order without the prefilter),
  a build takes 66 to 600× as long as with the JDK, 11 to 64× as long as
  with Joni, and 1.1 to 1.4× as long as with native RE2. Once built,
  Regulator parses a whole uap-core test file faster than all three.
- **Warm-up.** The report measures steady-state performance after JIT
  warm-up. Even the default interpreted form can run more slowly until the
  JIT compiles its matching code. Each
  [generated class](reference/REGULATOR_API.md#generated-bytecode)
  needs its own warm-up. In separate measurements on short synthetic rows,
  it took hundreds of thousands to millions of rows to overtake the default
  interpreted form.
- **Shared caches.** Threads building missing states in the same DFA cache
  take turns. Repeated resets can slow other threads using that cache.
  See [How threads share a pattern's memory](reference/MEMORY_USAGE.md#how-threads-share-a-patterns-memory).

## Further reading

- [FAQ](FAQ.md)
- [Optimization catalog](reference/OPTIMIZATION_CATALOG.md)
- [Engine map](reference/ENGINE_MAP.md)
- [RE2 optimization registry](reference/OPTIMIZATION_REGISTRY.md)
- [Specialized scan plan](benchmarks/SCAN_PLAN.md)
- [Reverse DFA](reference/REVERSE_DFA.md)
- [Design decisions](../REGULATOR_DECISIONS.md)
- [How we measure](benchmarks/HOW_WE_MEASURE.md)
- [Investigating Regulator performance](benchmarks/METHODOLOGY.md)
