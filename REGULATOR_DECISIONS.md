# Regulator design decisions

This file records implemented design decisions, each language's authority, and
intentional differences from those authorities.

State what Regulator does and why. If performance drove the decision, include
at most one representative measurement and name the host and release. Give
each rejected alternative one line. Always credit the source of the idea and
list every known case where Regulator loses or runs slower as a result.

Leave campaign history, per-host result tables, sequences of experiments, and
plans for future work in Git history. Keep the wording of headings named in
`AGENTS.md`.

For RE2 and the shared matching engines, the default rule is to preserve
upstream RE2 behavior; the other languages follow their own authorities, as
Language Authorities describes. A Java adaptation must not
change which byte strings match, capture boundaries, parse behavior, or resource
fallback semantics.

**Contents**

- **[Language authorities and API](#language-authorities-and-api)**
  — [Authorities](#language-authorities)
  · [Byte-oriented API](#byte-oriented-java-api)
  · [Exceptions](#exceptions-at-api-boundaries)
  · [Matcher regions](#allocation-free-matcher-regions)
  · [Multi-pattern APIs](#immutable-multi-pattern-apis)
  · [Java representations](#java-representation-adaptations)
- **[Unicode](#unicode)**
  — [Properties](#pinned-unicode-properties)
  · [Case folding](#pinned-unicode-case-folding)
  · [RE2 property groups](#re2-unicode-property-groups)
  · [UTF-8 encoding](#utf-8-encoding-by-code-point)
- **[Languages](#languages)**
  — [RE2 any-byte escape](#re2-any-byte-escape-option)
  · [Empty matches](#re2-empty-match-options)
  · [Character boundaries](#empty-assertions-on-character-boundaries)
  · [Never-capture](#re2-never-capture-option)
  · [Rust](#rust-frontend)
  · [Java](#java-regular-subset-frontend)
  · [Trino regex](#trino-compatibility-adapter)
  · [Literal searches](#trino-regexp-literal-searches)
  · [Assertions and folding](#trino-text-dependent-assertions-and-full-case-folding)
  · [Trino LIKE](#trino-like-frontend)
  · [Malformed input](#malformed-like-input)
  · [Short literals](#short-like-literal-comparisons)
- **[Memory and concurrency](#memory-and-concurrency)**
  — [Budgets and caching](#memory-budgets-and-dfa-caching)
  · [Shared DFA](#shared-dfa-concurrency)
  · [Capture workspaces](#capture-workspaces)
- **[DFA transitions and fallback](#dfa-transitions-and-fallback)**
  — [Paired transitions](#bounded-paired-dfa-transitions)
  · [Row index](#dfa-row-index-without-a-divide)
  · [Pointer table](#bounded-dfa-pointer-transition-table)
  · [Count self-loops](#count-self-loop-exit-byte-scan)
  · [Other self-loops](#self-loop-exit-byte-skips-outside-counting)
  · [Start-byte scans](#once-per-count-start-byte-scan-selection)
  · [Repeated bails](#count-fallback-after-repeated-bails)
  · [Bit-parallel fallback](#bit-parallel-position-automaton-after-dfa-failure)
- **[Literal search and specialized matchers](#literal-search-and-specialized-matchers)**
  — [Inner literal windows](#minimum-inner-literal-search-window)
  · [Class pairs](#inner-literal-class-pairs)
  · [Byte gates](#inner-literal-byte-gates)
  · [Inner literal counts](#inner-literal-counts-to-the-literal-end)
  · [Class-run prefixes](#inner-literal-class-run-prefix)
  · [Window search](#window-literal-search)
  · [Required bytes](#short-window-required-bytes-reject)
  · [Required literals](#required-literal-absence-on-long-windows)
  · [Large alternations](#large-literal-alternations)
  · [Boolean matches](#boolean-partial-match-specializations)
  · [Every byte](#match-every-byte-shortcut)
  · [Rare classes](#fixed-width-rare-class-candidates)
  · [Class counts](#bounded-character-class-counting)
  · [Word runs](#word-run-plan)
- **[Prefix scans, vectors and start filters](#prefix-scans-vectors-and-start-filters)**
  — [Folded prefixes](#folded-prefix-candidate-scan)
  · [Folded runs](#folded-run-behind-a-start-literal)
  · [Vector prefixes](#literal-prefix-vector-scan)
  · [Probe bytes](#literal-probe-byte-selection)
  · [SVE masks](#candidate-masks-on-sve)
  · [Small byte sets](#small-candidate-byte-vector-scan)
  · [Start literals](#start-literal-filter)
  · [Start classes](#start-class-filter)
- **[Prefilters and multi-pattern matching](#prefilters-and-multi-pattern-matching)**
  — [Atoms](#prefilter-atoms)
  · [Source tree](#prefilter-source-tree)
  · [AND edges](#prefilter-tree-keeps-every-and-edge)
  · [Filtered collections](#language-specific-filtered-collections)
  · [Many-match states](#many-match-states-hold-their-own-matches)
  · [Byte scan](#many-match-byte-scan-runs-out-of-line)
  · [Set results](#set-matches-in-one-array)
- **[Matcher cursors and capture engines](#matcher-cursors-and-capture-engines)**
  — [Candidate starts](#bounded-candidate-start-cursor)
  · [Group zero](#reusable-group-zero-forward-cursor)
  · [Match start set](#match-start-set-for-dense-all-match-searches)
  · [BitState](#bounded-direct-bitstate-capture)
  · [OnePass captures](#extended-onepass-captures)
  · [State offsets](#onepass-next-state-offsets)
  · [Assertions](#text-dependent-assertions-in-onepass)
- **[Scan plans and generated classes](#scan-plans-and-generated-classes)**
  — [RE2, Java and Rust plans](#re2-scan-plans)
  · [RE2, Java and Rust kernels](#generated-re2-scan-kernels)
  · [Trino scans](#trino-specialized-byte-scans)
  · [Trino regex kernels](#generated-trino-scan-kernels)
  · [Trino LIKE kernels](#generated-trino-like-kernels)

## Language authorities and API

### Language Authorities

Each language has its own authority. Follow it for supported patterns except
where this file records a difference.

- **RE2** follows pinned upstream C++ RE2 and its goldens.
- **Rust** follows the pinned `regex` crate and its goldens, subject to the
  decisions in [Rust Frontend](#rust-frontend).
- **Java** follows the current JDK release's code. It takes precedence over
  the `Pattern` Javadoc. Compute properties as `Pattern` and `Character` do,
  even when a Unicode property happens to have the same members. See
  [Java Regular-Subset Frontend](#java-regular-subset-frontend) and
  [Differences from the JDK](docs/integrations/UNICODE.md#differences-from-the-jdk).
- **Trino regexp** follows Trino's Joni fork. Only Trino requires a
  case-by-case judgment of whether a fork behavior is a bug or Trino's intent.
  Record each decision in this file and in the [Trino
  reference](docs/reference/languages/TRINO_REGEXP.md).
- **Trino LIKE** follows Trino's `LikeMatcher` with optimization disabled,
  subject to [Trino LIKE Frontend](#trino-like-frontend).

The four regex languages apply their rules to
[pinned Unicode data](#pinned-unicode-properties). LIKE needs no such tables.

### Byte-Oriented Java API

Regulator takes `Slice` patterns and inputs throughout so callers control
encoding and avoid implicit copies. Compiling copies the pattern to protect
it from caller mutation. Matching borrows the input. Capture views can keep
its storage alive and reflect later writes. RE2 rewrites leave the input
alone and can return it unchanged on a miss.

Like the JDK, Regulator separates shareable compiled patterns from mutable,
single-threaded matchers. In place of C++ output parameters, callers can
keep a `MatchResult` snapshot, supply an `int[]` or reuse a matcher's buffer
for group zero and just the leading captures they need. Match offsets count
bytes from the start of the logical input, even in a region. Trino's
`position` operation, like SQL, counts code points from one. See the
[matching APIs](docs/reference/REGULATOR_API.md#matching-apis).

### Exceptions At API Boundaries

A failed compile leaves no invalid pattern to inspect. Regex syntax errors
throw `RegexpParseException` with a code and, when available, the offending
bytes and byte offset. `RegexpCompileMemoryLimitException` distinguishes budget
failures from other `RegexpCompileException`s. Invalid RE2 rewrites and failed
numeric conversions throw `RegexpRewriteException` and `NumberFormatException`
respectively, so callers can distinguish errors from a miss.

If a lazy reverse program exceeds its budget, searches use the submatch
engines without a reverse DFA, as in RE2.
A public `Re2Set` instead must be able to finish a search and report all
matching IDs. Upstream `RE2::Set` can report exhaustion during a search.
Regulator refuses the build unless the many-match DFA has room after its
initial tables to restore its start, current and next states after a reset. It
reserves space for three maximum-size states including all match IDs, plus the
retained hash table. As in upstream RE2, searches continue through repeated
resets. They never return partial IDs. A `RegexpMatchMemoryLimitException`
signals an invariant failure.

### Allocation-Free Matcher Regions

Keep the original `Slice` and explicit bounds. Even an empty search window
can need neighboring bytes for assertions. `RegexpMatcher.reset` binds a
region without a view, and a DFA miss needs none. Submatch engines can take
a view lazily. Snapshots retain the input and adjust offsets back to it.

Range overloads keep the entire input as context. Matcher regions normally
act like separate inputs, including at split UTF-8 characters.
[Rust](#rust-frontend) keeps the entire context. In
[Java](#java-regular-subset-frontend) without `(?d)`, `$` and `\Z` cannot
match at the start of a nonempty region that splits CRLF. The NFA tracks the
preceding CR with a flag so the DFA loop needs no extra check.

### Immutable Multi-Pattern APIs

Builders let even empty collections expose only an immutable, ready-to-search
object. Primitive ID arrays avoid boxed output lists. `FilteredRe2` requires
one encoding so all atoms and text share one canonicalization.

Upstream `FilteredRE2` requires an external atom scanner. Regulator supports
that API and also builds a `Re2Set` of quoted atoms for one-step matching.
When a capture search could skip the DFA, `firstMatchResult` first tests the
candidate with `find` (`contains` for Trino). Misses avoid capture work at the
cost of a second search on hits.

The fallback depends on which limit the collection reaches.

- When building a pattern's prefilter would exceed upstream's 100,000 visits
  to the simplified expression or the pattern's expansion budget, check the
  pattern on every input.
- If only the atom DFA exceeds budget, search the same program with the NFA.
  Work per byte grows with the atom count and each call allocates workspace.
  With or without a DFA, a built atom search cannot exhaust its search budget.
- If the atom program exceeds the budget or instruction limit, methods taking
  found atom IDs still work. `matchingPatternIds(input)` and
  `firstMatchResult(input)` throw `IllegalStateException` when they need that
  search. A one-byte budget rules out any nonempty atom program. The builder
  still tries compilation and records any available budget diagnostic.

See [multi-pattern matching](docs/reference/REGULATOR_API.md#multi-pattern-matching)
for the two APIs and budget diagnostics.

### Java Representation Adaptations

Java collections, arrays, garbage collection, integer sentinels in place of
special pointers and unsigned byte reads (`& 0xFF`) must preserve observable
RE2 behavior in tests. C++ logging and debug assertions are outside the API.

## Unicode

### Pinned Unicode Properties

All four regex languages read one database generated from Unicode 18.0.
Using the running JVM would change results on upgrade. Copying each
authority's tables would give the same character different properties in
different languages. Older snapshots can differ, including new names and
reclassified characters. The [Unicode guide](docs/integrations/UNICODE.md)
lists those differences.
Follow the generator's [version procedure](tools/unicode-database/README.md#moving-to-a-new-unicode-version)
when updating the tables.

Keep data in the database and language rules in the frontends.

- Java follows the JDK's property predicates, name normalization and
  `Character.codePointOf` algorithm for `\N{name}`. Name normalization uses
  pinned case mappings, including the unconditional mappings in
  `SpecialCasing.txt`. Constants for control names come from the JDK's
  `CharacterName` generator.
- Rust builds aliases by the `regex` crate's generator rules, so new Unicode
  properties can be named without waiting for new crate tables.
- Trino follows jcodings' generator, including its omission of `Bidi_Mirrored`,
  and keeps [Trino's additions](https://github.com/airlift/jcodings/commit/e81c0a3cc942bee1c8e4c07127b6b7f50d6c3b05).
  Its `java...` properties use Java's computations. ASCII-only property
  names need only ASCII case conversion. Regulator accepts property names
  longer than the fork's 40-character limit. Capture names exclude initial
  Unicode decimal digits.
- Trino uses pinned Joni's POSIX definitions, including `Alphabetic` for
  `alpha`. It keeps pinned Joni's `Word` without `Join_Control`, as
  Oniguruma's `doc/RE` defines it, despite Joni 2.2.7 adding it. Omitting
  ASCII symbols from `[[:punct:]]` breaks POSIX expectations, so only the
  bracket form adds those symbols, following Joni 2.1.14. See the [Trino
  reference](docs/reference/languages/TRINO_REGEXP.md).
- RE2's shorthand classes start with ASCII sets. Unicode folding can widen
  `\w`, but word boundaries stay ASCII.

Build immutable property ranges on demand and cache by canonical identity.
Matching uses compiled ranges. Java, Rust and Trino also share a table for
word assertions, initialized when first needed. Java character names load
separately so patterns without `\N{name}` need no name table.

### Pinned Unicode Case Folding

Use the same pinned data for matching and for canonicalizing filtered
collections so a prefilter cannot discard a match. The [Unicode
guide](docs/integrations/UNICODE.md) compares the rules.

Upstream RE2 uses Unicode 15.1 and the Rust crate uses 16.0. In Regulator's
Unicode 18.0 data, U+1DF95 joins the simple fold class of `ß`. As a result,
`(?i)[\x00-\x{FFFD}]` also matches U+1DF95 here.

- UTF-8 RE2 and Unicode-mode Rust use Unicode simple folding
  (`CaseFolding.txt` C and S). Latin-1 RE2 and Rust without Unicode mode fold
  only ASCII letters.
- Java's Unicode case classes group characters by the simple lowercase of
  their simple uppercase. Ranges also need the JDK's `GenerateCaseFolding`
  closing characters, including its explicit mappings from `İ` to `i` and
  `ı` to `I`. See the [Java reference](docs/reference/languages/JAVA_REGEXP.md).
- Trino follows Joni's full folding rule (C and F). Single-character classes
  can share RE2's tables because each S pair has the same full fold.
  [Trino full folding](#trino-text-dependent-assertions-and-full-case-folding)
  also handles sequences.

An explicit ASCII pair must keep its meaning beside other alternatives.
Upstream RE2 folds `[Kk]` again when merging `[Kk]|x`, adding the Kelvin sign.
Regulator merges only the two letters, as it does for Java's ASCII folding.
A Unicode case-insensitive letter still includes its whole case class.

### RE2 Unicode Property Groups

Default `\p` and `\P` lookup follows upstream `make_unicode_groups.py` and
`parse.cc`. Exact category abbreviations, major classes, long script names
and `Any` keep the RE2 vocabulary independent of Java aliases. Unassigned
characters have no entry in `UnicodeData.txt`, so `C` excludes them.

`setExtendedUnicodeProperties(true)` lets callers use
[Rust property names and sets](docs/reference/languages/RUST_REGEXP.md#unicode-properties)
without changing regex syntax. It preserves RE2's `Cs` and `\p{^...}`.
The one default name whose membership changes is `C`, which gains unassigned
characters. See the [RE2 reference](docs/reference/languages/RE2.md).

### UTF-8 Encoding By Code Point

Choose the encoding width by comparing the code point directly with U+007F,
U+07FF and U+FFFF. Testing a computed length instead triggers HotSpot
[JDK-8376400](https://bugs.openjdk.org/browse/JDK-8376400) on JDKs without the
fix. JDK 25 has it from 25.0.5 and JDK 27 from build 21. JDK 26 lacks it
through 26.0.2.1.
After inlining, C2 can narrow a range test and resume in the interpreter
with the wrong length on a trap. That can encode U+1F600 as `d8 80` and
make `^(😀)$` miss its own literal.

## Languages

### RE2 Any-Byte Escape Option

Keep upstream RE2's `\C` by default outside POSIX mode. Callers can
reject it with `BAD_ESCAPE` in either encoding by setting
`setAnyByteEscape(false)`. This keeps nonempty UTF-8 matches on character
boundaries in valid input. Latin-1 still treats each byte as a character.
[Empty matches](#re2-empty-match-options) need a separate rule because even
`\B` can split a character.

### RE2 Empty-Match Options

Upstream has no matcher or count API. Regulator follows the JDK for
`find()` iteration, `count` and `forEachMatch`, allowing an empty match at
the previous match end. `replaceAll` skips it like RE2's `GlobalReplace`.
`setEmptyMatchAfterMatch(false)` gives iteration in either encoding the
`GlobalReplace` rule, which Go's `FindAll` also uses.

Upstream permits empty matches inside UTF-8 characters.
`setUtf8EmptyMatchBoundaries(true)` filters the selected match in UTF-8
mode. When an empty match splits a character, an anchored search fails.
An unanchored search retries one byte later. The option also keeps
[`\B` on character boundaries](#empty-assertions-on-character-boundaries),
which keeps those retries linear and changes some results on malformed input.
A pattern with `\C` keeps only the filter, so its search can skip another
alternative at a split position and retry from each split, and a single call
can take quadratic time. A UTF-8 `FIND` set has no spans to filter, so it
rejects potentially empty patterns at `add` under this option. See the
[RE2 reference](docs/reference/languages/RE2.md) for context boundaries.

Only patterns that can match empty and need a filter use a separate subclass.
Linking it on every compile cost HotSpot inlining and slowed default one-shot
misses on Intel.

### Empty Assertions On Character Boundaries

A Rust search outside byte mode, and an RE2 UTF-8 search with
`setUtf8EmptyMatchBoundaries(true)`, skip an empty match that splits a
character only after selecting it, then search again one byte later. ASCII
`\B` can hold inside a character while failing at the boundaries around it.
So can the ASCII half-boundary pair `\b{start-half}\b{end-half}` between word
bytes: inside `☃` both halves hold, but after `a` the start half fails, and
before `a` the end half does. So `(?-u:\B)|.+z` over `(a☃)^k` found a split
in every character, and each new search reread the text that `.+z` kept
alive: one `find` over 16,000 bytes took 32,016,000 loop steps and 8,000
retries. The crate
also skips such matches, but searches again one byte past its previous search
start, and can rescan the rest of the text repeatedly.

The compiler gives such a program a rule: ASCII `\B`, and the ASCII non-word
side after a position that `\b{end-half}`, `\b{end}` and `\>` read, hold
before a continuation byte (0x80–0xBF) only at an edge of the engine's
context. Every other assertion bit is unchanged. The work becomes linear: the
`find` above takes 8,001 steps and no retries, and `count`, `forEachMatch`,
matcher loops and RE2's `replaceAll` become linear with it. A program that contains `\C` does not take the
rule, because the rule would let `\C` match where a skipped empty
alternative shadows it. A UTF-8 `Re2Set` takes the rule unless its program
contains `\C`.

- **Engines.** The NFA, OnePass and the DFA's state construction apply the
  rule where they compute assertion flags. A program with the rule has no
  BitState lists, so BitState never runs it and its loop carries nothing for
  the rule. The forward DFA reads the
  byte it consumes next. A reverse DFA's position follows the last byte it
  consumed, so it records a continuation byte in state bit 17, which marks a
  non-ASCII byte only in a DFA that quits on one and is unused otherwise. A
  reverse search that starts before a continuation byte takes the start
  states kept for a start after a non-ASCII byte. A decoding reverse DFA reads
  the byte from the text instead. The DFA's byte map keeps 0x80–0xBF out of
  every other class. The UTF-8 compiler splits no byte range across those
  edges, so this adds at most one class, and only to a program with one of
  these assertions. A reverse DFA that can quit on a non-ASCII byte keeps no
  such class: where a state needs an assertion, it quits or reads the text
  beside that byte, so it never reads the class.
- **OnePass.** OnePass builds its tables from the byte classes before that
  split. It marks each condition that needs the rule, and its empty-width
  check tests a marked condition against the byte in the text. Its tables
  keep their size, and its node limit, eligibility and charge are those of the
  program without the rule. When the split adds a class, a one-pass program
  retains the map without it.
- **Filter.** The post-selection filter stays for a search that starts inside
  a character, and for an assertion that holds both inside a character and at
  its end, such as ASCII `(?-u:\b{start-half})`, or an empty pattern. On valid
  UTF-8 the retry finds its next match at the character's end, unless the
  range ends first, so either costs at most three retries, from the second
  byte of a four-byte character. On stray continuation bytes, a retry can
  happen once per byte.

On valid UTF-8 one result changes, as a fix. A failed Rust `find(int)` no
longer leaves the retry position past an empty match it skipped, so for
`(?-u:\B)` on `aaéa`, `find(2)` fails and the next `find()` returns `1-1`, as
the [API](docs/reference/REGULATOR_API.md#findint-and-post-failure-state)
promises. Before, it found nothing. RE2 already restored that position.

Malformed input is stricter, though the rule holds only strictly inside the
context: RE2 `\B` on a lone `80` still matches at 0 and 1. RE2 `\B` on
`61 80 80` matches only at 3. A match cannot end before a stray continuation
byte through the rule's assertions either, so Rust `é(?-u:\B)` and RE2 `é\B`
no longer match `é` followed by the byte `80`, and Rust `a(?-u:\b{end})` no
longer matches `a` followed by it. An RE2 matcher region that starts or ends inside a character
cuts it into malformed bytes, so `\B` on `a☃` in the region `[0,3)` matches
only at 3. A region edge is then the only place where RE2 can still select an
empty `\B` inside a character; a `find(int)` start is not an edge.

**Costs.** OnePass's empty-width check now tests the rule's marker, and that
check is inlined into every OnePass search. The marker never fires for a
program without the rule, and the inner loops gain no instructions or stack
traffic, but the compiled search's frame grows by 16 bytes and its loops
move. In 2.4 development on r8i.large, OnePass capture patterns without the
rule took 1.3% longer with native memory and 2.5% longer with safe memory, in
the slower of the two code states the JIT produces. OnePass patterns with the
rule pay more, for the check itself, and an everyday RE2 OnePass row on
Graviton reaches the faster code state less often. A one-pass program whose
split adds a class also retains its separate 272-byte OnePass map.

A program with the rule that is not one-pass captures on the Pike NFA instead
of BitState, so BitState's loop stays as it was before the rule. A rule check
in that loop, never true for Trino and Java patterns, changed how the JIT
compiled it and slowed everyday Trino and Java capture extraction, most on
x86. The cost moves to the patterns with the rule: their captures that are not
one-pass run on the NFA, which is slower than BitState on short spans, such as
find-all with groups for `([a-zA-Z]+)(?-u:\B)(ing|ed|ly)(?-u:\b)`. We accept
that, because a program takes the rule only for an ASCII `\B` or ASCII end
boundary, in Rust outside byte mode or RE2 with the option. The change also
shifts the code layout of a Rust OnePass row on Graviton slightly.

The extra DFA class and the reverse start states move a few small-budget
thresholds. A search that loses a DFA there runs another engine with the same
results, and default budgets are unaffected. With compressed references:

- At 14 KiB, `(?-u:\B)` loses its first-match DFA: its initialization grows
  from 3,228 to 3,468 bytes, and its least budget from 14,113 to 14,833 bytes.
  `(?-u:\b{end})` and `(?-u:\>)` move from 14,131 to 14,851 bytes.
- At budgets in [15,682, 15,922), a count of `(?-u:\B)[a-z]+` over CJK or
  emoji text falls back to matcher iteration, because its DFA count now needs
  15,922 bytes.
- The dense count's match-start-set pass needs 216 bytes more for
  `(?-u:\B)|.+z` and 1,080 more for `(?-u:\B)[a-z]*`.
- A UTF-8 `Re2Set` with the option and `\B` needs 80 to 240 bytes more when
  the rule adds a class. In `FIND` mode, `é\B` needs 6,958 bytes instead of
  6,718, so `build()` throws at a budget in between.

**Rejected alternatives**

- Reading the byte from the text in the DFA needs decoding transitions there.
- Making `\B` a decoding assertion halved OnePass node limits.
- Rewriting `(?-u:\B)` as `(?-u:\B)(?:\b|\B)` cost such programs OnePass.
- Lowering the full boundaries to `\b` and a word side moved OnePass routes.
- A second copy of the OnePass loops breaks the one-path rule.
- The rule in the shared assertion evaluator moves the layout risk into code
  every engine shares and shifts the OnePass budgets of ruled patterns.

### RE2 Never-Capture Option

`setNeverCapture(true)` suppresses named captures too. This follows RE2's
documented rule for all parentheses. Upstream `parse.cc` checks only bare
parentheses and calls `DoLeftParen(name)` unconditionally for named groups.

### Rust Frontend

`RustRegexpParser` builds a private syntax tree and checks nesting before
translation to preserve the pinned `regex` crate's error precedence and
error kinds. Explicit stacks let callers raise the nest limit without
depending on Java stack depth. For deeply nested classes, `RuneRangeSet`
accepts O(n log² n) work on uneven unions near its merge threshold and
linear work per wide `~~` toggle to avoid more complex tree operations.

Regulator follows the crate's documented leftmost-first rule. On `ab`,
`a*a|a*b` matches `a`. The pinned crate factors out the variable-length `a*`
and returns `ab`. See
[rust-lang/regex#1400](https://github.com/rust-lang/regex/issues/1400) and the
fix in [#1401](https://github.com/rust-lang/regex/pull/1401). For other
exceptions see the [Rust reference](docs/reference/languages/RUST_REGEXP.md).

Preserve the crate's priority in greedy and lazy loops whose bodies can
match empty. RE2's flattening can try a lower-priority branch before exiting
the loop. In forward Rust programs each alternation on a cycle that consumes
no input gets its own instruction list, visited once per position. The parser
also keeps nested lazy repetitions separate when combining them would
change priority. RE2 programs keep upstream's order.

Accept `u32` counts and nested products beyond RE2's 1,000 cap. Counts above
the Java `int` range saturate at its maximum. Bound expansion by `maxMemory`
because estimating the crate's compiled size would still disagree near its
limit. The limits differ in both directions, especially for large Unicode
classes. At the default budget Regulator rejects some patterns the crate
accepts, including `\w{n}x` for large `n`. See
[Rust compilation options](docs/reference/languages/RUST_REGEXP.md#compilation-options).

Use one compiled type and the shared matcher for both crate APIs. Byte
mode permits arbitrary input, but Unicode constructs still read UTF-8.
Mark byte operations in the tree so the two can coexist. The pattern's
byte flag lets empty matches split characters and advance one byte at a time.
Outside byte mode, Regulator assumes valid input as the crate does, saving a
validation pass. Results on malformed input are unspecified, but [scan
plans](#re2-scan-plans) must agree with the ordinary engine.

Both modes keep the whole input as assertion context even for matcher
regions, like the crate's `Input::range`. Iteration skips an empty match at
the previous match end. Outside byte mode a search also skips empty matches
inside characters. An unanchored search retries one byte later. An anchored
call cannot move ahead and fails at a split character. The ASCII `\B` and
non-word side
[stay on character boundaries](#empty-assertions-on-character-boundaries), so
the retries keep a search linear.

Rust's CRLF anchors and word assertions run on the DFA and
[OnePass](#text-dependent-assertions-in-onepass). ASCII `\b` and `\B` use
RE2's flags. Unicode assertions need decoded neighbors because a malformed
side counts as non-word but can still invalidate `\B` or a half boundary.
See [byte mode](docs/reference/languages/RUST_REGEXP.md#byte-mode).

The lazy DFA in `regex-automata` quits on non-ASCII bytes for Unicode word
assertions. Inspired by [resharp's use of neighboring characters](docs/reference/OPTIMIZATION_CATALOG.md#unicode-word-assertions-decided-on-the-dfa),
Regulator keeps the DFA running on non-ASCII text in Rust, Java and Trino.

- Use ASCII flags between ASCII bytes and text edges. A forward DFA can
  also infer a word class from a lead byte when all its valid characters
  agree. Refine the byte map by lead length and class, continuation bytes
  and other bytes. Track an unfinished character until its bytes confirm
  the inference.
- Decode both neighbors for other transitions that need them, including
  reverse transitions and any decision to stop or report a match that
  would rely on an unconfirmed character. Cache the result by state,
  neighbor kinds and byte class in a lazy, budgeted table. A shared byte
  slot cannot distinguish those contexts.
- If a character contradicts the inference or a forward range ends just
  before a malformed character, retry on OnePass, BitState or the NFA.
  Never cache a text-dependent failure. After four consecutive unanchored
  searches with DFA failures on such a program, the matcher skips further
  unanchored DFA attempts until reset. A completed DFA search breaks the
  streak. When a literal cursor quits while checking an occurrence, the
  matcher can settle that occurrence on OnePass, BitState or the NFA without
  counting a quit if the cursor budget covers the maximum match length. Counts
  handle [quits separately](#count-fallback-after-repeated-bails).

Keep the text context last in the search loops and decoding behind a branch
on uncached paths. Passing it early and inlining decoding into transition
construction hurt register use and C2 inlining on Intel searches that never
decode.

### Java Regular-Subset Frontend

`JavaRegexp` parses the supported JDK `Pattern` subset directly. Falling
back to RE2 could silently change the meaning of rejected syntax. Compilation
snapshots the flags. As in the JDK, `UNICODE_CHARACTER_CLASS` implies
`UNICODE_CASE`.

Reject malformed UTF-8 patterns at the first invalid byte. Parse-error offsets
count bytes of the original pattern even after quote rewriting. The JDK
defines no behavior for malformed UTF-8 input, so matching skips validation
and leaves results unspecified. [Scan plans](#re2-scan-plans) must still agree
with the engine. Match positions count UTF-8 bytes. Unlike the JDK's UTF-16
offsets, they cannot fall between surrogate halves.

The shared matcher follows JDK region bounds, including the
[split CRLF exception](#allocation-free-matcher-regions). `find(int)` resets
to the whole input. After failure, resume at the last match end or the
region start, independent of the backtracker's temporary positions. After a
terminal empty match, further `find()` calls fail. The JDK's `start()` and
`end()` still report that match. Regulator invalidates group access as after
any failure. Captures report the last iteration used by the match. Retaining
abandoned iterations would make results depend on how the JDK compiled
equivalent patterns. See the [Java matching
examples](docs/reference/languages/JAVA_REGEXP.md#matching).

Use Java predicates for combining-aware word boundaries and line endings.
Word boundaries use the [shared DFA strategy](#rust-frontend). OnePass can
evaluate them and final-terminator `$` and `\Z`. Java-specific multiline
assertions require BitState or the NFA in the ordinary engine. The forward
DFA cannot evaluate Java's final-terminator assertions. Two `UNIX_LINES`
cases need less context.

- Multiline `$` uses the ordinary LF boundary, even within CRLF. Multiline `^`
  must also exclude end of input. Drop that extra test only when every
  successful path after it consumes a byte. The DFA and OnePass can then
  handle the caret.
- A final-LF `$` or `\Z` that ends every match can use the
  [reverse search](#trino-text-dependent-assertions-and-full-case-folding)
  shared with Trino.

Java and Trino compile unbounded repetitions of nullable bodies with an
explicit exit on an empty iteration, following JDK `Loop` and `LazyLoop`
and Joni. Each iteration restarts nested loops. Only a consuming path can
choose another iteration, and a lazy loop tries the exit first. Copying the
instructions reachable before consumption once per loop lets ordinary
program counters track progress. Those copies count against the program
budget and grow quadratically with nesting depth. Deep nests can exhaust
the default budget even when the JDK and Joni run them.

Java also stops counted repetitions on an empty iteration, even below
the minimum. Drop repeated empty groups and reduce bodies that can only
match empty to one test. Other nullable counted bodies need an exit on
each copy. With a minimum of two or more and every empty path passing an
assertion, reading backwards can change the result. Omit the reverse
program in that case.

Reject backreferences, lookaround, atomic groups, possessive quantifiers,
`\G`, `\R` and canonical equivalence because the bounded engines lack their
semantics. A nullable body with captures needs JDK capture resets the
program cannot express unless the maximum count is one. Grapheme clusters
need a separate segmentation algorithm. Reject lone surrogate escapes
because no valid UTF-8 text can contain one. Sets such as `\p{Cs}` still
compile. See [unsupported features](docs/reference/languages/UNSUPPORTED_FEATURES.md#why-features-are-unsupported)
for the individual reasons.

### Trino Compatibility Adapter

`TrinoRegexp` parses Trino's language directly and implements its operations
on `Slice`. Keep SQL registration, `CHAR` padding, blocks and error translation
in Trino. Keep Trino's replacement grammar and adjacent empty matches
separate from RE2 rewrites.

Validate a template only when a match needs it, so a miss returns the source
even for an invalid template. A pre-scan determines how many leading captures
the matcher retains. The bounded match records store only the referenced ones.
Size the result to the output. Cache one valid template up to 256 bytes per
pattern for reuse across rows. Stream callback results because their sizes are
unknown. See [Trino
operations](docs/reference/languages/TRINO_REGEXP.md#operations).

Trino leaves malformed UTF-8 unspecified. Reject malformed patterns at the
first invalid byte instead of treating broken sequences as literal bytes.
Skip input validation, but require every route to agree with the shared
engine's byte ranges. This includes classes containing surrogates, which
can match encoded surrogates only on malformed input.

For `contains`, two or more case-sensitive literals separated by unrestricted
dot-stars can share LIKE's ordered search if it fits the forward DFA budget.
Check each intervening gap against the engine's dot, which accepts some
ill-formed sequences. If all literals occur but a gap fails, search the
whole input with the engine. A later placement could still match. Other
operations keep their own routes.

The [Trino reference](docs/reference/languages/TRINO_REGEXP.md) gives the
examples behind these judgments.

- Keep Trino's ASCII shorthands, braced hex, brace-less properties outside
  classes and strict property spellings despite changes in modern Joni.
  See [Pinned Unicode Properties](#pinned-unicode-properties) for `Word` and
  bracket punctuation.
- Bound expansion with the shared 1,000 repeat limit, including nested
  products. Unknown letter escapes are literal only for ASCII letters.
- Follow modern Joni on dashes after ranges, incomplete `\u` escapes and
  octal overflow. Follow Oniguruma on decimal overflow. A wrapped number
  must never turn into a reference to an unrelated capture.
- Reduce directly nested `?`, `*` and `+` before count expansion. Pinned Joni
  also reduces `(?:x+?)+` to `x+?` and `(?:x+?)*` to `(?:x+?)?`. Omit those
  reductions, following
  [Joni](https://github.com/jruby/joni/commit/f7575010f3ca4deff55642f34062a9ea09783091)
  and
  [Oniguruma](https://github.com/kkos/oniguruma/commit/7dde69aef839ffa7ab12f5c14133f8c7dd28d237)
  on [Ruby #17341](https://bugs.ruby-lang.org/issues/17341). Thus `(?:a+?)+`
  matches all of `aa` where Trino matches each `a`.
- Use [Java's input-progress rule](#java-regular-subset-frontend) for
  unbounded nullable loops. Keep capture-sensitive loops supported even
  though Joni can extend a match by revisiting capture histories that
  bounded Thompson states discard.

Treat results that depend on lexer state, instruction layout or search
shortcuts as defects even when modern Joni still exhibits them.

- Parse braced properties independently of stale
  [lexer flags](https://github.com/airlift/joni/commit/807c62538b6b3d4b18d3f7b7edcae509cd109fc6).
- Resolve scripts by name despite Joni's
  [property ID collisions](https://github.com/jruby/joni/commit/416f5f9bcd8ce9482648702fbe428aa5ae0b51e6).
- Test [nested
  classes](https://github.com/kkos/oniguruma/commit/ce189d190417b783ba0e249eca7cc1875c012861)
  on whole characters and evaluate
  [boundaries](https://github.com/jruby/joni/commit/e97e5bf0bac9664d93fc13ac6c0d382e84cfab9c)
  after greedy dots against the actual neighbor.
- Respect counts even on empty groups and nullable bodies. A reluctant
  [zero count](https://github.com/kkos/oniguruma/commit/2b725c132854cd2e253321bd1bfc3dbac5647589)
  skips its body and a counted [empty capture](https://github.com/kkos/oniguruma/commit/ca64663ca8bb34ca7dc219d18ec6e475cca9dec8)
  must not end an enclosing loop by itself.
- Check later positions even for a dotall `.*` following only assertions.
  An optional prefix before multiline `^` must also search normally.

#### Trino Regexp Literal Searches

Use [LIKE's first-and-last-byte scan](#trino-like-frontend) for ordered
literals and, in all four regex languages, for contained literals and
dot-star spans. A frequent first byte makes `Slice.indexOf` stop too often.
Contained literals and dot-star spans share a search charged to the
forward DFA budget. Both keep `Slice.indexOf` for one-byte literals, searches
that do not fit the budget and windows below 64 bytes. Ordered searches probe
both ends even in short windows and use a word scan for one byte.

Widening a hit to its [dot-star span](docs/reference/OPTIMIZATION_CATALOG.md#dot-star-literal-span)
follows GNU grep's line search. Searching for each literal after the previous
one follows [Trino's `FjsMatcher`](docs/reference/OPTIMIZATION_CATALOG.md#ordered-literals).

Short rows favor the cheaper startup. Using the pair scan on every window
slowed RE2 and Rust `.*coolfunctionname.*` contains on r9g and r8i. Removing it
for those languages would lose the `.*Googlebot.*` gain on Apache logs on both
hosts. Exact literals keep their own route. Short exact spans normally use
`Slice.indexOf` unless a later probe byte selects the prefix scan.

- Pair scans for short exact spans lost on short r8i Russian rows including
  position, r9g log count and r9g tiny rows including `extractAll`.
- An r8i-only switch kept the unexplained Russian losses for little gain.

An AWS same-host sweep of the window on r9g and r8i, on real Apache log lines
cut to 16 to 256 bytes for `.*Googlebot.*` and `.*coolfunctionname.*` in all
four languages, put the crossover between 48 and 64 bytes: at 48 bytes and
below `Slice.indexOf` took 0.70x to 0.95x the search's time on r8i and 0.84x
to 1.01x on r9g; at 64 bytes it tied on r8i, at 0.995x to 1.04x, and took
1.11x to 1.16x on r9g; from 96 bytes up the search won by up to 2.9x.

The pair scan lost these cases against first-byte substring search or,
for ordered literals, in-loop verification. The ordered comparisons
exclude the regexp gap check.

- r8i lost on Russian ordered rows and `russian/dotstar-low-selective`
  (`-то`) contains. `english/ordered-none` (`Yeah`, `there`) lost against
  the faster of two observed modes on r8i.
- `english/dotstar-low-none` (`waffles`) lost on r9g contains and on r9g
  and r8i count. The cause is unresolved.

Verify candidates by 8-byte words, two 4-byte reads at lengths 4–7, and
individual bytes below that. Compared with byte verification, the nginx
IP literal `173.203.157.20` lost on r9g and r8i because most candidates fail
at byte two. r8i also lost on GH Archive `"PullRequestEvent"` and LIKE
`WILDCARD_CHAIN`.

- A second-byte early exit helped r9g but slowed r8i GH Archive.

### Trino Text-Dependent Assertions And Full Case Folding

Trino's multiline `^` matches at input start, even on empty input, and after
internal LF only. Use the DFA's two spare empty-width bits for forward and
reverse Trino line flags and distinguish terminal LF in the start cache.
Resolve the pending boundary when building a transition so warm searches pay
no language test. Count a lone multiline
`^` as one plus the internal LFs. Multiline `$` uses the ordinary LF rule.
[OnePass](#text-dependent-assertions-in-onepass) can evaluate multiline `$`,
final-LF `$` and word boundaries, but lacks the special multiline caret. Like
the DFA, it uses Joni's boundary set, including six Latin-1 numbers beyond
`Word`.
The DFA shares [Rust's decoding strategy](#rust-frontend). For eligible
patterns that cannot match empty, a DFA count avoids allocating a matcher.
If that count gives up, the matcher skips the forward DFA.

Keep final-LF `$` in the forward program. Boolean terminal-literal plans can
compare at the end and just before a final LF. For more general expressions,
use RE2's reverse search for an end-anchored match. This also serves Java's
`UNIX_LINES` final-LF assertions.

- Apply [Hyperscan's lowering](docs/reference/OPTIMIZATION_CATALOG.md#reverse-only-search-for-a-final-line-end)
  of the terminal assertion to `\n?\z` only in the reverse expression.
  Every alternative must end that way with no such assertion elsewhere,
  no other unsupported DFA assertion and no [Java counted
  repetition](#java-regular-subset-frontend) whose match depends on the
  reading direction.
- For an unanchored window ending at its context end, search backwards
  from there. The optional LF preserves possible starts. A start anchor
  or stripped prefix requires the window start. Otherwise a boolean search
  can stop at the first start it finds.
- The longest reverse match finds the leftmost start. Infer group zero's
  end only if the pattern cannot consume LF. Otherwise, or for captures,
  run the original program anchored there, since the lowered span can
  include an extra LF.
- Other windows and anchored calls keep the original program. So do
  searches where the lazy reverse program exceeds budget or its DFA fails.
  Defer the [long-window literal check](#required-literal-absence-on-long-windows)
  until reverse failure on eligible windows.

This costs another simplification and can replace one BitState capture pass
with two searches. On Graviton and Xeon, Trino host replacement without its
scan plan slowed down because the reverse DFA reads the URL backwards before
the anchored capture pass. Keeping only the original forward program also cost
time on Trino host-and-port extraction on Graviton, where results were
bimodal. The same choice sped up Trino rust-src-tools searches.

- Omitting the reverse DFA slowed Trino's rebar `\w$` (1 MiB) and medium rsc
  (32 KiB and 1 MiB) misses and Java's per-line `(?d)^.*$` searches on Graviton
  and Xeon.
- A second lowered forward program displaced faster routes on Trino
  rust-src-tools.

Keep the shared boolean OnePass loop separate so avoiding capture scratch
arrays does not depend on HotSpot eliminating allocations at mixed call sites.

[Trino's regexp documentation](https://github.com/trinodb/trino/blob/c7503d170344c4e266f03fdb39e53c82aa7e3594/docs/src/main/sphinx/functions/regexp.md)
leaves case folding unspecified. Follow [Oniguruma's rules](https://github.com/kkos/oniguruma/blob/4ef89209a239c1aea328cf13c05a2807e5c146d1/doc/RE)
with [pinned full folding](#pinned-unicode-case-folding). Joni's Unicode 4.1
tables differ in both directions. Both `ẞ` and U+1DF95 fold to `ss` only in
Regulator. Regulator pairs `Ɂ` with `ɂ`, while Joni pairs it with `ʔ`. SQL
`upper` and `lower` do not define regex folding. Match the original bytes
without a Java string conversion.

Fold a literal run as one sequence. Escapes, quotes and other syntax that
preserves adjacency must not change a match. A change of `i` ends the run.
Preserve run boundaries through simplification wherever a fold could cross
them. For multi-character folds, share suffixes in the forward graph and
prefixes in the reverse graph to keep size linear in the folded length.
Simple folds keep the ordinary compiler.

Follow Joni's class order. Finish set operations, fold once, then complement
a negated outer class. Positive classes can also match whole-character
spellings of a member's fold, confined to that class. Negated classes consume
one character. Bare class and property escapes stay unfolded.

Do not reproduce pinned Joni's tokenization effects that split escapes, quotes
or mixed-width text, limit expansion by position, merge repeated runs,
mishandle Greek iota subscripts or consume part of a fold. See
[Trino folding rules](docs/reference/languages/TRINO_REGEXP.md#unicode-data-and-case-folding)
for the run boundaries and
[matching differences from Joni](docs/reference/languages/TRINO_REGEXP.md#other-matching-differences-from-joni)
for the tokenization examples.

A nullable expression before `$` or `\z` must still try the end of input.
Pinned Joni can round its search start past the last candidate inside a
multibyte character. Follow [Oniguruma's fix](https://github.com/kkos/oniguruma/commit/b77e5f34d3640ae46cc63b71f08aafe5362c7092)
for [Ruby #8210](https://bugs.ruby-lang.org/issues/8210).

### Trino LIKE Frontend

Parse SQL LIKE directly and match the entire input. Translating to regex
would introduce a second escape grammar and different malformed-input
rules. Reject malformed pattern bytes at the first invalid offset because
Trino's replacement decoding gives them no specified meaning. Allow any
Unicode scalar as the escape, including supplementary characters beyond
Trino SQL's single UTF-16 unit. See the
[LIKE reference](docs/reference/languages/TRINO_LIKE.md).

Normalize wildcard runs. Use direct comparisons for exact, prefix and suffix
patterns. For `_`, use a literal-gap plan where possible and a dedicated
wildcard automaton otherwise. General wildcard matching shares one growable
workspace per thread across immutable patterns. First use and growth can
allocate.

Testing literal patterns directly follows Rust, .NET and Trino. For contains
searches of two or more bytes, use [Muła's word
scan](docs/reference/OPTIMIZATION_CATALOG.md#call-free-pair-word-scan) on the
first and last bytes, as in RE2's front-and-back prefix scan. Combine it with
Mycroft's zero-byte test and memchr's overlapping final load. Verify
candidates outside the loop so C2 can unroll it. Switch to Knuth–Morris–Pratt
when failed comparisons exceed the bytes covered plus a fixed allowance,
bounding work on long partial matches. Interpreted one-byte contains uses
the word scan of `Slice.indexOf`, on the backing array.

AArch64 C2 cannot encode the negated SWAR constant as an immediate and can
rebuild it on every word. Read the positive constant from a field so C2 can
keep it in a register.
[`klauspost/compress` and the Go compiler report](docs/reference/OPTIMIZATION_CATALOG.md#swar-constants-held-in-registers)
describe the same problem on ARM. Interpreted one-byte contains is a
deliberate exception: it keeps the in-loop constant of the `Slice.indexOf`
scan it replaced until a measurement on the AWS hosts shows the field form
is faster there.

The pair scan beat `Slice.indexOf` on the normative rows overall on r9g and
r8i. It saves work when the first byte is common but does extra work when it
is rare. Against `Slice.indexOf`, r8i lost on English `low-selective` and two
32 KiB edge controls, `CONTAINS_ABSENT` and `CONTAINS_LATE`. Both edge losses
are accepted exceptions. The extra late-hit cost remains unexplained.

- `Slice.indexOf` alone lost to Trino LIKE on common first bytes.
- In-loop checks blocked unrolling and lost on long x86-64 GH Archive rows.
- Switching from one probe to two on dense hits lost on short r9g Chinese rows.

Share the split scan across ordered literals, the first literal of a gap
plan and [regexp searches](#trino-regexp-literal-searches). Ordered
one-byte literals use a word scan. LIKE's `%` can ignore intervening bytes.
Only regexp `contains` has to check those gaps.

Compared with in-loop verification, the split cost time on frequent
candidates, including TPC-H Q13 on r9g and r8i for interpreted and
[generated LIKE](#generated-trino-like-kernels). Generated searches also
lost on r8i Russian `mid-selective` and r9g `WILDCARD_CHAIN` and Apache
`high-none`. Interpreted searches lost on r8i Russian ordered rows and
`MIXED_LATE`, and r9g `ORDERED_LATE`.
On r8i, `BenchmarkLiteralGapMatcher` lost three dense and six late 32 KiB
cases with no Trino comparison. The late cases have no first-byte hits in
the filler, like `CONTAINS_ABSENT`.

- Splitting only the first ordered literal helped Q13 but gave up gains
  across ordered LIKE and regexp searches.
- A literal-count cutoff misses the effect of candidate distribution. The
  ordered scan with in-loop verification lost to the DFA on a C8i
  dense-at-start 32-literal match. Sparse and late misses favored scanning.
- Switching to the DFA at run time for hits near the cursor grew C2 code on
  C8i and C9g and slowed other cases.

#### Malformed LIKE Input

Count each maximal invalid UTF-8 subpart as one character for `_` and `%`,
following Unicode chapter 3 and the WHATWG Encoding Standard. It matches
no literal, even U+FFFD. Trino's wildcard matcher can swallow ASCII or fail
inside `%` where its byte scans succeed. JVM replacement decoding also
groups encoded surrogates differently. One width rule keeps every plan
and wildcard normalization consistent.

Every ASCII or lead byte starts a character under this rule, so a valid
literal found by byte search always covers whole characters. Only plans
that count characters need the width calculation. Compare supplementary
literals as whole characters too. The one known matching difference on valid
UTF-8 is in patterns containing `_`. Trino's NFA compares literals as UTF-16
units, so a supplementary literal between wildcards never matches. See
[LIKE input examples](docs/reference/languages/TRINO_LIKE.md#utf-8-and-malformed-input).

#### Short LIKE Literal Comparisons

For exact, prefix and suffix literals of 1–16 bytes, store the first and
last comparison words directly in the pattern. This combines .NET 5's word
comparisons with [overlapping loads from glibc and memchr](docs/reference/OPTIMIZATION_CATALOG.md#short-literal-in-two-words).
Check input length before reading them because the reads skip `Slice` bounds
checks. Longer literals use `Slice` equality. Keep complex matchers behind
a helper so the short comparison stays small enough to inline.

Keeping complex matchers behind the helper sped up six-byte suffixes in
the interleaved profile. Against the
short-kernel prototype, short exact and prefix matches cost more in mixed
profiles across the C8i, C8g and C9g study. C8g also lost on ordered matching,
interleaved literal gaps and some long literals, including the interleaved
512-byte suffix with overlapping fork ranges. C9g exact compilation plus first
use lost against the pre-kernel control. The cause of each timing change is
not established.

- Per-read checks cost the win over Trino on Graviton TPC-H `PROMO%` and `%BRASS`.
- A separate comparator object added an allocation per short pattern.
- Merging comparison branches hurt short ARM exact and prefix matches
  and left the Intel literal-gap regression.
- Switching on concrete matcher types exceeded HotSpot's hot inlining limit.

## Memory and concurrency

### Memory Budgets And DFA Caching

The regex languages default to a 24 MiB planning budget, three times RE2's
8 MiB. Simple patterns pay only for what they use. The limit bounds the
charges for a shared pattern, its programs, plans and DFA caches regardless
of thread count. Each concurrent capture search gets a separate allowance.
The pattern's own copy of the source bytes is uncharged. VM layout, allocator
and GC overhead, and old tables awaiting collection can all affect actual
memory use.

**Choosing a budget.** The default limits the cost of a hostile or accidental
pattern while admitting every published benchmark pattern. A pattern that
needs more fails with `RegexpCompileMemoryLimitException`, even if it fits a
larger budget such as 32 or 96 MiB. When a lower bound is provable, the
message reports it, rounded up. Compilation may need more.

- `curated/10-bounded-repeat/context` and its compile sibling get a separate
  96 MiB [row budget](docs/benchmarks/METHODOLOGY.md#memory-budgets). Search
  slows at 72 MiB and below. On r9g and r8i, 24 MiB versus 32 MiB means fewer
  resets but more bails and slower counts through both `count()` and Rebar.
  The Rebar count thrashes at both budgets.
- English and Russian `unicode/overlapping-words` use the default because
  [class-run captures](docs/reference/OPTIMIZATION_CATALOG.md#class-run-alternation-captures)
  need no matching program. RE2, Java and Rust `dictionary/search/english-10`
  and its compile sibling also fit. At 24 MiB the pattern drops the reverse
  program's input and plans captures over a bounded window of slots. RE2 and
  Rust searches can be slightly slower than at 32 MiB on r9g and r8i.
- HotSpot typically disables compressed object pointers above about a 32 GB
  heap. Without compression, larger reference rows make Trino `url/search`
  reset at 16 MiB and give back its pointer table at 24 MiB, slowing safe mode
  (no native access) on r9g and r8i. Rust `curated/13-noseyparker/single`
  loses states that fit with compressed pointers. In 2.2 development at 24 MiB
  it took 2.2 times its 32 MiB time on r9g and 2.4 on r8i. A 30 MiB
  `setMaxMemory` keeps that graph.
- A 16 MiB default slows `url/search` across languages and `english-15`.

**Program charges.** The forward program gets two thirds and reverse search
one third. An eager inner or window literal search takes its space from the
reverse third. The pattern keeps no original parse tree. It retains the
normalized reverse input only if eligible and small enough for the remaining
share, releases it once lazy compilation finishes or fails and drops a reverse
program that does not fit. A forward program that cannot fit fails compilation
unless a specialized matcher can answer without it, as for
[large literal sets](#large-literal-alternations).

Each program pays 2,728 bytes for fixed storage, including the program,
bytemap, minimum word array and flattening setup, sized with uncompressed
references. Instructions are packed 8-byte words throughout. Each stage
divides the remaining share by its charge per instruction, up to its limit.

| Stage | Charge per instruction | Limit |
| --- | --- | --- |
| Before flattening | 72 bytes, 24 for overlapping word arrays during doubling and 48 for flattening scratch or Java and Trino nullable-loop storage | 2^24 |
| During emission | 49 bytes, 16 for the block and final word, 2 for the output list ID and 31 for lazy no-submatch NFA tables | 2^28 − 1 (28-bit output) |

Flattening releases the old words and scratch before building the retained
arrays. The charges cover the program's peak when flattening emits no more
instructions than it receives or at least 64/41 times as many. Between those
sizes the evidence is empirical. Constructed cases stayed within the share.

RE2 charges 8 bytes per instruction, plus 2 for list heads in programs of at
most 512 instructions, and has no post-flattening check. Copying epsilon
closures can make nested lazy loops over nullable bodies grow quadratically,
so Regulator stops as soon as the emitted words exceed their allowance.
Java and Trino end such loops on an empty iteration, keeping closures
separate. Their [growth comes before flattening](#java-regular-subset-frontend).

Simplification checks counted expansions as it builds them, allowing the
compiler's instruction limit and twice that many node visits. These lower
bounds never reject a pattern the compiler would accept. Unlike RE2's
compiler, simplification skips copies in eliminated no-match branches. Each
class copy counts once, so `\p{L}{1000}x` can pass this check and fail
compilation at the default. Compilation precedes expression analysis to bound
the repeated traversal of class ranges.

**DFA allowance.** The flattened charge, required prefix shift table,
OnePass tables and retained plans reduce the space available to the DFA.
A required prefix shift table that cannot fit fails forward compilation.
Optional accelerators can be left out without changing results. A plan that
yields to the forward DFAs declines if it would prevent either DFA from
initializing when it could do so without the plan. This check includes
start-byte tables. A non-positive internal compile budget gives the DFA RE2's
default 1 MiB.

Forward first- and longest-match DFAs get half each. A set's many-match DFA
or a reverse longest-match DFA gets the whole program allowance. The latter
can lend half its free state memory to a
[reverse many-match DFA](#match-start-set-for-dense-all-match-searches)
and reclaim it before refusing a state.

As in RE2, initialization needs room for 20 states of the estimated maximum
size after fixed costs, two queues, the stack and any start-byte tables. This
avoids constant restarts. The preliminary budget check omits forward
start-byte tables, so construction can still fail. The program remembers a
failed budget. Ordinary searches then use other engines.

- Longest match needs a priority mark per list plus one for the unanchored
  split, capped at RE2's one per instruction. Reverse search needs no
  start-byte walk. Its stack adds one slot per FAIL and two per ALT to
  RE2's continuation, start and mark slots, even though flattening removes
  ALTs.
- For many-match, the gate counts lists and a separator. Charging all
  possible match IDs twenty times would exclude runnable sets. Each actual
  state pays for the IDs from the preceding queue or
  [its own](#many-match-states-hold-their-own-matches).
- Public `Re2Set` construction also requires room beside the reset tables
  and retained hash table for three maximum states including all IDs
  (start, current and next). A built set continues through slow resets
  without exhausting its budget. An internal filtered atom search can
  compile for NFA alone.

**Growth and reset.** Like RE2 and Rust's regex-automata, Regulator charges
states as it builds them. After the gate, state and transition arrays start
at one row per instruction, subject to the transition limit, a minimum of
16 and an initial cap of 256. They grow at most twofold, stopping at one row
per instruction before growing beyond it. Growth must fit before allocation.

- Price each extra row with the generation's average Java state excluding
  backing tables, at least the smallest state, plus any new pointer row.
  Reserve the entire hash-table doubling past three-quarters occupancy.
- Unconditional doubling wastes empty rows and can force resets on URL searches.
- Prorating hash growth underfunds the first state past the doubling point.
- To bound copying, grow by at least one row or a thirty-second of capacity
  rounded down, whichever is larger, unless a capacity limit intervenes.
  A smaller funded step leaves that space unused and counts as exhaustion.
- Floors of 1/8 or 1/16 cost RE2's URL search its pointer table at 16 MiB.

A full cache [can release its pointer table](#bounded-dfa-pointer-transition-table)
or reset. Reset refunds states and excess Java rows but keeps the hash
table's capacity and charge. Repeated slow resets can send an ordinary
search to anchored OnePass, BitState on a short window, the
[position automaton](#bit-parallel-position-automaton-after-dfa-failure)
for eligible boolean or group-zero searches, or finally the Pike NFA.

**Capture memory.** Each search gets the forward share alongside the caches.
BitState lowers its [anchored text limit](#bounded-direct-bitstate-capture)
to fit. Smaller budgets can send longer captures to the NFA, including
`(a+)(b+)`, `(?:(a)|a)*` and `[0-9]+.(.*)`. Unanchored searches also have a
32 KiB bitmap limit.

Unlike RE2 and the Rust crate, Regulator plans for both NFA threads and
slots. Track the caller's slots through the highest surviving CAPTURE.
Removed trailing groups, as in `(a){0}`, are unset and cost no slots.
Removed groups below a surviving group keep theirs.

- For P instructions and stack length S, the thread bound T is byte ranges
  plus alternate matches, matches, CAPTUREs and one. A bounded pass over K
  slots charges `(T + 1) × int[K]` for threads and best match, plus
  `6 × int[P] + 2 × int[S] + 2 × int[T + 1] + Object[T + 1]` and 448 bytes
  of objects including a region view. The allowance covers peak live storage.
  Each pass can allocate a transient search object.
- Prefer one ordinary pass with doubling thread tables and cached group-zero
  queues. If needed, size tables up front for one bounded pass. Otherwise
  keep group zero and the widest window of other groups that fits. Rewrite
  a `long[P]` copy to renumber those slots and move all others out of reach.
  Only slots 0 and 1 and queue order decide the winner, so passes agree.
- Group zero plus one group always fits for admitted programs of at most 41
  instructions. Group zero alone needs less. Larger programs with no fitting
  plan fail compilation, which can set the minimum budget for 40 copies of
  `(a)`.
- For a caller buffer longer than the pattern requires, copy up to 64
  needed slots outside the allowance to preserve OnePass eligibility
  (up to 272 bytes with compressed class pointers). Wider programs use the
  caller's array directly.

**Retained size.** `retainedSizeInBytes()` estimates reachable storage with
`SizeOf`, using program arrays and current DFA charges plus objects those
charges omit. It excludes shared static tables, superseded Java and native
tables and generated class metaspace. Instance sizes follow the VM. With
compact headers, array elements start 12 bytes in. Charging a 16-byte header
slightly overstates array sizes.

The lock-free estimate reads the published tables and the version of the
reverse many-match DFA loan before and after reading the charge, with
load-load fences. Growth is charged before publication and refunds follow
replacement behind a store-store fence. The estimate retries if the tables or
version change or the version is odd. After repeated races it counts the whole
finite state budget. It can miss concurrent growth of the cache for decoded
word assertions. Plain long reads rely on 64-bit HotSpot.

### Shared DFA Concurrency

Threads can share a compiled `Re2`. Each DFA publishes a volatile root with
final fields. Readers take one snapshot per attempt. Writers hold the cache
mutation lock, fill empty slots in place and publish a new root on growth or
a change of transition tables, sharing unchanged arrays. Reset publishes
fresh tables and leaves old readers alone. This combines RE2's write-once
transitions with the snapshot principle of Slingwine and McKenney's
read-copy update and the JDK's `CopyOnWriteArrayList`.

RE2's shared lock and other reader registration schemes cost a store-load
fence per search. In 2.1 development on Graviton, registration cost about
10 ns per search. Readers here never wait for writers or vice versa.
A reader retries as an exclusive search only for missing data, to request
paired rows or a pointer table, or in a count to judge other searches' resets
for table release. Cache versions keep queued builders from repeating work.
Writers reload the root after any step that may publish one.

- Publication exposes all prior writes. Each slot in a generation is written
  at most once, so a racing reader sees it empty or final. References and ints
  cannot tear. The
  [pointer table rules](#bounded-dfa-pointer-transition-table) cover plain
  64-bit entries and self-loop descriptions.
- Check racy references for null and bounds. A shared object row can name
  a state beyond an older root's arrays. Treat it as missing. Caches for
  Unicode word assertions must belong to the reader's generation.
- A pointer table starts zeroed and backfilled. Check entry and exit rows
  against the same root. Intermediate edges stay within the table, so only
  heap segment bounds checks remain. The root keeps the heap array or
  automatic native arena reachable, with a reachability fence for native use.
- Readers can race on performance hints. Scan counters are opt-in for tests.
  [Skip windows](#count-fallback-after-repeated-bails) use compare-and-set
  so concurrent callers cannot overdraw them.
- An inner literal pass reads one reverse and one forward root, or just the
  reverse for [counts ending at the literal](#inner-literal-counts-to-the-literal-end).
  If it cannot finish, the searches can run separately.

**Cost of old snapshots.** A reader keeps its original root. Each exclusive
frame can retain the root it passed down until return, and a fused count
keeps its starting root throughout an attempt. Call depth is fixed. Each frame
holds at most one root per DFA for at most two DFAs, regardless of matches and
resets. Charging old roots would require registering readers.

A refund can leave an old root sharing arrays that new states fill. It can
therefore reach one Java allowance plus its paired rows (at most 64 KiB)
or heap pointer table (at most another allowance). Superseded heap tables
become ordinary garbage with no aggregate cap. Reset can force a busy DFA
to regrow its Java tables even when it keeps its pointer capacity.

Decided (Dain, 2026-11-06): use copy-on-reset in both memory modes. Bound
counted native memory to three times the newest [pointer-table
segment](#bounded-dfa-pointer-transition-table). In both native and safe mode,
a reset publishes fresh tables. A superseded native segment stops counting
once the collector finds it unreachable, but the JDK common cleaner frees it
later. Actual use can exceed the bound during reset storms or collector
starvation.
This lag is accepted. A shared arena with reader tracking is the alternative
for a strict live bound. Process-wide direct-memory pressure can still
force collection, retries and allocation failure.

### Capture Workspaces

A non-thread-safe `RegexpMatcher` privately reuses OnePass scratch,
BitState's bitmap, slots and jobs, the NFA's queues, stacks, best match
and thread arena, and up to 16 longs for a position automaton wider than
two words. Workspaces retain neither input nor caller arrays. Each fits the
forward share, but keeping both BitState and NFA scratch can cost about twice
that share. An exceptional NFA exit invalidates its workspace before the
exception escapes.

Decided (Dain, 2026-12-12): without a matcher, borrow BitState and NFA
workspaces from the forward program. As in the Rust regex crate, repeated
searches such as `findResult` avoid allocating program-sized arrays on every
call. Only programs planned for capture searches get a lazy pool. NFA-only
atom searches allocate their queues per call. Without a matcher, OnePass
allocates fresh scratch on each capture call that needs a copy.

- Each engine has eight slots. Taking clears a slot atomically. A search
  that finds no workspace builds one. Return to an empty slot on success
  or no match. Drop the workspace on exception, a full pool or if keeping it
  would exceed the pool's byte limit. No search waits for another or shares a
  borrowed workspace.
- The pool counts toward `retainedSizeInBytes()`. Idle workspaces together
  fit one forward share. An idle BitState workspace can crowd out every
  subsequent long NFA search, forcing repeated allocation, or vice versa.
- Eviction could force reallocation on every call alternating the engines.

BitState keeps the largest bitmap and job stack and clears only the bitmap
words in use. Its limit includes the larger pooled object, a separate
two-slot array for boolean and group-zero searches and the old stack during
growth. This can lower some programs' text limits. Pooled workspaces use
exactly the requested capture width to avoid tracking and undoing unreported
slots. Changing width replaces the capture array. A matcher keeps its widest
array and needs no second one. Drop unsuitable bitmaps and arrays before
replacing them. The NFA likewise
releases incompatible capture tables before changing width or adding
group-zero queues beside oversized tables.

If warm-up never grows a reused stack, C2 can replace the grow call with a
trap and spill more values. In 2.3 development on Graviton, the uap-core OS
parse with simplified Java-syntax rules ran about 2% slower than with fresh
stacks in most JVMs. The same rules in RE2 syntax ran faster than with fresh
stacks.

- Simulating fresh-stack growth slowed direct BitState on Graviton and Xeon.

## DFA transitions and fallback

### Bounded Paired DFA Transitions

Generic forward searches from a non-matching start with at least 256 bytes
can request a table that takes two byte classes per step. This adapts
Brodie, Taylor and Cytron's multi-stride DFA. Hyperscan's McClellan wide
states similarly collapse linear chains. At exclusive search exit, the
DFA composes cached object transitions and publishes immutable rows. Each
row holds the destination rows followed by its own state. Reverse and
many-match DFAs never pair.

Charge headers and eight-byte references to the state budget, up to 64 KiB
regardless of budget size. Pair the whole graph if it fits. Otherwise
consider cached entry states first, then states with observed self-loops.
Accept exactly two selected rows within 16 KiB. At least one pair must
reach a selected row. Release the table if its refund funds a new state and
any required growth. Otherwise reset on exhaustion.

- Larger partial tables cost cache space without consistent gains.
- Flat offsets on AArch64 helped only Sherlock's `word-ending-n` rows. In 2.2
  development on Graviton those rows took 1.08 to 1.12 times as long with the
  simpler object rows used on all platforms.

On a missing pair, inspect the edges before advancing. A first-match
search with no end or earliest-match constraint can decode cached normal,
dead, full-match and match edges directly. Preserve the candidate after a
match, [skip matching self-loops](#self-loop-exit-byte-skips-outside-counting)
and leave the exceptional byte for the decoder. When pairing cannot
continue, resume the compact loop at the same state and byte boundary,
with its usual reset and fallback rules.

**Short matches.** Entry and terminal work can outweigh the saving. Reject
pairing after 16 paired first matches ending fewer than 16 bytes from their
search starts. A paired first match ending 16 or more bytes from its search
start clears the streak.
Other outcomes leave it alone. Keep the triggering result. The next paired
or pointer request releases the charge under the lock and disables pairing
until reset.

The streak is a racy hint. A count reads it once, rejects immediately at
the threshold and writes a change back once at exit to avoid cache-line
traffic on alternating lengths. After a reset it discards the old streak
and reloads on the next paired match. Reset clears rejection and enables
pairing only without a held, withheld or permanently released pointer table.

### DFA Row Index Without A Divide

Decided (Dain, 2026-11-06): keep the shift and multiply. An untagged state
offset is a multiple of the row width. Shift out the width's power of two,
then multiply by the inverse of its odd part modulo 2^32. Precompute both
constants per DFA. This applies Granlund and Montgomery's exact division
to the premultiplied offsets used by regex-automata alongside RE2-style
object rows.

A dense match such as `.*` can need an integer transition on every byte
of an object-row search. In 2.1 development on r8i with JDK 25, the build
without the signed divide sped up `everything-greedy` count-spans on
object rows by 20%.

Native pointer searches slowed on Rust `twain-insensitive` and `the-lower`
on r9g, and on Java, RE2 and Rust `quotes` and Rust `capitals` on r8i. Rust
`the-lower` improved on r8i. With a pointer table, indexing runs only at entry
and match restarts. Neither extra work nor an inline-limit change explains the
losses. Field and cold-call layout changed, but the cause is uncertain.

### Bounded DFA Pointer Transition Table

A private 64-bit table lets a one-byte step follow the next row and record
a match without leaving the loop. It combines RE2's pointer rows and
sentinels, Hyperscan's McClellan flags and regex-automata's tagged row
offsets. The Java integer and object tables remain authoritative.

**Selection.** Eligible forward searches with no usable paired route and
reverse longest-match searches can request the table. Reverse use requires
a non-matching start, no byte limit, no required end match and no request for
the earliest match. Many-match and explicitly unlimited DFAs never allocate one.

An eligible search of at least 256 bytes can request it immediately.
Short searches promote on the 16th eligible call unless pairing has been
requested. This racy hint leaves pairing a chance after an isolated short
search. At exclusive search exit, try requested paired rows first. If
pairing is still possible but no transition was computed, defer the first
allocation once. A first-byte quit then cannot settle the choice, and
repeated quits cannot force endless exclusive retries.

**Representation and safety.** Decided (Dain, 2026-11-06): use tagged
heap offsets without native access. The containing module's native access
at class initialization selects one form for the JVM. Neither runs native
code, uses JNI, creates files or exposes addresses through the API.

- With access, allocate in `Arena.ofAuto()`. Absolute addresses avoid a
  base add. Only this mode initializes the restricted address-space segment.
  Keep the table reachable through each raw traversal with a reachability
  fence. JDK 25 C2 on AArch64 retains a dependent address operation and a
  range comparison that x86 eliminates.
- Otherwise, use byte offsets into a movable `long[]` through its zero-based
  heap segment. Access checks bounds and adds the base. Precompute the
  class byte offset for each byte in a per-DFA `long[]` to keep scaling off
  the dependency chain. Native loops scale the class as they go.
- Reserve row zero. Zero means uncomputed. Eight-byte alignment leaves low
  bits for match, dead and full-match tags at no extra charge. Writers
  zero, backfill and publish under the mutation lock and fill empty entries
  once. Normal edges stay aligned within the same table. Check the starting
  row and the exit state against the captured generation. Missing or
  out-of-capacity transitions resume on that generation's Java rows.
- Java permits a plain `long` to tear. Both forms and the self-loop slots
  rely on 64-bit HotSpot reading and writing an aligned long in one access.
  A reader therefore sees zero or the final value. Plain heap access lets
  C2 hoist segment checks except for a predicted bounds comparison.

**Allocation.** Charge native bytes or both heap arrays including headers.
Size the first table for at least the current rows and at most twice as many.
Grow at most twofold, copying and rebasing into a fresh table. Each sizing
leaves room for a minimum Java state per extra row. Below one row per
instruction, also reserve the [next funded growth](#memory-budgets-and-dfa-caching)
of the Java tables, pricing a pointer row per new row. Reserve it only
when this increases how many states fit beside the pointer table. Recheck
on each growth. The doubling limit makes a farther reservation unnecessary.

Reset normally replaces the table at the same size and charge. Old readers
retain their generation. Old heap tables are uncapped garbage. To bound
accumulation between collections, allocate native memory only if counted
superseded segments, including the one being replaced, total at most twice
the new allocation. This bounds counted memory to three times the newest
segment. The next cap check subtracts segments found unreachable, possibly
overcounting until then. Actual freeing can lag as
[Shared DFA Concurrency](#shared-dfa-concurrency) explains.

Growth allocates Java arrays and state first. Reset also builds its Java
tables first. Only small objects follow the segment. If one throws
`OutOfMemoryError`, the abandoned segment is uncounted. The collection
preceding that error makes an earlier abandoned segment eligible for
reclamation.

**Withholding.** A first request that cannot fit the graph makes the table
unavailable. A native cap refusal or a failed heap or native allocation at
setup, growth or reset instead withholds it. Refund any charge, publish
without it and use object rows. Keep the request and disable pairing. Never switch from
native to heap on failure.

- After a cap refusal, an exclusive search can retry once collection allows
  it. A warm cache can stay on object rows until such a search or reset.
  If the current graph leaves too little budget, wait for a reset.
- After an allocation failure, wait for the next reset to avoid repeated
  forced collections and retries during a memory shortage.

**Permanent release.** Object rows fit more states. Before resetting when a
state (along with any required state-table or pointer-table growth) does not
fit, recall any memory lent to the reverse many-match DFA and then weigh the
pointer table. At the transition capacity limit, reset directly because a
refund cannot add a row. Paired rows use their own refund rule. A mere pointer
request has no table to release.

1. Compare the bytes of pointer rows in use, including row zero, with a
   quarter of the generation's retained Java state memory, excluding pointer
   and paired charges. Treat a withheld table as held. Below the cutoff,
   reset normally.
2. At or above it, size growth again on object rows with the refund. If
   the state and minimum growth fit, publish without the table immediately,
   refund it, keep every state and add the new one.
3. Otherwise, including when a withheld table has no refund, record the
   upcoming reset and reset the DFA. If the same failure recurs before any
   further reset, release the table. The reset that follows drops it.

A search about to give up for slow resets, or a count observing two resets
when its byte scan was rejected, first releases a held or withheld table
under the lock and continues. It also continues if release is pending.
This leaves the published generation intact until the next reset. Readers
check their own table before flags, so a stale flag costs at most an
exclusive retry. Only resets on object rows after release count toward
giving up. A find gives up for that search alone.

A count measures from its current attempt or the point the table is gone,
whichever is later. A reader can see other searches' resets. If the table is
still held or withheld, or a racing release leaves fewer than two resets since
removal, retry under the lock. Judge the same resets there, keep earlier
matches and retry the interrupted match. Otherwise
[bail](#count-fallback-after-repeated-bails). Other retries start a new
attempt. There is no fixed reset bound per public count.

**Costs.** Release lasts for the compiled pattern's life. Each program shares
one DFA instance per match kind across matchers, threads and resets. Pairing
stays disabled. One change of input can permanently slow
later searches even if the graph fits again or the triggering search
falls back anyway. Below the cutoff, keeping the table can cost states
and repeated resets, especially on word lists with 12 to 14 byte classes.

Heap and native tables apply the same cutoff to the same graph. Heap headers
and native collection timing can move exhaustion to different graphs and
change whether release happens. A heap table can reset on every search
while a withheld native table leaves enough room to stop resetting, as for
a 4,928-instruction pattern at 2,320 KiB. Native runs can also differ
from one another.
For `([a-q][^u-z]{23}x)` at 16 MiB, the two-reset check can fall on either
side of the byte scan's 64 KiB threshold, leaving the DFA counting or
sending it to the position automaton and BitState. Results agree.

In 2.1 development on r8i with JDK 25, safe-mode `everything-greedy` took
0.33 times the object-row time. On r9g and r8i, heap tables trailed native
tables most on `tom-sawyer-huckle-fin-prefix-short`. RE2 IPv4
`reusedContains` slowed in safe mode on r8i for unknown reasons. It already
lost to C++ RE2 there.

**Rejected alternatives**

- Reserving full Java growth stranded memory on Trino URL searches.
- Reserving nothing can force repeated resets or loss of the pointer table.
- A lower cutoff mixes small Latin-1 gains with large word-list gains.
- Opaque access kept heap field loads and checks in the AArch64 loop.
- Pre-scaled native class offsets worsened x86 code.
- Flat and generic `int[]` tables slowed Hard and Parens.
- Direct `int[]` traversal in three loops slowed a row on both platforms.
- Pre-scaled byte offsets read through a `VarHandle` also slowed Hard and
  Parens.
- Exact strides, power-of-two states and pre-shifted indexes did not help.
- Relative 32- or 64-bit native and direct-buffer offsets add work.

### Count Self-Loop Exit-Byte Scan

A fused forward count needs only match ends. Before requesting paired rows,
it can use the Vector API to skip bytes that leave both the state and its
match bit unchanged. Require a non-matching start, no required end match and
at least 64 bytes remaining. Four 16-byte vectors can pay for setup even on shrinking
searches too short for pairing. Keep this code separate
from the group-zero cursor, where extra result handling slows short repeated
boundary operations.

The scan adapts regex-automata's exit-byte acceleration and Hyperscan's
McClellan escape classes. Under the cache lock, classify all 256 bytes. Quit
bytes and transitions that need surrounding text stay uncomputed and count as
exits. Cache the result or rejection in a 64-bit slot per state, twice the
space of a 32-bit slot, to accommodate either form.

- Prefer one to three exit bytes, or every byte from 0x80 through 0xFF plus
  up to three ASCII exits. UTF-8 dot loops leave on every high byte.
  `findHighBitOr` handles that case, including Trino `.*(x|y).*` on long lines.
- Otherwise accept one to four ranges of staying bytes, each at most 128
  bytes, as for `[A-Z]*` or ASCII `\w*`. Scan only if the next two bytes
  stay. Stepping costs less on shorter runs, common at the UTF-8 `.*` start
  state and inside multibyte characters.

In 2.1 development on r9g, rebar's `curated/14-quadratic` 10x row fell
from 785 us to 51.6 us with the stay form. Over capitals, each search for
`.*[^A-Z]|[A-Z]` records a match and revisits the remaining run.

**Walking and resuming.** Walk up to five steps initially and after each
exit. A four-byte character can need a fifth step because the match flag
lags by one byte. Record the match boundary before the last skipped byte
of a matching loop. Always leave the first exit for the DFA.

If the first walk fails, restart normally from the search start. A later
dead or full-match state ends the search. A later walk that finds no loop,
or four consecutive scans skipping fewer than 16 bytes each, hands off at
the current state, position and match boundary unless scanning can resume.

For comma-separated prose such as `(.*?,){13}z`, a cluster of short fields
can hide long runs ahead. With no pending match, at least 256 bytes left
and at least half the bytes covered so far skipped, step a stretch of
cached transitions and try scanning again. Stop before any uncomputed,
dead, full-match or matching edge.

- Request 256 bytes first. Double up to 16 MiB unless scans since the last
  request skipped at least a quarter of its requested length, in which
  case restart at 256. The cap covers stretches cut short by the stepper.
- From an 8 KiB request on, also require half the bytes covered since that
  request began to have been skipped. This catches dense tails hidden by
  sparse heads. A long dense patch can also disable scans for a later
  sparse suffix, as on synthetic `rearm-sparse-patch`.
- A 16-byte look-ahead loses too much of the gain on quadratic counts.
- Requiring the full requested length in skips steps too much prose.
- Checking recent density immediately or at 4 KiB stops too early on prose.
- Halving the totals stops early on prose and too late on dense tails.

On r8i this policy slows RE2 and Java `(.*?,){13}[a-z]` on OpenSubtitles
`en-huge` despite fewer instructions. Short scans and stepping have lower
throughput and more branch misses than the pointer loop. On synthetic
`long-gap`, per-exit bookkeeping alone slows counting even without stepping.

**Productivity and hand-off.** A search is unproductive if it reaches no loop
or scans only stay runs shorter than 16 bytes. Any exit-form scan or a stay
scan skipping at least 16 bytes clears the streak. A search that reaches no
loop still pays for the first walk, and short stay runs such as
`[a-zA-Z]+ing` on prose pay for slower transitions. Eight consecutive unproductive searches stop the route for this
count. Record each only after its continuation returns so retries count
once. A new call starts at zero unless it shares
`CountByteScanSampling` for the same text. That object carries the streak
between calls. The working copy on the DFA can race within a call, changing
only which loop runs. Cache reset clears the working copy.

With at least 256 bytes left and either no pending match or a pending first
match, use an existing pointer table. Only productive scans request one, and
only if pairing is neither present nor requested and a pointer table is
possible. The scan computes transitions the text never used. Pairing on those
transitions can block a faster pointer loop on dense multibyte text, as
with Russian literal alternatives on r9g.

Otherwise try pairing, using its after-match loop for a pending first match.
Without a pending match the [short-match
streak](#bounded-paired-dfa-transitions) measures from the original search
start. Shorter tails, pending longest matches and unavailable rows use the
compact continuation. A new table arrives only at exclusive search exit.

The compact loop leaves its fast path on every matching byte. On r9g
this slowed a matching dot loop over frequent multibyte characters, as
with repeated `éa` after `xaaaaaaaa`.

### Self-Loop Exit-Byte Skips Outside Counting

Reuse the [count scan's descriptions](#count-self-loop-exit-byte-scan)
for matching runs and reverse searches, following regex-automata and
Hyperscan. Computing even a rejected description can grow the cache, so
refresh the tables afterward.

- The paired continuation, [candidate-start check](#bounded-candidate-start-cursor)
  and inner literal's anchored confirmation step matching self-loops on
  the integer row for 32 bytes. This avoids vector setup on short runs.
  For longer runs, finish with either vector form if available, otherwise
  keep stepping. Record the same match boundary and leave the first exit
  unconsumed. The candidate check stays within its work limit.
- An unpaired forward search that must match at the end can sample the first
  64 transitions with at least 64 KiB left. If at least 90% are self-loops,
  the object-row scan can skip a non-matching run. It excludes high-bit
  exit sets but accepts stay ranges even when every high byte exits.
- Reverse matching loops step backward directly. Probe after a match only
  for a program with a repetition loop or an empty match. Other programs
  cannot have such a loop, and pointless probes slow `ing-suffix-limited-space`.
- Separately, a reverse search of at least 64 bytes with vector support, no
  byte limit, a non-matching start and no earliest-match request probes up to
  five cached steps for a non-matching self-loop. Use `findLast` or
  `findLastHighBitOr` to resume at its last exit on pointer or object rows.
  A miss, match, dead or full-match edge, rejection or stay form leaves
  the original search intact.

In 2.1 development on r8i, rebar's
`curated/06-cloud-flare-redos/simplified-long` (`.*.*=.*` over 10,000 bytes)
fell from 21.7 us to 0.27 us with the skips.

### Once-Per-Count Start-Byte Scan Selection

Fused counts can promote a scalar start-byte scan to a vector scan but
never demote it within the count. This changes only how candidates are
found. The
[scan primitives](docs/reference/OPTIMIZATION_CATALOG.md#start-byte-and-byte-set-scans)
build on Trino's RE2J fork and RE2's first-byte skip. V8's irregexp also
samples input to select a search.

Sample noncontiguous sets of more than three bytes and contiguous ranges of
four to 64 bytes, and sample two- or three-byte sets on vectors wider than 16
bytes. With at least 4 KiB left, start with 64 bytes spread across the
remaining text. Fewer than four candidates
favor vectors. An unshared count of every match checks a borderline four
to seven candidates again over 256 bytes in 16 windows at the same density
threshold. This avoids mistaking clustered digits such as a timestamp on
the mariomka IP row for a dense text. Clearly dense input avoids the extra
reads. Counts that stop at a match end or share samples across calls keep
the 64-byte decision. Start literal and class filters bypass selection but
still check how often they stop. A vector choice for a byte set still
uses the scalar scan below 1,024 bytes.

Resample a scalar choice only when a later search reaches the scan with
at least 4 KiB remaining. Below that, an unsampled span counts as
productive and would promote even dense text. Separately, the productivity
check can reject candidate scanning entirely when at least 64 KiB remain.
Holding results avoids rereading distant cold windows at each match.

| Scope | Keep for 64 KiB from the sample |
| --- | --- |
| Single unshared call of at least 64 KiB | Later scalar choices and productive results. Retry rejections at each search. |
| Inner or window literal fallback counts sharing one text | Scalar choices and both productivity outcomes across calls. |

A retry after a cache reset keeps the established choice. A promotion during
the interrupted search survives if recorded in shared sampling, including
within a long call. A shorter unshared call resamples that promotion.

In 2.1 development on r8i, `02-literal-alternate sherlock-casei-en` took
0.468x the time of sampling at every match end.

- Sampling every match can demote sparse inputs with matches 8 KiB apart.
- Sampling only once misses sparse text after a dense prefix.
- Holding all outcomes within a call slows `\p{Sm}`, IPv4 and bounded repeats.
- Holding only productive results hurts bounded repeats and case-insensitive
  literals.

Rechecking rejections avoids walking the plain DFA from a dense cluster to a
distant match. It gives up the Leipzig `ing` win from holding them on r8i and
r9g.

### Count Fallback After Repeated Bails

RE2 can abandon an ordinary DFA search at a second reset if it has read
fewer than ten bytes per state since the preceding reset. Regulator also
detects repeated rebuilding across calls, as Rust's regex-automata tracks
cache clears and progress across searches. Skipping changes only the
engine. Each DFA instance shares these independent policies across
matchers and threads.

| Operation | Trigger | Skip window | Replacement |
| --- | --- | --- | --- |
| DFA count | Two consecutive bails | 16 counts | Matcher finds |
| Eligible boolean search | Two consecutive slow resets | 65,536 searches | Position automaton |
| Tagged branch selection | Two consecutive slow resets | 65,536 searches | Ordinary captures |

After the window, try the DFA again. The streak saturates at two, so
another bail or slow reset can reopen the window immediately. Short
boolean calls such as grep lines and tagged match spans need a much longer
window than whole counts. On Leipzig a single reset can span thousands of
lines.

**Counts.** One DFA count searches forward once per match. A public count
can make several calls for dense runs in inner or window literal searches,
or count the tail after a fixed-width scan stops. A failed search or
[too many resets](#bounded-dfa-pointer-transition-table) can bail out.
A skipped count also returns `COUNT_BAILED`. The public count starts over
on the whole text. Its group-zero matcher bypasses forward and reverse
boundary searches, inner and window literal searches, the end-anchored
reverse DFA and both forward cursors, avoiding more resets.

An unavailable DFA, a start-state allocation failure or a quit can instead
return `COUNT_UNSUPPORTED`, leaving ordinary matcher routes available.
Once an attempt runs, any non-bail ends the streak, including a quit on
malformed input. In an inner-literal count, an early dense run that succeeds
on the DFA can thus leave the caller paying for a later failed DFA attempt on
every call. A count streak never suppresses a separate find.

In 2.1 development on r9g, `countShortRowAfterThrashingCount` took 0.049x
the time of skipping every count after the first bail. Consistently
thrashing counts (`countThrashingRow`, `countFixedWidthThrashingRow` and
`countCandidateCursorThrashingRow`) can cost more on r9g and r8i because
periodic retries still pay for a DFA attempt.

**Boolean searches.** Only programs with a [position
automaton](#bit-parallel-position-automaton-after-dfa-failure) participate.
Judge unanchored forward boolean searches, including a full-Slice find after
inner literal fallback. There is no measured case for switching directly to
BitState or the Pike NFA on other programs. A skip goes directly to the
automaton. A window literal search yields to an open skip window without
spending a skip itself. These boolean searches use the forward longest-match
DFA, which also serves anchored matches and some counts and finds. They share
resets but never the boolean streak or window.

For an already cached DFA, read the reset count before and after the
search. Charge the earliest end relative to the start, the whole window
on no match, or zero on failure. A quit or allocation failure alone proves
nothing about resets.

- Allow ten bytes per state at the **previous** reset. This approximates
  RE2's current state count and can err when cache sizes differ.
- A reset before the search seeds the allowance without a judgment.
  One or more resets during it give one judgment after charging progress.
  A positive remainder means slow. Any other judged reset or exhausting
  the allowance without a reset ends the streak. Each observed reset seeds
  the next allowance. Skips preserve it.
- Every [tagged alternation program](#bounded-direct-bitstate-capture)
  applies the same rule separately around its many-match search. Charge
  the full match span on a successful branch choice and zero on failure.
  This adds field reads per search. A skip declines to BitState or the NFA.
  The many-match loop itself continues through slow resets, as sets require.

**Races.** Opaque reads and writes and compare-and-set operations keep each
window's updates in one order.
A skip consumes one unit from the latest window. A failed compare-and-set
runs the DFA. Each opening therefore allows at most its stated skips.
Ending a streak leaves an open window intact. A concurrent bail or slow
judgment can open another.

The cache lock protects the state count at reset. Streaks, observed reset
counts and allowances are plain hints. Only a search whose starting reset
count still owns the interval should judge its reset. A later search can
seed or judge the next interval first, leaving a reset unjudged. Continual
overlap can prevent skipping entirely. Two judges can pass the check
together, lose progress or streak updates, or attribute another thread's
reset to themselves. These races can advance or delay a window without
changing results.

**Costs and alternatives**

Regulator does not judge a matcher's forward boundary searches across finds.
They can rebuild the same states repeatedly without any one find resetting
twice, as on Leipzig in bytes mode with `[a-q][^u-z]{20,80}[x\xE0-\xFF]`.
Omitting the check also forgoes a speedup on the narrower `{10,30}` repeat.

- Judging every matcher find slowed dense `the-casei` on r9g without resets.
- Judging at reset would couple the DFA's reset path to the matcher.
- Reporting reset ownership from the hot loops risks a cost on every search.
- Requiring a failed search misses grep workloads where no search fails.
- Retrying every count wastes a DFA attempt on every thrashing row.
- Skipping indefinitely after one bail penalizes unrelated short rows.

### Bit-Parallel Position Automaton After DFA Failure

When the forward DFA cannot initialize or gives up, and OnePass and BitState
both decline the range, eligible boolean and group-zero searches, including
finds in a fallback count, use a bit-parallel Glushkov automaton.
A [skipped boolean search](#count-fallback-after-repeated-bails) goes to
it directly. Other captures and many-match searches keep their own engines.
This combines Navarro and Raffinot's earliest-end search, Hyperscan's
LimEx shifts and follow sets, and RE2's recovery of captures within a
known span. See the [catalog](docs/reference/OPTIMIZATION_CATALOG.md#bit-parallel-position-automaton-for-bounded-repeats).

**Admission.** Build at compile time. Charge the forward DFA allowance
after other route choices and before required-byte plans. The cache shrinks by
that charge, but every forward DFA that could initialize must still be able to
do so. Require a flattened forward program with
a live start. Reject end anchors, assertions, loops, empty matches and
alternate-match instructions. Lists use byte ranges, no-ops, captures and
match instructions.

- The acyclic graph must have 1 to 512 byte positions, at most eight words
  of state and 16 longs of scratch. UTF-8 `[^u-z]{10,30}` fits while
  `[^u-z]{20,80}` exceeds the limit.
- Shift to adjacent positions. For a target with at least eight other
  predecessors, test the predecessor group against the state on each byte.
  Otherwise use follow sets only for live sources. This keeps UTF-8 class
  copies with two to four incoming sequences cheap.
- Reject more than 32 group word tests per byte. Beyond that, even a
  sparse search can cost more than the Pike NFA with few live threads.

**Why the window works.** The longest path bounds match length L. For an
unanchored search find the earliest end E. No end means no match. A
boolean search can answer immediately. The leftmost match starts no later
than the one ending at E and cannot end earlier, so it starts in
`[E − L, E)` and ends by `E + L`. No assertion depends on outside text.
Searching that window preserves both leftmost-first and leftmost-longest
priority. An anchored search needs only the first L bytes. A full match
is impossible on a longer input.

Use BitState within its text limit only if its visited bitmap fits 8 KiB,
a quarter of RE2's bound. Otherwise use the Pike NFA. Clearing a larger
bitmap per match costs too much on short matches.

Sparse bounded repeats benefit, but dense one-byte matches can lose to the
Pike NFA because finding the end and recovering the span run two engines per
match. One example is counting `[a-q][^u-z]{20,80}[x\xE0-\xFF]` in bytes mode
after a bail on text dense with one-byte matches. On that row in 2.1
development on r8i, the 8 KiB bitmap cap cost 8 to 9% against BitState on
every window. On r9g it reduced the loss.

- Using BitState on every fitting window worsened the r9g dense loss.
- Skipping after recent short matches would require adaptive matcher state.

## Literal search and specialized matchers

### Minimum Inner Literal Search Window

For `[a-zA-Z]+ing`, search for `ing`, run the prefix DFA backwards
to the leftmost possible start and confirm the whole pattern there. This
adapts the Rust regex crate's reverse inner search. Use exact ASCII literals
up to 64 bytes, excluding a one-byte literal that is a letter, digit or
whitespace. A set has two to eight members of 3 to 64 bytes. Like the crate's
Teddy prefilter, the set filter needs three bytes per member. Build it with
English byte frequencies and groups of one bit, as in the [start literal
filter](#start-literal-filter). Verify hits against the set. The length limit
bounds repeated reads at overlapping hits.

Look past the first element of the concatenation. Skip folded literals,
sets without a usable filter and unproved pairs. The first exact literal
or usable set decides, even if its length, common-byte exclusion or proof
rules it out. Omit the search if the reverse prefix DFA cannot initialize.

The crate's proofs allow a single literal with a byte the prefix cannot
consume, a fixed byte length for the prefix or a required class at either
end of the prefix disjoint from the rest and from all literal bytes.
Ignore empty elements at the ends. Regulator also proves cases with
class pairs and class runs. Randomized tests compare the resulting
searches with the ordinary engine.

The scan must save enough DFA steps to pay for setup. Each find starts
afresh, while one count can cover many matches. Below these minimums in
bytes, use the ordinary engine. A gated one-byte find can reject even a
shorter window if no hit passes its gates.

| Search | Find window | Whole-text count |
| --- | ---: | ---: |
| One byte or [class pair](#inner-literal-class-pairs) | 64 | 64 |
| One longer literal | 96 | 96 |
| Set needing the [class-run proof](#inner-literal-class-run-prefix) | 1,024 | 1,024 |
| Other set | 256 | 64 |

With vector support from 1,024 bytes, a single byte uses the vector
byte-set scan and a longer literal the fused pair scan. Otherwise both
use word scans. The set filter is scalar below that cutoff.

**Avoiding repeated work.** When a matcher can use a cursor, it first probes
eligible windows. It reads at most 63 bytes plus the longest literal and a
possible following gate byte. If the first hit that passes the [byte
gates](#inner-literal-byte-gates) starts less than 64 bytes from the window
start, keep the cursors. The search itself falls back on the same near hit.
Also fall back when a later hit lies in text a confirmation already read, the
reverse search would read back past the previous candidate's literal end or a
DFA fails after retry. After fallback a count resumes the search at the first
match end whose next candidate is not near, even on a tail below the
whole-text minimum.

A full-Slice boolean find on the ordinary route can run a gated one-byte
search first, after rejecting inputs below 4 KiB that are shorter than the
shortest match.
Require a pattern that cannot match empty, no anchor or required prefix,
DFA-supported assertions, no whole-input capture or word-run matcher and
no other retained required bytes. Drop the redundant check for the same
byte, including on matcher finds.
`\w+:[a-z]+@` can search for `:` but keep `@`, so it checks that byte first
where the [window limits](#short-window-required-bytes-reject) allow. It never
runs the inner search first. On windows of at least 256 bytes it can still run
that search with `:` present and `@` absent.

After a search-first fallback, go directly to the forward DFA, the submatch
engines on failure or the position automaton on a [boolean
skip](#count-fallback-after-repeated-bails).

**Costs and alternatives.** In 2.1 development on r8i, the DFA took
0.90 to 0.95x the search's time counting `[a-z](?:ing|ment)` on 64-
and 128-byte texts. The search won on r9g. On 300- to 1,023-byte windows,
finds can lose on r8i for that pattern and on both hosts for
`\s[a-z]{0,12}(?:ing|ment)\s`.

- A 1 KiB minimum slows `\s[a-z]+[?!.]["']` and lh3lh3 date and email
  on r9g and r8i.
- The word scan loses on 63- to 65-byte `[a-zA-Z]+ing` windows on both hosts.
- Waiting to 128 bytes loses on `\w+\s+Holmes` at 112 and 127 bytes on r9g.
- Both `ing|ment` sets lose on 64- and 128-byte finds on both hosts.
- Earlier scans of `.{0,2}(Tom|Sawyer|Huckleberry|Finn)` lose below 1 KiB
  on both hosts, including grep on `sherlock.txt`.
- Checking for the literal below the minimum slowed `[a-zA-Z]+ing` and the
  58-byte `[ -~]*ABCDEFGHIJKLMNOPQRSTUVWXYZ.*` count-spans row on r9g and r8i.
- Probing 255 bytes repeats work on long find loops.
- Varying the single-byte check by length slows mixed short lh3lh3 lines
  on both hosts.
- Rechecking `/` slows lh3lh3 date lines of 64 to 127 bytes.
- Reentering the search after fallback slows lh3lh3 email lines of 64 to
  127 bytes.

Checking below the minimum also slowed Rust `reallyreallyhard0-32` on both
hosts, Everyday email reused contains on r8i native and Rust
`around-holmes-english` on r8i, already behind the crate. These costs are
unconfirmed for current routes. A separate scan for that check hurt native
email on both hosts and lh3lh3 date on r9g safe.

Keep the [fused scan out of line](#literal-prefix-vector-scan). Inlining it
cost time on r9g and r8i. On r9g, C2 copied the loop into callers and some
copies spilled registers. Across languages `\b\w+\s+Holmes\s+\w+\b` ran up to
1.8x apart. Keeping the older loop and moving only the scalar tail into the
method was slower on r9g. Changes to shared scans or their callers require
another Holmes measurement on r9g.

### Inner Literal Class Pairs

In `["'][^"']{0,30}[?!.]["']`, search for the six pairs in `[?!.]["']`.
Following Hyperscan's double shufti, test each side against one to three
exact ASCII bytes, with at least two choices on one side. Use a scalar
loop or, from 1,024 bytes with vectors, a counted loop with the selected
[candidate masks](#candidate-masks-on-sve). The product of the two sides'
English byte probabilities must be below 0.002 regardless of the caller's
frequencies. A more common pair could stop as often as the start-byte scan it
replaces. Each stop can cost a reverse search and an anchored confirmation.

Try the ordinary inner literal proofs and the
[class-run proof](#inner-literal-class-run-prefix).
A pair has one more proof. After leading empty elements, the prefix starts
with one ASCII byte. Only that opener may consume a final byte of any pair,
and no first byte of a pair is a final byte. An earlier match using a
later hit would have to cover the first hit's last byte after its opener,
either in the prefix or at the start of the next pair. Both are impossible.
Skip an unproved pair so a later literal can qualify. The DFAs still decide
each candidate, with the reverse DFA alone sufficient for some
[counts](#inner-literal-counts-to-the-literal-end).

In 2.1 development on r8i with compare and AND, `quotes-bounded` took
0.54x the time of the start-byte scan.

### Inner Literal Byte Gates

Reject a hit before either DFA runs when a neighboring byte rules it out.
Hyperscan's Rose checks several offsets this way. The Rust crate's
prefilter can similarly search for `ing\s` to skip `kingdom`.

- **Before the hit.** Walk the reverse prefix program for up to four bytes.
  Union all threads' bytes at each offset, treating assertions, captures
  and no-ops as empty. Stop before an offset any match could leave free.
  This preserves encoding, malformed-input and folding rules. Every match
  consumes each gated byte, so reject hits too near the window start to have
  that byte. A date needs a digit before `/`, while a Unicode word may end in
  a continuation byte.
- **After equal-length hits.** Look past empty elements for a required
  single ASCII byte or class, including a positive repeat. If all final
  bytes agree on ASCII word membership (`[0-9A-Za-z_]`), a plain `\b`
  or `\B` can narrow the class or supply the gate. Rust start, end and
  half boundaries supply none. A boundary alone allows high bytes and
  the window end because the context decides. A consumed class allows
  neither.
- Drop an adjacent gate admitting any corresponding literal edge byte.
  It rarely helps inside runs such as words ending in `shing`. For
  `\b\w+nn\b` this drops the check before `nn` but keeps the one after.
  Keep deeper gates regardless of edge bytes and test them last. Adjacent
  masks are fields, and the optional deeper array must fit the retained
  budget.

Skipped hits neither advance the reverse limit nor trigger the near-start
or reread fallbacks. This keeps the second `ing` of `singing` eligible.
The near-start probe skips the same hits without counting them. In the search
itself, fall back after at least 64 rejections averaging fewer than eight
bytes apart from the search start. The prefix before the triggering hit is
then under eight bytes per rejection. Verification and lookahead may read
beyond it. On `folly/awyer-inn-busted`, repeated `awyerinn` then `Sawyer\n`,
one ordinary `[A-Z]` scan replaces repeated restarts. Without a start scan,
`\b\w+nn\b` steps the DFA instead. A count can encounter another dense run
after resuming. No other gated search in the measured rebar rows triggered
this fallback.

In 2.1 development on r9g, adding deeper and boundary gates reduced
`leipzig/word-ending-nn` count time to 0.368x the time with adjacent
byte gates alone.

- Checking gates after the near-start test sent short lines with a slash after
  a letter to the engine even though no date could end there.
- A shared loop slowed ungated lh3lh3 `uri` on Graviton and email on Intel.
- Entering the gated loop even without a hit slowed lh3lh3 email on both.
  Keep separate loops and find the first hit before entering the gated one.

### Inner Literal Counts To The Literal End

A count needs the end to resume. Like Hyperscan's Rose `CHECK_PREFIX`,
it can accept a hit as soon as the reverse prefix DFA finds **any** start.
Use earliest mode on the cached longest-match DFA. Finds still recover
the leftmost start and confirm forward.

All members must have equal length. After the literal allow only
assertion-free empty elements and plain `\b` after ASCII word endings.
For that boundary require a following ASCII non-word byte. At the window
end or on any other byte use full confirmation.

Let `L` be the first qualifying hit with a prefix starting at `s` since
the last match end. The ordinary leftmost-first match starts at `s* <= s`.
Its literal cannot precede `L` because each earlier hit failed a gate,
reverse search or full confirmation. One of five proofs rules out a later
literal, so both matches end together and the next count cannot overlap.

1. The prefix cannot consume every distinct byte of a single literal.
   Covering the hit would require all of them, even for an overlap, since
   one period contains every distinct byte.
2. A fixed byte length `k` puts the literal at `s* + k <= s + k = L`.
3. A required final class is disjoint from the rest of the prefix and
   all literal bytes. Require ASCII just before `L` or confirm fully.
   A later hit would put the final run after `L` and force the rest of the
   prefix to consume the byte at `L - 1`, a member of the final class. A
   separator at the start alone fails this proof. `\s+\w+Holmes` spans `
   xHolmesHolmes`.
4. Under the [class-pair proof](#inner-literal-class-pairs), the prefix's
   one-byte opener must precede the hit's last byte. No later prefix
   element or pair's first byte can consume it.
5. For a [class run](#inner-literal-class-run-prefix), require one literal,
   a trailing `\b` and only word bytes among the class's ASCII members.
   A later hit would put the following non-word byte in the run, at the
   start of the same literal or inside an overlap whose period maps it
   into the run. All three contradict word membership. Without `\b`,
   `\w+ab` spans `xababab` despite the hit ending at `xab`.

Keep the near-start and reread rules. After a rejected candidate, limit
the reverse read to the distance from its literal end, with a one-byte
minimum. Fall back if still live at the limit. A failed combined search
retries reverse and anchored searches separately.

In 2.1 development on r9g, `literal-suffix-nosom` counts took 0.629x
the time with byte gates alone. Small `count-spans` losses on r9g and
r8i were within noise.

### Inner Literal Class-Run Prefix

The Rust crate's three proofs can miss `\b\w+nn\b` because the run itself
can consume `nn`. Hyperscan's Rose recognizes pure repeats for existence,
and .NET's `LiteralAfterLoop` in `RegexPrefixAnalyzer` handles an
unbounded leading loop disjoint from the literal. Regulator also accepts
bounded runs and runs that can consume the literal.

Allow leading empty elements including assertions, then one repeated
class with a contiguous range of lengths. Suppose an earlier match starts
at `s0` and reaches a later literal at `g`, while a prefix from `e` reaches
the first hit at `h`, with `s0 < e <= h < g`. The ASCII byte at `h` starts
a character, so `[s0, h)` is a shorter run with the same assertions at
`s0`. The reverse search can therefore recover the earlier start.

- A trailing assertion or second class could fail on that shorter run.
- For a minimum of two or more require one-byte characters. Lenient
  decoding can count more characters from `e` than from `s0` on malformed
  input. `.{2,4}(Tom|Sawyer)` qualifies in RE2 Latin-1 and Rust bytes
  without Unicode, but fails this proof in UTF-8.
- Reject a repeated body needing two or more characters. Lengths can have
  gaps. On `xyzfoozzbar`, `(?:[a-z]{2})+(?:foo|bar)` matches everything,
  while a search from the first hit could return `yzfoo`.

The proof covers pairs too. Preserve the
[long-window check](#required-literal-absence-on-long-windows)
when only this proof enables a search. Leave dot-star literal shapes such
as `.*coolfunctionname.*` to their matcher. In 2.1 development on r9g,
`leipzig/word-ending-nn` took 0.11x the time without the class-run proof.

### Window Literal Search

In `Tom.{10,25}river|river.{10,25}Tom`, every match reaches `river`
within 103 bytes, or 28 with one-byte dots. This bounds possible starts
even when no inner literal proof applies. Perl 5.005's floating substring,
Oniguruma and Joni try bounded starts in order. The aho-corasick crate's
rare-byte prefilter and Hyperscan's transient Rose prefixes also bound the
lookback. Hyperscan's advantage on `imported/leipzig/tom-river` motivated
this search.

After inner search declines, consider up to 16 distinct exact ASCII
literals of 3 to 64 bytes. Every branch must require the same literal
within 255 bytes. Choose the least likely in independent English bytes,
breaking ties by smaller window. Count compiled bytes even on malformed
UTF-8. A UTF-8 dot allows four, a class its widest member and full-fold
literals no finite bound. Keep the candidate cursor when every match starts
with a literal behind an assertion. Both literal searches require an
unanchored leftmost-first program that can match and has no required prefix,
exact-literal route, scan plan, word-run plan, prefix acceleration or
DFA-unsupported assertions.

Reserve room in the [reverse share](#memory-budgets-and-dfa-caching) for the
full reverse program and DFA, estimated from the forward program and minimum
longest-match DFA plus one eighth. Both searches must fit the remainder. The
inner search's reverse prefix program can take at most half the reverse share.

Search from 96 bytes. Visit overlapping occurrences, trying untried starts
through each hit in increasing order. Skip impossible first bytes when
known. The first success wins and may end beyond the hit. Fall back if
the first window skips fewer than 64 bytes, a DFA fails or work exceeds
half the distance to the occurrence plus 64. Charge bytes read plus 16
per failed try for setup and restarting the scan. The allowance covers
early hits such as those in `imported/sherlock/holmes-cochar-watson`.

- Span finds and counts run the anchored first-match DFA to completion.
  One try can exceed the limit before the guard acts.
- Boolean finds stop the anchored longest-match DFA at first acceptance.
  Cap each try one byte past its remaining allowance, preserving assertion
  context. Even a later success can thus fall back. Work stays linear,
  including one ordinary pass. Inner literal finds still settle the span.
  Yield to an open [boolean skip](#count-fallback-after-repeated-bails)
  without consuming it. Window tries do not judge resets.

In 2.1 development on r9g, a boolean find of
`(?s)(?:Tom|Huck).{0,5}river.*XYZ|river.{0,5}(?:Tom|Huck)` on 400
dashes, `Tom river Tom` and a long `a` tail cost a fixed 580 ns more per
find than ordinary search. The first try spends its allowance before
falling back, independent of tail length.

- An eightfold byte limit missed `synthetic/window-dense-fail` on r9g and
  r8i and delayed fallback on `synthetic/window-guard-trip`.
- Uncapped tries can read a whole tail on the `Tom|Huck` case, on
  `(?:x|zz){0,4}xyz.*QR|xyz` after acceptance and on the failing
  `(?s)Tom.{10,25}river.*zq|river.{10,25}Tom.*zq` on r9g.
- Window search loses to two-literal start filters on r8i for `tom-river` and
  `holmes-cochar-watson`. Yield at 64 or more vector lanes to a first-match
  filter with two scanner slots, including one padded literal. Keep the search
  at 16 lanes, where it sped up both rows on r9g, at 32 lanes and for larger
  filters. The padded case and 32 lanes are unmeasured.

### Short-Window Required Bytes Reject

Ruff's `# [Nn][Oo][Qq][Aa]` needs a hash, a space and four letters in
either case. Reject a window shorter than 256 bytes before engine setup
if it lacks the pattern's required literal or every member of its
required byte set. A hit can cost a second scan. The check draws on PCRE,
Perl, Go regexp, ClickHouse and the Rust regex crate, including Rust's
joining of literals. See the
[catalog](docs/reference/OPTIMIZATION_CATALOG.md#required-byte-and-match-length-rejects).

**Selection.** Examine the normalized suffix after any required prefix,
looking through captures. Prefer the first qualifying element over even
a rarer joined run.

1. Take an exact ASCII literal of at least two bytes or a run of ASCII
   literals and case pairs with at least two exact leading bytes. Mask
   folded letters. Skip literals starting with a folded letter, as in
   `\s+(?i:noqa)`. The benefit of masking them is unmeasured.
2. Otherwise join an exact suffix, intervening exact elements and an
   exact prefix. Assertions consume nothing. Groups, concatenations and
   positive repetitions can supply ends, optional elements and choices
   cannot. Stop at folded letters. This gives `,z` for `(.*?,){13}z`
   and `,y` for `(?:\d+,){2}y`. Compare the first 64 bytes of runs at
   least two bytes long and keep the least likely in independent English
   bytes.
3. Otherwise take up to three ASCII bytes of which every match contains at
   least one, such as `/` or `@` in `[a-z]+://\S+|[^ @]+@[^ @]+`. Union
   alternatives and choose the rarest possibility in a concatenation. A folded
   letter supplies none. Even two cases may miss a Kelvin sign for `k`.
4. Otherwise repeat rule 3 letting a class of one to three ASCII members,
   with a letter whose other case it lacks, supply all of them, such as the
   `[x-y]` that `x|y` normalizes to in Trino's `.*(x|y).*`. A folded class
   holds both cases, and a letter may also match a non-ASCII form. The same
   test declines classes with no letters, such as `[01]`, which have not been
   checked for this use. Keep the set for the long-window check alone.
   Admitting classes to rule 3 itself would trade sets it already finds for
   classes it rates rarer in English: `[\);]` would displace the `Z` and `P`
   of a uap-core user-agent rule, whose input holds parentheses and
   semicolons far more often. The short-window check was measured on rule
   3's sets only, and everyday classes such as quotes, spaces or slashes
   fill short windows. The second walk runs only where rules 1 to 3 find
   nothing, under the same depth limit, and leaves a class at its first range
   past ASCII. On 32 KiB Trino rows without x or y, `.*(x|y).*` contains took
   0.92 µs instead of 30.4 µs on r9g and 0.29 µs instead of 29.8 µs on r8i.
   Extract and replace gained alike, and a hit in the last 64 bytes cost them
   at most 1.04 times as long. Count does not check the set: its self-loop
   exit scan already skips the `.*` loop to those bytes at vector speed, and
   checking first made a count ending in such a hit take 1.22 to 1.46 times
   as long.

An in-DFA prefix scan still costs setup, so `(?:ASIA|AKIA|AROA|AIDA)[A-Z0-7]{16}`
can keep `A`. If the whole pattern needs at least 256 bytes,
including any stripped prefix, keep only an exact literal for a
[long-window check](#required-literal-absence-on-long-windows).
Beside an inner search, two or three distinct bytes also stop at [its
minimum](#minimum-inner-literal-search-window). Single bytes and longer
literals keep the 256-byte cutoff unless the gated search replaces its own
byte. Single-byte table patterns keep no check even for
captures or windows of 64 to 255 bytes. Double scanning `,` slowed
`BenchmarkPatternDispatch` iteration on r9g and r8i.

**Search.** Following Muła, test first and last bytes eight starts at a
time, overlapping the final word, then verify whole candidates. Compare
directly below eight starts. Load the last word conditionally only below
0.5% first-byte probability. Gating a common `c` mispredicts on
`wild/ruff/unnecessary-coding-comment` (`coding`). Test a set against one
word per load, a single byte against two words per step.

- General matcher find checks the remaining region after length rejection.
  For general capture finds with required bytes, Trino can reject before
  allocating the matcher and groups. An early result accessor forces
  construction. Other patterns such as `(.)` and `^(a)$` build at once.
- Ordinary full-Slice boolean find checks after cheaper anchored first-byte
  and length rejects. Checking inside the engine costs more on
  `lh3lh3-reb/uri-or-email` on r8i.
- Unanchored scan-plan find, including Trino contains, checks before the
  first attempt unless literal-led. The plan itself checks only after a
  failed attempt. Generated code uses its copy of the plan's scan for the
  plan's required literal, skipping the check without one.
- Ranged one-shot finds, `findInto`, counts, literal kernels and
  start-anchored plans bypass this short check.

Reserve the check last from forward DFA space, after routes, final-line
OnePass tables and the position automaton. Preserve both DFAs' ability to
initialize, including start-byte tables. Recheck after giving Trino's
ordered literals priority. A literal's long-window search adds to the charge.
A one-of scan does not. If necessary keep only an eligible short check or omit
both.

**Trade-offs.** The check sped up `curated/04-ruff-noqa/real` in all four
languages on r9g and r8i. In 2.1 development on r8i, RE2
`rsc/reallyreallyhard0-32` took 1.12 times as long with the check. The 47-byte
row contains its literal and slowed in all four languages on r9g and r8i.
Small adverse readings also include Rust `wild/ruff/space-around-operator` on
both hosts without a fact and Trino `lh3lh3-reb/uri` on r8i without the
scan-plan check. Neither establishes a check cost.

On `around-holmes-english` only the find after the match checks the 35-byte
tail. Larger find code hurt inlining on r9g in Java and on one Trino host.
That cost is unverified with the out-of-line vector scan. As with the
[rejected short-window check](#minimum-inner-literal-search-window), a window
containing the required bytes can be scanned twice.

### Required Literal Absence On Long Windows

On `leipzig/bounded-strings-ending-z`, one search for `,z` can reject
16 MB without running `(.*?,){13}z`. Adapt PCRE2's required code unit
and Hyperscan's reverse vermicelli idea to windows of at least 256 bytes.
Search for an exact required literal or any of up to three required
bytes, including a set that only [a small
class](#short-window-required-bytes-reject) supplies. The latter uses vector
byte-set search from 1 KiB when available, otherwise a word scan. Every match lies inside the window even when assertions
read outside it, so its required bytes do too. This preserves captures and
both match priorities.

**Eligibility.** Require a pattern with the general find plan, neither end
anchored and no required prefix, exact literal, literal kernel, scan plan,
compact or matcher class counter, literal set or alternation, fixed-width,
byte-run, word-run or whole-input capture plan. Anchored searches can stop
much earlier.
Exclude patterns starting with a literal behind an assertion and ordinary
prefix scans. For an added folded prefix run, judge the one-bit start filter
it hides. Exclude a pattern with a [start literal
filter](#start-literal-filter) that groups of one bit also give if its
first-match DFA supports the assertions and can initialize. A wider-only
filter such as that for `[a-g]{3}://\S+|[a-g]{3}@[^ @]+` still runs after a
successful check.

An inner search displaces the check unless only the class-run proof enables
it. In that case, removing the check slowed `(\w+)foobar(\d)` on 16 KiB chunks
without `foobar` on r8i.

When a search skips the DFA, it can still reject on an absent single inner
literal if the window meets the search's minimum. Direct BitState capture
checks the same literal on its own windows, which are at least 4 KiB and
already above that minimum. Keep the check alongside a window search because
those paths skip that search, as on `((?:xy|z){0,2})xyz`. The price is
rescanning to the first occurrence.

- A second literal alongside another route slowed `name-whitespace` and
  `both-slashes` and doubled scans on 16 KiB `\w+,\bz` chunks ending in `,z`.
- Passing that hit to inner search helped only unpublished cases.

**Where to check**

- General matcher find scans the remaining region after the short check. Reuse
  an occurrence until passed. It can only permit another search, so changed
  input is safe. Never cache absence. After eight consecutive scans finding a
  hit less than 256 bytes away, stop scanning until reset. This saves setup on
  dense text but misses later empty stretches.
- Ordinary full-Slice find checks in place of the short scan.
- Count checks before DFA counting, outside class and anchored shortcuts,
  except for a set that only a small class supplies.
- One-shot unanchored searches share a check, including ranges, `findInto`,
  `findResult`, RE2 `replaceFirst` and `extract` and Rust retries after
  empty matches splitting characters.
- RE2 `replaceAll` checks the remaining text before each search. Like matcher
  find it skips the shared check and applies the same back-off within one
  call.

With a cached
[final-line reverse DFA](#trino-text-dependent-assertions-and-full-case-folding),
defer the check at context end until DFA failure. A reverse no-match
already decides. Check earlier-ending ranges normally.

**Costs.** In 2.1 development on r9g, Java
`leipzig/bounded-strings-ending-z` took 0.02 times as long with the
check. A late hit adds a pass up to that hit. The following comparisons
include small differences that may be noise.

- All four languages slowed on r9g and r8i for `rsc/reallyhard0-1k` and
  `opt/reverse-suffix/no-quadratic`. The latter exposes 512-bit setup
  on r8i. `rsc/reallyhard0-1mb` also slowed except for RE2 on r9g.
- On r8i, `sherlock/ing-suffix` find loops slowed slightly in RE2, Rust
  and Trino, and short `leipzig` lines in RE2.
- All four lost on both hosts on 300-byte lines ending in a match or
  containing `,z` without a match and 1,100-byte lines ending in a match.
  The larger RE2 and Rust rebar loss on r8i reflects C2 compiling both
  cold exits of the paired DFA loop and spilling the row reference.
  Check timing can change which exits survive warm-up. This slow mode
  also occurs without the check on 2,000-byte lines.

### Large Literal Alternations

For more than 64 nonempty case-sensitive literals without captures,
Regulator uses a leftmost-first Aho-Corasick automaton ported from the
aho-corasick crate's noncontiguous NFA. The Rust regex crate also uses
this strategy without a regex program. Without this route the reverse DFA for
`dictionary/search/english-10` can fail admission, leaving the NFA to expand
thousands of root branches per byte once the candidate cursor gives up.

**Extraction.** Preserve priority through factored prefixes, empty
suffixes such as `absentmindedness(?:|'s)` and classes of at most 16
code points. A choice must end its concatenation. Expanding `[ab][cd]`
would multiply choices. Omit final alternatives equaling or extending an
earlier literal but count them toward 64. RE2 longest match and elements
flagged for folding stay off this route. A class already folded by the
parser, such as Rust's `[Kk\u{212A}]`, is an ordinary class.

Bound nesting at 256, expanded literal bytes at 2^22 and extraction
work at 2^24 to avoid quadratic copying. Switch to spelling one literal
at a time if lists exceed eight times the set's memory allowance or
duplicate lookups exceed eight extra slots per lookup plus 1,024 in
total. This can admit a fitting set despite expensive temporary lists.
The trie for 64 or fewer alternatives shares this work bound. Exceeding it
keeps the program. Each level holds at most 64 literals of at most 64 bytes,
so its lists need no byte charge.

**Routes.** Trino takes a fitting set from the forward share before
compiling a program and uses it for every operation, as for its small
trie. RE2, Java and Rust keep a fitting program, charging the set beside
it to forward DFA space.

| Operation with program and set | Route |
| --- | --- |
| Group-zero matcher find | Automaton within the region |
| Full-Slice boolean find | Longest-match DFA if it can initialize, otherwise set |
| Count | Set if it has a window shift table or the first-match DFA cannot fit, else DFA |
| Other operations, including anchored and full matches | Program |

The first-match DFA can fit when the longest-match DFA cannot. A failed
DFA count can restart on the set through the matcher. The window shift table
choice covers even inputs too short to skip, an unmeasured case. In
2.2 development on r9g and r8i, `english-10` full-Slice count on the
automaton alone took 0.40x to 0.60x the program's time.

If forward compilation exceeds the budget, first fit a temporary trie
of **all** literals into the forward share, then fit the set beside a
sorted list of literals extending others. Otherwise compilation still
fails. Keep no reverse expression. Anchored search walks goto edges and
takes the deepest state with its own match. A descendant can survive only
for a higher-priority literal. Full match also consults the list because
`sam|samwise` never reports `samwise` in a search but matches it in full.

**Search tables.** Add these in order where space permits.

1. With shortest literal at least four bytes, use Wu and Manber's hashed
   window shift table on searches of at least 64 bytes. The window is the shortest
   length capped at 16. Hash its last two bytes, three from length six.
   Reject a 1 to 64 KiB table with more than a quarter zero entries.
   Zero means walk the trie. After each failed walk, hand the rest to
   the automaton past 4,096 edges plus two per byte advanced. One walk
   can overshoot, but near misses stay linear.
2. Fit complete byte-class rows through the deepest affordable level up to
   three, with at most 1 MiB of entries. Resolve failure links in advance.
   On sparse rows, reject bytes above the last edge, then use that edge
   as a sentinel in Knuth's ordered search.
3. With vectors and at least 64 bytes left, skip to a leading byte on a
   second root miss. Use the DFA's two- or three-byte scan, a contiguous
   range of 4 to 64 or nibble tables for 4 to 64 bytes with at most eight
   high nibbles. Stop after four consecutive skips shorter than 16 bytes.
   When neither the byte at a window start nor the next byte starts a literal,
   the window search uses this scan to reach the next leading byte. It hands
   the short tail to the automaton. At the short-skip limit it instead resumes
   plain windows with a fresh walk allowance through the last full window. A
   later automaton handoff resets the short-skip count.

With a program, drop root skipping unless both forward DFAs can initialize
beside the set stripped of search tables. Drop the dense rows and window shift
table together if that restores a DFA's ability to initialize. Otherwise dense
rows and the window shift table can stay even when a DFA cannot fit. Table
fields cost 24 bytes with compressed pointers even without rows and can move a
budget boundary.

**Costs and alternatives**

- Dropping a fitting program when the longest-match DFA cannot start
  saves memory but slows `english-10` compilation and short finds on
  r9g and r8i, search on r9g and per-line find on r8i.
- Walking sparse edges and failure links for boolean find loses on dense
  leading bytes on r9g and r8i. Without dense rows and skips, counting
  `english-10` on the set also lost on both.
- Walking every root byte loses on 1,024-byte rows. Root skipping costs
  time on `english-10` on r9g.
- Sentinel scans hurt `english-10` on both hosts and Trino gd sparse
  contains on r9g.
- Dense rows cost memory and slowed Java gd `set-dense-english`
  `reusedContains` on r8i (bimodal) and Trino synthetic gd
  `set-sparse-numeric` `reusedContains` on both.
- The window shift table alone loses on Trino gd `set-sparse-numeric` and 1 KB
  `LITERAL_SET` rows. The same dictionary benefits on `set-dense-english`, so
  compilation alone cannot choose.

### Boolean Partial-Match Specializations

A full-Slice `find` may only need to answer whether a literal occurs.
`lookingAt` may need a prefix comparison and `matches` an equality
test. Compile each route once when normalized analysis proves the same
answer. RE2 and the Rust crate likewise avoid capture work for existence
checks. See
[boolean-call shortcuts](docs/reference/OPTIMIZATION_CATALOG.md#boolean-call-shortcuts)
for the Thompson, Cox, PikeVM and .NET precedents.

**Dispatch.** Like the Rust crate, select a strategy at compile time.
The language class supplies the ordinary engine, including nullable-start
finds. RE2 also has `EmptyMatchFilterRe2` for
[filtered empty matches](#re2-empty-match-options). Nonempty shapes can
override find, count, lookingAt and matches where needed. Exact literals,
literal kernels, alternations, sets without programs, fixed widths, class
runs, byte tables and scan plans each have their own class. A program-free
set overrides internal matching too. Trino subtypes call span matchers
directly because compiled-pattern dispatch costs extra on Graviton.

A single class at a call site lets C2 inline one final route. More than two,
counting generated classes, can force virtual dispatch. Keep fixed dispatch
costs independent of input length, free of matching storage and within the
protected-path gate on Intel and Graviton.
Separate switches keep each literal operation's branch profile local.
The scan-plan flags fit in the ordinary pattern's padding in the measured
120-byte `Re2` layout with compressed references.

- Scan-plan find keeps contains, prefix, equality and final-line equality
  kernels. Patterns without a scan plan also have suffix and final-line
  suffix. `matches` and `lookingAt` keep their own literal tests.
- Otherwise use the [plan](docs/benchmarks/SCAN_PLAN.md#integration)
  and stop when success is certain. A start-anchored plan can count in
  one attempt. Eligible anchored boolean calls through 48 bytes can use
  the ordinary engine if its DFA supports the assertions. Unanchored
  plans can hand dense or excessive work to the engine.
- Ranges, boundaries and captures need their own proof. Without a
  specialized route they keep the DFA, OnePass, BitState and NFA paths.
  Matchers returning only group zero must stay within the region. For
  `abc|x|ab` a region cutting off `c` can still match `ab`.

**Exact literals.** For a nonempty exact literal, full-Slice find and
count use `Prog.prefixAccel`. Count advances by the whole literal.
Empty matches keep their language's advancement. A group-zero matcher
and capture-free unanchored one-shot searches use the same span search
as Trino. Use `Slice.indexOf` only when the probe is the first byte and
fewer than 64 bytes remain in the **Slice**. It can read beyond the
region by less than 64 bytes. If the first hit ends past the region,
no later hit fits. Otherwise the prefix scan reads only the region.
One-shot calls with captures keep the engine. Override `matchInto`
without workspace parameters because unloaded signature classes can
prevent inlining. The DFA route for `findInto` of `literal` lost to the
Rust crate's substring prefilter on r8i.

Bound the work of long partial matches such as 500 `a`s, `b` and 500
more `a`s in a run of `a`. Following CPython, Go and memchr, charge
failed comparisons including the mismatch. Past progress plus 64 bytes,
continue at the next start with Knuth, Morris and Pratt's algorithm.
This keeps contains and exact prefix scans linear, including the vector
and word pair scans, first-and-last checks and moved probes. The scans
build on RE2, Muła and memchr.

- Prefix shifts must fit the program's DFA allowance or compilation fails.
  Below 64 bytes a nonrecurring first byte permits a shared read-only
  table at no charge. Folded prefixes keep their nine-byte cap.
- For contains with at least two literal bytes, use the retained search
  from 64 input bytes. Shorter windows keep `Slice.indexOf`, bounded by
  `(n + 1)² / 4` failed comparison bytes for length `n`. Reserve whenever
  it fits for Trino or literals longer than 64 bytes. Other reservations
  preserve forward DFA initialization. Without the kernel use substring
  search. Scan-plan literals have a separate 256-byte cap and can check
  every candidate.

**Byte tables and runs.** Reserve a shared table before DFA initialization
if it fits and there is no scan plan. The core table route handles find
and count through 64 bytes inclusive. Find also tests a capture-free run
such as `x+` there. Longer finds use the program. Run counts and longer
table counts can use the [class counter](#bounded-character-class-counting)
before DFA counting. Trino can count directly on the table at any length.
A group-zero matcher uses the table with **fewer** than 64 bytes left
and can use the forward cursor from 64 bytes. Capturing iteration and Rust
searches of partial regions that keep input context bypass the table.
Compact class find stops at the minimum. Anchored calls fail immediately if
the first byte is outside the class. Otherwise they run the same search, which
can scan farther after a short first run. Accept only a span starting at the
first byte and reaching any required end.

**Alternations and fixed widths.** When a general find would otherwise
run, share Trino's span matchers for find and count. Single-byte tables
and class counters take precedence for group-zero iteration.

- Following Perl and Rust's priority tries and Hyperscan's masked folded
  checks, bound small alternations to 64 literals of at most 64 bytes
  each. Restarting at each byte or comparing candidates at filter stops
  would otherwise cost too much. From 64 bytes a
  [start literal filter](#start-literal-filter) can skip sparse stops.
  Dense starts can return find and count to the DFA when available.
- With a program, group-zero iteration uses the small matcher below 64
  bytes. Longer windows can use a lazy candidate cursor for differing
  lengths or a forward cursor for equal lengths. Staying on the small
  matcher slowed 1 KiB `ERROR|WARN|FATAL` rows on r9g and r8i.
  [Large sets](#large-literal-alternations) keep their own search.
- [Fixed widths](#fixed-width-rare-class-candidates) also serve group-zero
  iteration and unanchored one-shot calls, avoiding engine setup on ISO
  dates. A find that bails restarts at its original start. Trino's
  program-free matchers answer every operation.

**Dot-star spans.** Following GNU grep's widening of a literal to its
line and motivated by Joni, widen the first literal hit of an unanchored,
greedy, capture-free `.*literal.*` over both adjacent runs. Use a nonempty
exact literal of whole characters and matching dot rules on both sides.
Use the contains search where available from 64 bytes, otherwise
`Slice.indexOf` within the window. No long-window reject is needed.
Reserve after contains, yielding to forward DFAs even in Trino.

This serves counts, group-zero iteration and unanchored range finds,
`findInto`, `findResult` and RE2 `replaceFirst` and `extract`. Keep
`matchInto` and the contains call direct to preserve inline depth for
word reads. RE2 `replaceAll` reaches the matcher through the engine.
Anchored calls keep the engine because searching beyond a stop could
return a later start.

- Compile the encoding and stops into width tables. Require line feed
  among at most eight stops, at most three ASCII. After the first ASCII
  stop, scan back from the literal to the last one and resume after it.
  Malformed input and non-ASCII stops can move the start farther. Count
  walks only the trailing run and resumes at its end. For `[^\n]`, scan
  ASCII inline first, then use vectors with at least 64 bytes remaining.
- Latin-1 and Rust byte dots without Unicode consume bytes. In UTF-8,
  `[^\n]` accepts C2–F4 leads with the appropriate continuation bytes,
  including overlong three- and four-byte forms, encoded surrogates
  and values above U+10FFFF. Reject bare continuations, C0, C1, F5–FF
  and broken or truncated sequences. This applies to Trino too.
- Rust CRLF dot also stops at `\r`. Java's default adds `\r`, U+0085,
  U+2028 and U+2029 to line feed. With non-ASCII exclusions require
  exact member encodings. Java `(?d)` keeps the line-feed rule. A Rust
  Unicode dot in a byte program cannot use this matcher.

**Ordered literals.** Adapt Trino LIKE's ordered search for unanchored
full-Slice boolean find. Search each exact literal after the previous
one. Outer gaps may match empty. Interior gaps must accept every byte
sequence because the search skips them unread. RE2 `a\C*b\C*c`,
Latin-1 `a(?s:.*)b(?s:.*)c` and Rust bytes `(?s-u)a.*b.*c` qualify.
Keep the engine with tagged alternation or insufficient forward space,
preserving DFA initialization.

UTF-8 `(?s:a.*b)` must keep the engine's rejection of `61 ff 62`,
`61 80 62`, `61 c0 80 62` and `61 e2 82 62` in RE2, Rust and Java,
even though Java leaves malformed input unspecified. Trino's separate
[contains route](#trino-compatibility-adapter) checks dot-all gaps and
defers to the engine on an invalid gap.

**Costs and alternatives**

- A plan checking both neighbors of `@` and sampling density for
  `([^ @]+)@([^ @]+)` cost space and was removed; use the gated inner
  search where eligible. Without it, in 2.2 development on Graviton,
  lh3lh3 email finds took 1.04 to 1.06 of their time with the neighbor
  plan, and Intel ranged from flat to slower.
- Unconditional scalar literal and table counts lose on long sparse
  inputs. Table iteration loses on 1,024-byte rows.
- Prefix reuse speeds up dense literal counts but costs time on C8i sparse
  literal count over 32 KiB.
  C8i whitespace contains also slowed, especially native, on a DFA
  route. JIT layout is a possible cause, unproven for either loss.
  Small key/value contains costs across C9g, C8g and C8i and eight bytes
  of object growth are accepted alongside the literal and delimiter gains.

### Match-Every-Byte Shortcut

A full match needing at most group zero can accept the remaining range
directly when the compiled expression is a star over any byte (`\C*`)
or any Latin-1 character (dot-all `.*`). OnePass also takes this shortcut for
boolean calls. UTF-8 dot-all must still reject malformed sequences its
character ranges cannot consume.

### Fixed-Width Rare Class Candidates

For `[a-q][^u-z]{80}[x\xE0-\xFF]` the lazy DFA can exhaust its cache.
Search for one position's possible first bytes and verify the others
around each hit. This follows Oniguruma and Joni's weighted map search,
.NET's fixed-distance sets and Hyperscan's lookaround, motivated by the
Rust crate's everyday spans.

Use 2 to 256 fixed positions without captures, folded literals, lazy
repeats or assertions. Exclude all-literal patterns and mixtures of
non-ASCII raw bytes with multibyte character positions. Latin-1 and
non-Unicode Rust byte positions consume one byte. UTF-8 classes follow
their compiled byte ranges even on malformed input. A UTF-8 character never
starts on a continuation byte, so later starts have later candidate
characters and the first verified candidate gives the leftmost span.

- For all-ASCII patterns up to 64 positions with a singleton, choose
  the first singleton regardless of frequency. Otherwise require less
  than 1% estimated English probability, preferring all-ASCII candidates
  and then the rarest. Price high bytes like the rarest ASCII byte.
- A retained inner literal search with shortest member at least two
  bytes wins over fixed width, including pairs. For `[a-z]shing`,
  `s` alone stops too often. Keep the ordinary search below the inner
  minimum. Omitting a second matcher for counts and matcher finds under
  64 bytes can cost time, but neither choice won consistently.
- Only the rarity-based choice yields to a literal prefix scan or a
  [one-bit start literal filter](#start-literal-filter). An ordinary
  start-byte scan or class filter does not displace it. If it can bail,
  it also yields to an eligible matcher class counter. Trino builds
  a program to check precedence for rare candidates and predicted
  multi-byte inner searches. A matcher that can bail needs the program.
  Otherwise Trino can use a direct subtype, even if the program cannot
  fit but the matcher fits the forward share.

**Scanning.** For a single candidate byte choose vectors once with at
least 1,024 possible positions and vector support. Otherwise use
`Slice.indexOf`. For multiple bytes sample density to choose a
table or vector byte-set scan. Counts can resample a scalar choice.
Omit the DFA's separate productivity check. Keep a separate short loop
for one-byte positions with one candidate byte and no bail. Count calls
it from each match end.

Load each position's mask for bytes 0–63 and its XOR with the mask for bytes
64–127 independently of the byte. Bit 6 selects the result without branching.
Only byte patterns with members above ASCII need two extra words per position.

Following memchr and aho-corasick, give up for this find or whole count
when a candidate set containing high bytes has at least 64 failures at
more than one per 32 bytes scanned. As in RE2's DFA, a bail affects only this
search. ASCII candidates never bail. Restart find on the engine. Count keeps
completed matches and resumes at the last match end. If the ordinary count of
the rest bails, the whole count bails.

Against the engine, the matcher sped up counts of
`[a-q][^u-z]{80}[x\xE0-\xFF]` on English text on r9g and r8i.

**Costs and alternatives**

- In 2.1 development on x86-64, the separate vector route raised Trino
  `isoDate` `reusedCount` from 21.4 to 22.1 ns. Graviton tied. Building
  the program also slows single-use Trino ISO date contains on r9g and r8i.
- Rechecking length or retaining vector state slows short rows on
  Graviton and x86-64.
- Branching on bit 6 helps dates, UUIDs and phones but hurts prose on
  `[a-q][^u-z]{80}x` and `[a-q][^u-z]{80}[x\xE0-\xFF]` on both.
  Even branchless results include small losses on both wide rows.
- Byte-indexed masks and a shared loop slow reused `isoDate`, `uuid`
  and `trinoPhone` in all languages on Graviton and x86-64.
- Keeping the count inside the search adds spills on Trino `uuid`.
- Choosing the Cyrillic letter over the digit in `[0-9][^\n]{10}[а-я]`
  loses on Russian text on Graviton and x86-64.
- Ignoring program scans slows `(?i)Шерлок Холмс` on Russian text.
- Ignoring counters slows `[а-я]{5}` on Russian and `[一-龥]{3}` on Chinese
  on Graviton and x86-64.
- Without the bail, Russian `[а-я]{3}[.,]`, `[а-я]{2}[.,!?]`,
  `[А-Я][а-я]{3}` and `[а-я]{4} [а-я]{4}` lose in all four languages
  on Graviton and x86-64.

### Bounded Character-Class Counting

Count a greedy nonempty repetition of one class by splitting each maximal
run at the repeat maximum and counting a remainder only if it reaches
the minimum. An unbounded repeat gives one match per qualifying run.
This preserves leftmost-first counts without restarting the engine at
each match. The JDK scans greedy runs directly. Lamport's word tests,
Hyperscan's shufti and .NET's `IndexOfAny` inform the scans. Rust crate
comparisons and rebar's `unicode/codepoints` motivated the counter.

**Which counter**

- **Compact.** For leftmost-first matching use a Unicode class with at
  least 32 ranges and a member above U+00FF. Require a variable repeat
  or at least 32 fixed repetitions. Exclude Latin-1, lazy repeats and
  repeats flagged for folding.
  Charge against the forward share. If it cannot fit, try compiling the
  program. Boolean find stops at the minimum. Anchored calls check that
  a run starts there and verify the requested boundaries.
- **Captures.** One group around a compact run spans the match. A
  counted repeat of the pattern's only group around such a class, as in
  `(\pL){150}`, takes the counter only when its program would write out
  the class at least 32 times, since those copies, not the capture,
  exceed the budget. The group is the match's last member, which every
  language sets from the last iteration. Shorter repeats and `+` of the
  group, such as `(\pL){3,9}` and `(\pL)+`, keep their program, so grouped
  and ungrouped runs may route differently. For
  [alternatives of captured runs](docs/reference/OPTIMIZATION_CATALOG.md#class-run-alternation-captures)
  of the same class in descending consecutive fixed lengths, the member
  count selects the group. This covers `unicode/overlapping-words`.
  Other captures keep their program.
- **Matcher.** For group-zero iteration, eagerly charge the forward DFA
  allowance for one large Unicode class or a greedy positive repeat,
  including byte classes. Require no captures or required prefix. Exclude
  longest-match repeats and fold flags on the expression. Java and Rust
  classes folded during parsing can qualify. A bitset needing U+40000
  or beyond before any tail, as for `\p{Mn}`, or insufficient memory
  leaves the program in charge. A tail alone does not disqualify `\PL`
  or Rust `\D`. Eager setup costs compile time and retained space even
  for Trino `regexp_like`. Boolean find keeps its own route.
- **General count.** Reuse a retained counter where eligible. Otherwise
  one writer builds the counter lazily for an unanchored run without
  required prefix or text-dependent assertions. Its table and retained
  ranges are outside `maxMemory`. Rust `\w` retains both its counter and its
  ranges, and `[\w\p{Co}]` can retain about 159 KiB in all. Single-use
  initialization costs time on C9g, C8g and C8i. Unsupported counts can use
  DFA counting or a fresh group-zero matcher. Callers can reuse a matcher for
  iteration. Changes to count initialization or fallback routing need separate
  qualification.

Count a single class, any character or any byte as a repeat of one only
if its ASCII start bytes account for at least half of English text.
Counting high bytes at the English preset's rate would admit sparse
`\p{Greek}`. Leave `[0-9]` and `\s` to faster skips. Even ASCII `\w`
loses on Russian. From 4 KiB, sample four spread-out 256-byte windows
and stop at member 65. With at most 64 members, try the DFA. If it cannot
count, use the counter. This extra single-member route is for count
alone. Trino class spans also use eligible repeats of dot-all.

**Membership.** Byte classes and ASCII-only classes need 32 bytes of
bits and read undecoded bytes. Unicode tables cover at least U+07FF,
up to 136 KiB. Store a final range reaching U+10FFFF by its start and
size the table to the preceding range or U+07FF, whichever is higher.
Mark any overlapping tail members. For a class including all non-ASCII
characters, the tail starts at U+0080. The table needs 256 bytes. It uses
[RE2's lenient read](#re2-scan-plans). Other classes accept exact
encodings of members, including any encoded surrogates they contain.
Invalid bytes fail and a valid U+FFFD remains ordinary.

**Finding spans.** Skip impossible starts with a byte table or, for
sparse sets, vectors after a scalar prefix. Read byte runs on the table
up to the repeat maximum. For an unbounded run of all characters, once
at the minimum skip by lenient character widths. A run of all scalar
values, such as Rust Unicode `(?s:.)+` in bytes mode, validates instead,
checking ASCII eight bytes at a time and stopping at malformed, truncated
or surrogate encodings.

**Counting runs.** Use arithmetic updates for byte runs except that
`+` counts members at input start or after nonmembers. Check UTF-8 in
32-byte chunks. For ASCII and two-byte characters collect membership
masks over 32 or 64 bytes. Otherwise decode with a branching partition
in stretches doubling from 32 bytes to 1 KiB, then stay in a separate
decode loop if checks keep failing.

Read `0x0101010101010101` from a field on AArch64 to keep C2 from rebuilding
it per word. Keep the constant on x86-64, where loading the field caused
spills and changed branch layout, slowing `letters-ru` on r8i. This follows
[klauspost/compress#1230](https://github.com/klauspost/compress/pull/1230) and
[golang/go#81755](https://github.com/golang/go/issues/81755). [Generated LIKE
kernels](#generated-trino-like-kernels) split their literal broadcasts the
same way but read the zero-byte constant from a field on both platforms.

The counting loop sped up letter-run counts on r9g and r8i.

**Costs and alternatives**

- No-match `(\w{200})` on English loses to a fitting 96 MiB DFA on
  Graviton and Intel. At 48 MiB the program without that DFA loses to
  the counter. Plain `\w{200}` shares the counter route.
- No-match `(\pL){40}` captures on English take 3.03 times as long on the
  counter as on its program's DFA on r9g and 3.53 times on r8i in 2.4
  development, because the counter reads each letter run to its end
  before rejecting it as too short; its count is unchanged. No-match
  `(\p{Greek}|\d){100}` captures take 1.086 times as long on r9g.
- Routing `+` of a group to the counter slows sparse finds: rare
  `(\p{Greek})+` in English rows took 1.64 times as long on r9g.
- Omitting a separate DFA for sparse compact counts from 1 MiB slows
  synthetic Greek code-point counts on Graviton and Intel.
- Skip the vector handoff after 64 or 128 run bytes. It hurt Intel
  line-heavy text. In 2.2 development on Intel, constructed ASCII
  `i1095-word-repetition` took 2.4 times as long without it. Graviton also
  loses.
- Keep the span search within C2's 325-byte inline limit by separating byte
  runs and region checks. This costs Intel Trino `\p{L}+` position and extract
  time but avoids a Graviton extract loss, which takes priority.
  `TestHotMethodSize` checks the span search's size.
- Splitting byte and decoding searches slowed Intel Trino replace. Reconsider
  only with an Intel profile of replace.
- Comparing the tail unconditionally slows `unicode/codepoints`
  `letters-lower` misses. Test a flag first.
- Block masks lose to arithmetic byte updates on Graviton. Tracking run
  length for short `\s+` loses on r9g and r8i.
- Retesting every 32 decoded bytes slows CJK on r9g and r8i. Nesting the
  decode loop and branch-free partitioning each cost more on Intel.

### Word-Run Plan

For `\b\w+\b` with an ASCII word class, check only the ends of each
maximal run. Interior positions lie between word characters. This follows
.NET's atomic loop before a boundary and addresses the Rust crate's
advantage on dense matches.

Require exactly two word boundaries with identical flags surrounding
one greedy positive repetition of a class contained in `[0-9A-Za-z_]`.
For bounded runs check both length limits. With a minimum above one,
unanchored search probes ahead to skip short runs. RE2 and Rust without
Unicode test only the adjacent byte across each end. Java, Trino and
Unicode Rust use the shared context check. In RE2 UTF-8, folding `[a-z]`
adds the Kelvin sign and long s, ruling out the plan. If it cannot fit
the forward DFA allowance, compile without it.

ASCII boundaries cost RE2 `\b\w+\b` compile and single-use count time
on r9g and r8i but speed dense iteration there and in non-Unicode Rust.
In 2.1 development on r8i, Java and Trino `\b\w{25,}\b` on short rows
without a qualifying word cost about 2.5 ns more than ordinary search.
Long-word rows benefit.

## Prefix scans, vectors and start filters

### Folded Prefix Candidate Scan

Regulator keeps RE2's nine-byte limit for case-insensitive prefixes. Two
independent loads and parallel masks replace ShiftDFA's eight dependent
shifts per block. This adapts Hyperscan's caseless Noodle scan and, like the
Rust regex crate, memchr's packed pair. Every candidate still has to match the
full folded prefix. Nine bytes bound the cost of a miss.

**Choosing the pair.** Rank bytes by the caller's
[distribution](#literal-probe-byte-selection), adding both cases of each
ASCII letter. Use `englishText()` in place of `uniform()`. Uniform weights
could never move the probes under the strict fourfold rule.

- Keep the ends for two or three bytes. Otherwise minimize the product of
  two probabilities at least two positions apart. Break ties by wider gap,
  then earlier start. Move only below a quarter of the ends' product.
- Adjacent bytes are correlated. A pair such as `th` in `the` stops more often
  than the product predicts.
- RE2 Latin-1 `(?i)Sherlock Holmes` probes `l` and `k` in `sherlock `.
  `(?i)Twain` probes `w` and `n`.

**Scanning.** OR input bytes with `0x20` at letter probes and compare
with lowercase. Other bytes compare exactly. With
[vector support](#candidate-masks-on-sve) and at least 1 KiB to scan,
`VectorPrefixScanner` tests a vector of starts at a time. Otherwise use
eight-byte SWAR words. Compare the remaining starts directly. A single
byte uses the byte-set scan at the same cutoff and SWAR below it.

SWAR packs the lowered bytes and case bits when the pattern compiles and
broadcasts the probes. A counted loop stops at a word with candidates. Those
starts and the tail share one comparison inside the method, keeping both SWAR
scans (pair and front-and-back) within C2's 325-byte inline limit. A separate
comparison or word test risks leaving case conversion out of line, slowing
`(?i)user` on short logs on r9g.

The vector loop normally counts whole vectors and verifies after leaving
the loop, as in [Literal Prefix Vector Scan](#literal-prefix-vector-scan).
For pair probability `p` and `n` lanes, if `1 - (1 - p)^n` reaches 15%,
verify inside the loop to avoid repeated exits. This dense kernel fits
the inline limit. Advance the first probe and load the second at a fixed
distance. Keeping both offsets live spilled them on r8i for `(?i)secret`
on logs.

- Dense candidates force frequent exits from the counted loop. With 64-byte
  vectors, CPython `error` puts a candidate in a fifth to two thirds of the
  vectors when probing `e` and `r`. Counting with end probes also slowed
  `(?i)Twain`, CPython `timeout` and RE2 Latin-1 `(?i)Sherlock Holmes` on r8i.
  Choosing rarer pairs sped up all three rows on r9g and r8i.
- A 10% cutoff would move `(?i)login` on r8i logs and `(?i)the` on r9g to the
  slower dense kernel.

English can underestimate actual stops. On r8i the counted loop can lose
on CPython `self` and `(?i)file` and English `(?i)Holmes`. In 2.1
development on r8i, `(?i)Holmes` took 1.10x the time of the scan that
verified inside the loop. On r8i the dense route can also lose on
CPython `error`, log `(?i)secret` and Java Unicode `(?i)Twain`. It can
slow log `(?i)error` and `(?i)info` and English `(?i)that`. Code layout
may contribute and some JVMs reverse the `that` result.

**Looking past a variable-width lead.** In Unicode, `s` can match long s
and `k` the Kelvin sign. Java Unicode case also admits dotted and dotless
i. Trino admits `ß` for `ss` and `ﬁ` for `fi`. A simple folded prefix
cannot cross those alternatives. Following Hyperscan's offset acceleration
and .NET 7's fixed-distance sets, look for a folded run common to every
match. In RE2, Rust, Java with Unicode case and Trino, `(?i)Sherlock Holmes`
can scan for ` holme` 8 to 11 bytes in, probing `h` and `m`.
`(?i)password` can scan for `word` 4 to 6 bytes in.

- Walk captures and concatenations. Split runs at nine bytes. Require an
  ASCII letter and at least four bytes, or three starting with an ASCII
  letter of folded probability below 1.5%. English admits `b`, `w` and
  `y` but excludes `f`, `g` and `p`. Rare punctuation such as `_` in
  `(?i)task_id` cannot qualify a three-byte run.
- Count earlier runs, fixed encoded characters and classes containing
  exactly one complete fold orbit toward the lead's byte bounds. Stop at
  a spread above eight bytes, a case-sensitive ASCII letter, an assertion
  or an unsupported expression.
- In a Trino full fold, count stretches covered by multi-character folds
  or orbits extending outside ASCII at their possible encoded widths.
  Stop at non-ASCII in the folded spelling, where `ß` becomes `ss` and the
  Kelvin sign and long s become `k` and `s`.
- Keep an exact prefix. With no prefix, choose the lowest pair probability,
  earliest on ties. Replace a folded prefix only for a strictly rarer run
  behind a variable-width lead, so ASCII-only folding keeps its prefixes. A
  one-byte folded prefix uses its single folded probability without squaring
  it.

Start scanning at the minimum lead. Subtract the maximum lead from the
first hit, clamping at the search start. No match can begin earlier.
The DFA, NFA and BitState can step through the lead spread without another
scan. A run replaces the DFA start-byte scan with one exception. For a
run at offset zero the first-match DFA keeps start tables only if they
give a [start literal filter](#start-literal-filter). In a capture-free find
the candidate cursor can then verify starts and return both boundaries in one
pass, saving a reverse search on Trino `(?i)think` on r9g.

For the [long-window check](#required-literal-absence-on-long-windows), a run
replacing a folded prefix counts as that prefix scan. For a run added where
there was no prefix, test the [start literal filter](#start-literal-filter)
with one-bit groups that the program would have had without the run. Use the
actual program's DFA initialization cost, so smaller tables can still change
the check and its reservation near the memory limit.

**Costs and exclusions**

- Crossing exact letters or taking punctuation alone displaced inner
  searches on `(?i:k)ey = value` over CPython and `[Éé]: \d+ ERROR` on
  logs on r8i and r9g. Trino also uses the inner literal for the former.
- Two-byte runs lost on Trino `(?i)file` in CPython on r9g and r8i and
  on Trino and Unicode RE2 `(?i)user` on r9g logs.
- Three-byte runs led by common letters hurt Trino `(?i)this` and `(?i)self`
  span counts on r9g and Trino's `elf` in CPython `self` on r8i. Excluding
  them gives up r9g gains on Trino `(?i)class` and `(?i)response` over
  English.
- For the constructed pattern `(?i)qsyou` on English text, `you` stops more
  often than `q`. RE2, Rust and Java slow on r9g and r8i, and Trino loses even
  more against its start-byte cursor. This is outside the published workloads.
- Requiring a fourfold advantage over a folded prefix hurt CPython
  `(?i)password` and left Trino `(?i)qsyou` slow.
- A factor of two still lost on `(?i)qsyou`.
- With 64-byte vectors, discard the selected run if it adds a prefix
  scan at offset zero. Trino counts lost on English `(?i)Holmes`, `(?i)this` and
  `(?i)think` and CPython `(?i)class` and `(?i)process` on r8i. This
  gives up wins on `(?i)works` and `(?i)watson`.
- Narrower vectors keep the run despite r9g losses on `(?i)this` and
  `(?i)think`. The width comparison included `this` and `class`,
  which the rare-initial test now excludes. The 32-byte choice is unmeasured.

#### Folded Run Behind A Start Literal

For `\bthe (?i)Sherlock Holmes` the cursor can skip common occurrences
of `the ` by scanning for ` holme` 12 to 15 bytes in. Behind the Rust-inspired
[transparent start
literal](docs/reference/OPTIMIZATION_CATALOG.md#transparent-start-literal),
extend the folded-run walk past line, text and word assertions without
consuming bytes and past exact ASCII letters at one byte each. Keep the folded
run rules above.
Choose the rarest eligible run, first on ties. Require DFA support for
the assertions and use the run only when its pair probability
is below a quarter of the literal's long-window pair probability. Rate
both under the same distribution, folding only the run. A looser margin
overvalues `you` in `\bgot(?i)syou` and causes excess verification.

For each hit, try the allowed starts once in increasing order. First check
the literal. Verifying a false start after non-ASCII text could make a
word-boundary DFA quit and increase the matcher's quit streak. Verify
anchored with the preceding context intact. Fall back on exhausted work
or a DFA quit. Other routes keep the literal.

The pattern reserves a second `Prog` from the forward DFA budget only if the
DFA minimum still fits. Otherwise the cursor scans for the literal. The second program costs
more memory than copying the SWAR loop but shares its code. Putting the run in
the main program and making the scan static slowed unrelated English `that`
counts in every engine on r8i by changing the compiled layout.

In 2.1 development on r8i with JDK 25, RE2 and Rust span counts for
`\bthe (?i)Sherlock Holmes` over English took 0.50x to 0.51x the time
of the literal cursor at `30011944a`.

### Literal Prefix Vector Scan

For an exact multi-byte prefix with no moved probe, test two bytes at
once. In `aqj` the second test skips most occurrences of `a`. This adapts
RE2's AVX2 scan, Muła's SWAR and fused pair search and memchr's packed
pair, rank table and short-input cutoff.

- With [vector support](#candidate-masks-on-sve) and at least 1 KiB use
  the preferred byte vector. Otherwise scan repeatedly for an ASCII first
  byte or use a SWAR pair for a non-ASCII first byte. Single bytes and
  [moved probes](#literal-probe-byte-selection) have separate scans.
- Start with the ends. If the first bytes have the shape of a multibyte
  UTF-8 character followed by more bytes, use its last continuation byte
  as the first probe. The lead often identifies only the script, as for
  `Шерлок Холмс`. A gap against Rust motivated this rule.
- For a smallest period from two through half the length, take the first
  unequal adjacent pair from that first probe onward, following Hyperscan's
  Noodle. This selects offsets 2 and 3 for `aaabaaab` and 1 and 2 for `éé`.
  Always taking adjacent bytes increases stops on `Sherlock Holmes` in
  English subtitles. Period one keeps the default pair.

The same vector pair serves exact literals behind assertions, the inner and
[window literal](#window-literal-search) searches and the long-window
required-literal check. The contains scan in `LiteralSearchKernel` and the
scan plan's vector required-literal filter keep the ends. Check the entire
prefix at each candidate. When failed checks exhaust the contains comparison
budget, KMP finishes in linear time.

`VectorPrefixScanner` isolates the optional module. Test whole vectors in an
inner counted loop and verify after leaving it. C2 compiles the test as an
innermost counted loop. This sped up literal rows on r9g and r8i.
`TestHotMethodSize` keeps this and the counted folded scans above C2's inline
limit and caps their size. Inlined copies varied with caller profiles and
compile order on [Holmes](#minimum-inner-literal-search-window).

In 2.1 development on r8i with JDK 25, the out-of-line counted scan took
1.13x to 1.16x the time of in-loop verification on Cyrillic sherlock in
all four regex languages. Dense candidates may force repeated exits.
RE2 `the-lower` also slowed on r9g and Rust and RE2 `no-match-uncommon`
on r8i.

Regulator omits the prefix literal set that would compare every literal after
a shared prefix byte. It would need a deferred memory charge and serve no
report row. Omitting it slows rebar's unpublished `rust-functions`.

### Literal Probe Byte Selection

`Re2`, `TrinoRegexp`, `JavaRegexp` and `RustRegexp` expose
`Options.setByteFrequencies`. The default
`ByteFrequencies.uniform()` keeps RE2's first-byte choice for exact
literals. Following memchr's rank table, choose the rarest later byte,
earliest on ties, only below a quarter of the first byte's probability.
Matching reads the selected offset. This applies to multi-byte prefixes
starting in ASCII and unanchored scan plans led by a multi-byte literal,
even one starting outside ASCII.

Shift each hit back to the candidate start and confirm the whole literal.
The prefix scan checks the farther end first. A plan finds the same first
whole literal as the first-byte scan, so attempts, failed work and the budget
stay unchanged.
Literal-led plans skip density hand-off. Moving a probe gives up the
vector pair even on well-modeled data. A mismatch can cost more per byte
while preserving linear work. In 2.0 development on r9g, probing `/` for
`https://` and `http://` ran 6.7-8.5x slower than the first-byte scan
over access logs.

**Choosing a distribution.** For mixed or log data, use `fromCounts`
or sample a few hundred kilobytes of whole lines across the data with
`builder()`. Counts use
`(count + 1) / (total + 256)` and can select any byte, including UTF-8
bytes. Each preset averages smoothed sources with equal weights and rates
every non-ASCII byte as high as the commonest ASCII byte. A preset can
therefore move only to ASCII. The
[generator](tools/byte-frequencies/README.md) pins the sources.

- `englishText()` uses 100,000 sentences each of Leipzig news (2025),
  Wikipedia (2016) and web text (2018), CC BY. Cleaning leaves out
  `# = [ \ ] ^ _ { | }` and almost all `@`, making them look rare.
- `json()` uses simdjson's Apache-2.0 examples once per document, excluding
  formatting and escaping variants, `github_events.json` and the random
  number array. Pooling bytes overweights large files and predicts GH
  Archive probes less accurately.

Modeled stops can rise with English on JSON, especially `/` for `GET /`,
and JSON on English. Both can misjudge logs, access logs, source, CSV,
Russian and Chinese. These comparisons count candidates only.

The option leaves single bytes, exact pair offsets, start filters, required
bytes, inner literal set filters, class pairs and folded inner literals
alone. [Folded prefixes and runs](#folded-prefix-candidate-scan)
use the caller's distribution even for the three-byte admission test and
substitute English for the `uniform()` singleton only. English can pick a
more common pair in other scripts, logs and code. The measured differences
on rebar Russian and Chinese, CPython and logs on r9g and r8i included
slowdowns but no material loss.

### Candidate Masks on SVE

Vector scans require `jdk.incubator.vector` in the boot layer and a
preferred byte vector of 16 to 64 lanes. Fewer lanes alias the nibble
tables. More exceed the replicated tables and `VectorMask.toLong()`.
Outside these bounds even fixed 16-byte vector scans use scalar or SWAR
code.

On aarch64 with 16 preferred lanes, `VectorSupport` reads HotSpot's
`UseSVE` once through the diagnostic MXBean. A positive value selects
one final comparison even for fixed 16-byte vector scans. An unreadable
flag, NEON and wider SVE keep separate comparisons. Wider SVE is unmeasured.
The one-compare form
reduces competition for predicate operations on r9g, including with
address calculations on JDK 26 and later (JDK-8354282). It follows
Muła's XOR and OR test and glibc's SVE2 `memchr` unsigned minimum.

| Test | On 16-byte SVE | Usual alternative |
| --- | --- | --- |
| Exact or folded prefix pair, scan-plan contains | XOR each probe after any case mapping, OR differences and test for zero | AND equality masks |
| Two start literals | OR each triple's differences, take their unsigned minimum and test for zero | OR two three-way matches |
| Inner literal class pair | Take each side's unsigned minimum over up to three differences, then OR and test for zero | AND the two membership masks |
| Two or three candidate bytes in either direction, one to four scan-plan run stops | Test the unsigned minimum of XOR differences for zero | OR equality masks |
| Start class pair or triple | Raise each unsigned distance from the low bound to at least the range width, subtract the width, OR and test for zero | AND unsigned range tests |

The RE2 [validating run skip](docs/reference/OPTIMIZATION_CATALOG.md#validating-run-skip)
adapts Keiser and Lemire's structural UTF-8 check to RE2's lenient
reading. It uses unsigned saturating subtraction and one sign test of the combined
violations on 16-byte SVE. It detects missing or unexpected continuation
bytes, `C0`, `C1`, `F5` through `FF` and the stop byte. Overlong three-
and four-byte forms, encoded surrogates and out-of-range values with
permitted leads pass this check. Other platforms OR separate masks.
This comparison is unmeasured. RE2 byte run stops that
also stop at non-ASCII take their combined test on every vector platform.

**x86 exceptions.** With 64 preferred lanes, compare the second exact
prefix probe under the first probe's mask to save a `kandq`. Also use XOR
for two unmasked start literals to avoid mask spills. Both folded kernels
keep separate compares here. Only r8i has isolated x86 measurements.
Ice Lake, Zen 4 and 5 and Cascade Lake take the same choices. The Cascade Lake
(AWS r5) comparison included other scan changes, so it cannot isolate these
choices. Other 64-byte architectures including A64FX keep the usual forms.

In 2.1 development on r9g with JDK 25, XOR took 0.82x the compare-and-AND
form's time for `aqj` on rebar's sherlock. Keep separate kernels so C2
can compile each test alone. Keep vectors and masks inside the loop or
in a helper with a single call site to avoid boxing.

- On r9g with `-XX:UseSVE=0`, XOR slowed `aqj`, `zqj`, sherlock,
  `no-match-common`, `Tom.{10,25}river|river.{10,25}Tom`,
  `imported/leipzig/huck-saw` and `BenchmarkTrinoScanPlan` `LONG_SET`.
  Folded XOR on NEON is unmeasured.
- XOR lost on r8i Cyrillic sherlock, `huck-saw` and `LONG_RETRY`.
  Keeping compare and OR gives up a `LONG_SET` win there.
- Masking the second compare slowed sherlock, `no-match-common` and
  `easy0` on r9g SVE. It hurt r8i 1 KiB `USER` probes only outside the
  counted loop.
- Folded XOR slowed case-insensitive sherlock without a counted loop.
- A mask helper boxed on r9g `zqj`.
- Even an inlined compare helper slowed r8i `aqj`.

All forms select the same candidates. CI exercises the compare forms on
x86 and checks selection of the one-compare forms on arm64.

### Small Candidate-Byte Vector Scan

A forward DFA can pack two or three possible start bytes into one integer
and scan for any of them without allocation. This extends RE2's first-byte
skip and Trino RE2J's start set with memchr's `memchr2` and `memchr3`.
The DFA still checks candidates in order.

Use vectors from 1 KiB with [vector support](#candidate-masks-on-sve).
From 4 KiB on vectors wider than 16 bytes, sample four 16-byte windows
across the text, following V8 irregexp's use of subject sampling. Four or more
hits select the separate scalar membership loop. Sampling on 16-byte
vectors duplicates too much work. [Counts](#once-per-count-start-byte-scan-selection)
can refine a borderline sample and hold their choice. A separate productivity
check can abandon candidate scanning altogether.

[Literal](#start-literal-filter) and [class](#start-class-filter) filters
take precedence. Larger sets of up to 64 bytes can use vector range tests
or Hyperscan-style nibble tables for mixed sets with at most eight distinct
high nibbles. Short or unsupported byte-set searches use the scalar table.

### Start Literal Filter

A common first byte can stop the DFA at almost every word. Check three
positions together instead. The case-insensitive Sherlock names can use
the first, fourth and eighth bytes. In `[а-я]{3}[.,]` the final punctuation
can be the most selective position. The filter only rules out starts.
The DFA or literal matcher decides each surviving candidate.

This adapts Hyperscan's Teddy via aho-corasick and the Rust regex crate's
three-byte rule. The mask merge follows V8 irregexp, the combined probes
Muła and memchr, and the ranking memchr and .NET 7's fixed-distance sets.
The [catalog](docs/reference/OPTIMIZATION_CATALOG.md#start-literal-filter)
credits the individual kernels.

**Choosing the positions.** Require vector support and at most 16 start
bytes for a non-nullable forward DFA. Walk up to twelve bytes along at
most 128 paths. Retry at six if an assertion or path limit stops the walk.
Also consider the first six positions of a successful walk. Use that
shorter filter if the deeper one fails or has higher estimated density.

1. Merge paths into at most 32 groups. At each position both paths must
   be narrow under the one-bit test or both wide. A narrow union must
   still vary in at most one bit. Thus case pairs stay together.
2. Choose three positions narrow in every group. Normally each position
   can vary in up to three bits, including the shared mask across groups.
   The one-bit variant allows one per group and two in the shared mask.
   Ignore positions past a possible match end.
3. Allow at most eight distinct masked triples. Minimize the sum of their
   estimated probabilities, multiplying independent positions. Use English
   ASCII frequencies regardless of caller options, 1/4 per UTF-8 lead
   and 1/64 per continuation. Require at most a quarter of the start
   set's English probability.

When a [start class filter](#start-class-filter) also qualifies, retry the
literal filter with one-bit groups. Keep it if it still qualifies. If it
fails, take the [class filter](#start-class-filter). Only the one-bit literal
filter can make the [fixed-width matcher](#fixed-width-rare-class-candidates)
yield on these grounds. Inner literal sets and literal alternations use
one-bit groups too.

- Merging with a wider narrowness test split `[ \t]` across paths,
  overflowing the groups for `(?i)да[ \t]+дом` on Russian text.
- Wider groups lost to the class filter on `[ab]*a[ab]{12}c` in all four
  languages on r9g and r8i. Where one-bit groups suffice, wider groups
  against the class filter are unmeasured.

**Rare starts.** Below 5% estimated start probability, keep the byte scan
unless a class filter qualifies or one of these exceptions applies.

- A mixed set of more than three bytes, as in `imported/sherlock/name-alt3`,
  can take the filter. Three positions can cost about as much as one
  nibble lookup and stop less often. Much rarer mixed sets are unmeasured.
- Other rare sets need 64-byte vectors and at most two distinct masked
  triples. The two scanner slots hold one triple each, duplicating the first
  if there is only one. If a wider mask produces more groups, retry with
  one-bit groups and apply the same density limit.

Both exceptions use the byte table below 1 KiB. Other literal filters
check three positions scalarly there. From 1 KiB use vectors, finishing
the tail scalarly. Long searches sample the filter's own stops and can
abandon a dense scan.

On r9g the rare two-slot filter slowed `name-alt2` and `name-alt4` with
SVE and NEON, except Trino `name-alt2` on NEON. Keeping the byte scan
forgoes a win on `imported/leipzig/huck-saw` with both. The 32-byte
choice is unmeasured.

**Two slots.** Compare the triples directly, ORing in each position's
mask. With no masks, test the first start scalarly before broadcasting
six values. Dense `imported/leipzig/tom-river` often stops immediately.
Use [XOR](#candidate-masks-on-sve) on 16-byte SVE and, for unmasked
triples only, on x86 with 64-byte vectors. The latter avoids spilling
one of the AVX-512 masks.

- On r8i XOR gained on `tom-river` but lost on `synthetic/window-guard-trip`
  in a comparison that may include other changes.
- Omitting the first check exposed a slow DFA register allocation on
  Rust `synthetic/window-dense-fail` on r8i.
- Moving the check into the scan on NEON grew the compiled code past C2's
  limit for inlining an already compiled method. Unmasked XOR on NEON, AVX2
  and wider SVE is unmeasured.

**More groups.** Look up one bit per group from each byte's low and high
nibbles and intersect all six results. Repeating 16 entries over 64 bytes
lets the index wrap without an explicit mask. As in aho-corasick's Teddy
and Hyperscan's shufti, shift 16-bit lanes on x86 to avoid widening and
narrowing byte shifts. Other platforms shift bytes directly.

Normally load one vector per position. On Linux x86 with 64-byte vectors
and AVX-512 VBMI, follow Hyperscan's VBMI Teddy. Load once at the first
position and align the other two results with one `vpermb` each. Exclude
lanes missing the third byte and advance by 64 minus the first-to-third
distance, at most eleven bytes of overlap. HotSpot exposes no VBMI flag.
Read the first `flags` line of `/proc/cpuinfo` once. Require the whole
token `avx512vbmi`. VBMI2 alone, missing flags, read failure and other
operating systems keep three loads.

- Sliding bits from the preceding step needs permutes and blends. It
  slowed Rust `tom-sawyer-huckle-finn` and `sherlock-casei-ru` on r9g NEON.
- Out-of-line helpers boxed vectors on r8i `sherlock-casei-ru` and
  `imported/leipzig/tom-sawyer-huckle-fin-insensitive`.
- With a low-nibble mask, 16-bit shifts slowed `tom-sawyer-huckle-finn`
  and `sherlock-en` on r9g. Shifts outside x86 and aarch64 are unmeasured.
- Three loads lost to sliding on r8i `tom-sawyer-huckle-fin-insensitive`.
  On r9g the comparison ranged from small gains to a small loss across
  that row, `sherlock-casei-en`, `sherlock-casei-ru` and Hyperscan's
  `literal-casei-english`. NEON, AVX2 and wider SVE lack measurements
  of this three-load form.
- On r5 Cascade Lake, one load with emulated permutes lost on Trino
  `trino-operations/extract-delimiter` on three of four hosts. It also lost on
  Rust `sherlock/name-alt2`. Three loads also beat one on `sherlock-casei-ru`,
  `tom-sawyer-huckle-fin-insensitive` and `sherlock-casei-en`. These
  comparisons include other scan changes. Ice Lake and Zen 4 and 5 take the
  VBMI path without isolated measurements.

**Literal alternations.** For capture-free leftmost-first matching, the
[alternation matcher](#boolean-partial-match-specializations) follows
Perl's and Rust's ordered tries and Hyperscan's masked caseless compare.
Build the filter from the literals with positions past each end accepting
every byte. Keep the filter only with vector support and an estimated
density of at most 1/64.
With at least 64 bytes left the filter can skip to a candidate. Compare the
literals starting with the candidate's byte in pattern order, preserving the
trie's choice. This retains a 256-entry table and may compare a shared prefix
repeatedly across up to 64 literals. The measured rows had at most two per
leading byte. Short searches read the root table directly.

Folded ASCII alternatives require the filter and have no trie. Set the
case bit at each folded letter and index both leading cases. Even the
root loop compares literals, so cap their total length per leading byte
at 64 bytes to bound near misses. Accept only ASCII spellings and exact
two-case classes such as Trino `[Tt]om|[Ss]awyer`. Cyrillic folds and
larger classes, including Unicode `s` and `k` in RE2 and Rust and `s`,
`k` and `i` in Java `(?iu)`, cannot use this folded matcher alone.

Choose separate exact and folded classes at compile time and dispatch
directly. Sharing the loops slowed exact `ERROR|WARN|FATAL` finds on short
log rows in Trino and RE2 on r8i. A small loss remained with separate
loops. In 2.1 development on r9g the split made RE2 and Rust
`casei-en-find-64k` 8-10% slower than shared loops. C2 reloads the input array
at each sampled position in the folded search. The 16 KiB find skips sampling
and showed no such RE2 loss.

- Code alignment did not recover the shared loop's Trino loss on r8i.
- Wrapping the sample or choosing the initial route early left the reloads.

**Dense stretches.** With at least 64 KiB left, sample 64 positions.
Eight or more hits select the root table for the next 64 KiB. Otherwise use
the filter. Resample at the next interval unless the filter stopped less than
once per 16 bytes.
Repeated cold samples cost time on Tom Sawyer and Huckleberry Finn.
Counts, Trino matcher finds and Trino position, extract-all, split and
replace carry that choice between matches. Keep stop counts local to the
call or cursor because the compiled matcher is shared. Reset a Trino
matcher's cursor with the matcher.

- A dense first sample sends RE2, Java and Rust boolean find and count
  to the general engine with the matcher's charge still deducted. Rust
  root checks lost to the DFA on `ERxO` near misses for `ERROR|WARN|FATAL`.
  A later hand-off would repeat work. Trino's standalone alternation
  matcher has no general engine and keeps the root table.
- RE2, Java and Rust matcher finds use the program from 64 bytes and the
  root table below it. Keeping the alternation loop for 1 KiB
  `ERROR|WARN|FATAL` finds slowed r9g and r8i. The DFA candidate cursor
  created for long finds is separate from the alternation matcher's route
  cursor.

**Trino full folding.** On `imported/sherlock/name-alt3-casei` extra
spellings overflow the DFA filter's eight distinct masked triples. Using the
engine alone loses to Rust on r9g and r8i.
For eligible ASCII alternatives, keep the compiled engine alongside the
folded matcher. Charge the matcher and the non-ASCII escapes defined below to
forward DFA memory. If they cannot fit, keep the engine alone. The charge can
itself prevent first-match DFA initialization.

An escape is a non-ASCII fold partner or a character whose multi-character
fold starts with a folded literal character. Even `(?i)foo|bar` checks for
the `ﬀ` ligature. Search for leading bytes and confirm whole escapes.
Resume one byte later on a false hit. Malformed bytes splitting an escape
also prevent that spelling from matching. Without an escape only ASCII
spellings can match. Finding one costs the check plus the engine search.

- Count, extract-all, split and replace check the whole input first.
- Contains needs an escape check only on a miss. Extract, position and
  matcher find check escape starts from the search start up to but excluding
  `min(input length, s + L)`, with `s` the folded match's start (the last
  needed occurrence for position) and `L` the longest folded literal in
  bytes. Check the rest on a miss or too few occurrences.
  Before the first escape each matched character costs one ASCII byte,
  so an earlier match requiring an escape must encounter one in that window.
- Count an escape even if it ends beyond the window. A matcher checks only
  new starts. On an escape, let the engine answer from the last match end
  for the rest of the input. Never combine partial answers.

When the first-match DFA already uses a start literal filter, another full scan
slows Trino `sherlock-casei-en` counts on r9g and r8i. Below 1 KiB make
one ASCII check for every operation. Use the matcher only on all-ASCII
input. On longer inputs use the engine directly for all-match operations
and keep the window rules for first matches. If the DFA cannot initialize,
keep the escape checks.

### Start Class Filter

For mariomka/ip, scanning for digits alone stops at almost every number.
Check the first two or three byte ranges together, adapting Hyperscan's
double shufti and .NET's fixed-distance sets. The DFA verifies every hit.

Walk all paths from the start, taking the union at each offset before
the earliest possible match end. Cover each union with its smallest
unsigned interval. Gaps can admit extra candidates but cannot hide a match.
Reject an assertion reached during the walk, fewer than two offsets,
reversed, start-anchored, nullable and prefix-accelerated programs.

Require vector support and a start set with its own vector scan, either
two or three bytes, a range or a mixed set with nibble tables. Use English
probabilities regardless of caller options. Require start probability at
least 0.2%. Keep the third offset only if it cuts the pair's estimated
density at least fourfold. Multiply the selected range probabilities.
Accept at most a sixteenth of the start probability and strictly below
0.2%, as for an [inner literal class pair](#inner-literal-class-pairs).

A qualifying one-bit [literal filter](#start-literal-filter) wins. Wider
groups yield to the class filter. A fixed-width matcher never yields to
the class filter itself. From 1 KiB use counted vector loops and the
[platform range test](#candidate-masks-on-sve). Check the tail scalarly
within bounds. Shorter searches keep the start-byte table, including
rebar's per-line date model. Long searches sample the filter's stops.

In 2.1 development on r8i the filter counted rebar mariomka/ip
4.3-4.6 times faster than the start set's scan. Always checking just two
offsets lost on r9g and r8i for that workload, dotted quads and
lh3lh3-reb/date.

## Prefilters and multi-pattern matching

### Prefilter Atoms

`FilteredRe2` keeps the atoms its own simplifier produces. An atom is a
literal used to select candidates. Matching patterns must remain candidates,
but RE2 syntax does not prescribe the atoms or their IDs.

For `abc[0-9]{2}` Regulator produces atoms `abc0` through `abc9`.
Like RE2's `BuildInfo`, stop extending a run of exact strings when the
next cross product would exceed 16. RE2's `simplify.cc` nests the expanded
repeat, so the two digits exceed the limit together and leave just `abc`.
`ConcatBuilder` flattens the repeat, joining the first digit to `abc`.
Factoring an alternation can likewise change the atoms.

A surrogate such as `\x{D800}` is not a Unicode scalar value and has no case
fold, so it gives no atom. Require the runs on either side independently with
AND. A class containing a surrogate adds no constraint. Thus `\x{D800}abc`
still requires `abc`.

`atoms()` lists distinct atoms in order of first encounter, visiting each
pattern's retained prefilter depth first. Upstream `AssignUniqueIds` walks
a breadth-first list of all patterns backward. IDs need not agree.

### Prefilter Source Tree

Each builder parses once and passes the same parse to compilation and
`Prefilter.fromParsed`. The latter simplifies with the pattern's dialect,
case folding and budget. If expansion exceeds the budget or the walk
exceeds 100,000 visits, keep the pattern as an unconditional candidate.
Only the input kept for the [reverse program](#memory-budgets-and-dfa-caching)
may be needed later. Filtering keeps no original parse tree.

### Prefilter Tree Keeps Every AND Edge

With a three-byte minimum, take one alternation of `kxx.*abc` through
`sxx.*abc`, `kyy.*def` through `syy.*def` and `abc.*def`. On `abcdef`
upstream `FirstMatch` misses the last branch. Both `abc` and `def` have ten
AND parents. RE2's `PrefilterTree` considers children with fewer parents
first.
Once it estimates at most one candidate, it prunes remaining edges from
children with more than nine parents and lowers the required count.
Removing every incoming edge leaves nothing to trigger the AND, so
`AllMatches` can miss it too. The
[filtered golden generator](tools/re2-golden/README.md#filtered-goldens)
prints the upstream answer.

Regulator drops children that cannot constrain candidates from an AND and
drops an OR if any child cannot constrain candidates. An empty AND leaves no
constraint. Regulator merges duplicates, collapses a single distinct child and
keeps every remaining edge. Matches propagate upward as in RE2. Each child
counts once. An AND fires only when all its distinct children match.
Per-search storage for matched entries and AND counts can switch from sparse
to dense, following Chambi, Lemire, Kaser and Godin's Roaring bitmaps.

`potentialPatternIds` can give fewer candidates than `AllPotentials`
where pruning widens a filter and more where it loses a match. Keeping
the edges costs extra visits on both uap-core browser and OS rules even
though their test user agents give the same candidates.

### Language-Specific Filtered Collections

Each collection verifies candidates in its own language. Using RE2
matches to select Java candidates would miss the uap-core rule
`^(go-cli)\s(\d+)\.(\d+).(\S+)` on `go-cli\u000B1.2.3`. Java and Trino
include vertical tab in `\s`. RE2 excludes it.

The four collections share the operations in `FilteredPatterns`. It compiles
atoms as quoted literals into an internal `FIND` set, searches canonical text,
walks the tree and verifies candidates against the original input. If the
set's DFA does not fit the [budget](#memory-budgets-and-dfa-caching), the NFA
can search alone. If even the program cannot fit, methods requiring that
search throw `IllegalStateException`. Supplying found atom IDs still works.

| Collection | Canonicalization of atoms and text |
| --- | --- |
| `FilteredRe2` | RE2 simple folding in UTF-8, ASCII lowercasing in Latin-1. One encoding per collection. Only this API exposes the encoding and static canonicalization helpers. |
| `FilteredJavaRegexp` | Java's `toLowerCase(toUpperCase(codePoint))` |
| `FilteredRustRegexp` | RE2 simple folding of UTF-8 text for both string and byte patterns |
| `FilteredTrinoRegexp` | Full folds where present, simple folds elsewhere |

For RE2, Java and Rust, the parse represents case alternatives as class
members or a folded ASCII pair. Mapping each code point consistently
and folding ASCII pairs suffices. Using the language's classes can merge
atoms. Java `(?iu)fix` gives just `fix` even for dotted and dotless i,
where RE2 folding would give `fix`, `fİx` and `fıx`.

Classes of more than ten members give no constraint. Rust Unicode `\d` and
`\s` exceed that limit. In uap-core's `(Python/3\.\d{1,3} aiohttp)/…` both
Rust and RE2 require ` aiohttp`. Rust requires `python/3.` where RE2 can
require one of `python/3.0` through `python/3.9`.

**Trino.** `(?i)strasse` matches `straße` and `(?i)ß` matches `SS`.
Simple folding could miss the former. Full folding works code point by
code point, preserves concatenation, agrees across a simple case class
and is idempotent. Thus matching spellings have the same fold. Even
case-sensitive `straße` gives `strasse` because the text folds too.
Folding can expand text or shorten an atom. Apply the minimum to folded
bytes. The three-byte default drops `fi` from `(?i)ﬁ` even though it
matches `FI`. Discarding all potential multi-character folds would also lose
useful atoms containing `ss`, `fi` or `st`.

**Rust bytes.** `(?-u:\xC3\x89)xyz` gives only `xyz`. The raw bytes
can spell `É`, which folds to `é`. A lone malformed `\x89` survives
unchanged. Interpreting each byte as Latin-1 could require an absent
atom. Split raw literals at every byte above `0x7F` and require the
ASCII runs independently. ASCII always decodes as itself before folding.
A raw class containing any high byte imposes no constraint.

Unicode-mode characters in byte patterns still give their canonical atoms
because decoding resumes at each non-continuation byte. When the parser
stores such a character as bytes inside a raw literal, its high bytes
give no atom. One collection can therefore hold both modes. The builder
checks that every atom under a UTF-8 rule is valid UTF-8.

### Many-Match States Hold Their Own Matches

A frontier is the set of instructions live after a step. Without empty-width
assertions each state holds its own frontier's sorted MATCH IDs. Report
those IDs on entry, including empty members at the start.
`matchingPatternIds` needs no end-of-text step. This adapts Aho and
Corasick's state outputs to RE2's lazy DFA. Each frontier determines
one state, bounding a literal set by its trie. Pairing frontiers with
previous outputs can force resets at the default budget on synthetic
texts built from fragments of the uap-core user-agent atoms.

An assertion such as `a$` needs the following byte or end of text. If any
member retains an assertion, use RE2's `RunStateOnByte` and
`WorkqToCachedState` rule throughout. Key each state by the frontier and
the IDs that matched before the entering byte. Report those on entry
and take the final end-of-text step. `FULL` adds `\z` to each member, so every
`FULL` set uses this rule.

A tagged alternation program picks a branch with a many-match search over the
match span. It likewise reads the lowest matching branch ID at the span end
without assertions and after the following byte or end of text with them,
including word boundaries. IDs agree either way. State counts, memory and
reset points can differ.

### Many-Match Byte Scan Runs Out Of Line

`Dfa.searchManyIds` calls `scanManyBytes`, whose loop is unrolled four bytes
per step. `TestHotMethodSize` keeps it above C2's `FreqInlineSize` and caps
its size. Inlining let unrelated branches and calls spill the state on
every byte on x86, especially with dense matches. In 2.2 development on
r8i, cycles per byte on match-dense text were 0.67 of the inline loop's.

Buffer up to 64 matching state offsets, skipping repeats of the last recorded
state. Stop before an exceptional transition or, when the buffer is full,
before a match that needs a new slot. Drain against the same tables before
handling the stopping byte, so a cache reset cannot invalidate buffered
offsets.

### Set Matches In One Array

`Re2Set.matchingPatternIds` uses one working array for matches and
allocates none for them on a miss. The
[scan](#many-match-byte-scan-runs-out-of-line) uses a count and 64 state
slots at the front. A bitset follows, one int per 32 members rounded up.
The NFA-only atom search leaves the scan slots unused. A nonempty public
result gets a separate array. Reading the bitset emits ascending IDs, but
`Re2Set` leaves the order unspecified.

Allocate on the first recorded match, including at the start or end of
text. Until then the scan treats the missing buffer as full and leaves
the first matching step to the caller. Restarting the search after a cache
miss clears the bits and reuses the array. Concurrent searches share the DFA
and own their scratch.

- RE2's per-call sparse set would zero two member-sized arrays in Java.
- Allocating the buffer separately at the first match contributed to slower
  searches for uap-core OS atoms on user-agent text on Graviton in 2.2
  compared with 2.1. Searches on crawler text, where few texts match, ran
  faster.
- A smaller initial buffer saved no allocation cost on Graviton.
- Putting the buffer at the sparse array's tail spilled the state on x86.

In 2.3 development on Graviton the OS atom set took 0.51 to 0.64 times
2.1's cycles per text. On Xeon benchmark rows for smaller sets included a
slight slowdown.

## Matcher cursors and capture engines

### Bounded Candidate-Start Cursor

For dense matches such as Date Rebar, a reusable group-zero matcher can
find both boundaries in one pass. Scan for start bytes or start-literal
filter hits, then run the first-match DFA anchored at each candidate.
This combines PCRE's start-bit scan with the bounded searches of Rust's
regex-automata. It avoids the reverse search for the start.

Require a non-nullable first-match program without anchors, a required prefix,
a scan plan or a class counter that answers the search. Unless the
leading-assertion route below applies, it must have variable length, no
empty-width instructions and a productive start-byte accelerator. A folded run
starting every match takes precedence over a byte scan but yields to a
start-literal filter.

Both cursors yield to an eligible inner or window literal search unless its
first qualifying candidate is near the start. For an inner literal, that means
within the first 64 bytes. The cursors yield only when the window reaches the
search's [minimum](#minimum-inner-literal-search-window), except that a gated
one-byte search takes any window.

**Leading assertions.** An assertion consumes no bytes, so a literal right
after it can still start every match, as the Rust regex crate's prefilter
exploits. A case-sensitive literal of 2 to 64 bytes that every path consumes
first after a leading assertion supplies starts even for fixed-length matches.
Reserve the literal and its search from forward DFA memory only if the DFA can
still initialize.

- If the DFA handles the assertions, scan for the literal or for a
  [rarer folded run](#folded-run-behind-a-start-literal) and check each
  possible start that holds the literal. Use the preceding byte to judge
  line and word assertions. Skip the productivity test and leave windows
  shorter than 64 bytes to other routes.
- Otherwise, as for Java multiline `^` outside `UNIX_LINES` or Trino's
  final-line `$`, the group-zero NFA skips to the literal when no thread is
  live.

**Bounds.** Each reset allows three work units per region byte and each
candidate at most 128 transitions. Scan a matching self-loop in bulk,
charging one unit and transition per byte. Use the DFA reader and exclusive
mutation protocol. Recover the state offset even on cached object hits
before the end-of-text transition.

Disable the cursor until reset on an unproductive scan, an unsupported shape,
exhausted work or transitions, or failed cache mutation. Also disable it until
reset if a live traversal reaches the end after at least 16 bytes without a
match. Later candidates would reread the same bytes. The matcher can still use
its forward and reverse searches.

**Malformed text.** A word assertion can make the DFA quit on a malformed
character it predicted from a lead byte or just beyond a forward range.
For a bounded match and a direct literal scan, the ordinary loop cannot report
which candidate quit. On the first quit after reset, refund the work and
repeat the search in a loop that reports the candidate. Keep that loop until
reset. Earlier candidates have failed, so run OnePass, BitState or the NFA
there, anchored, up to the maximum match length with the whole region as
context. Charge that window to the work budget. If the budget cannot cover it,
disable the cursor until reset. On a miss resume one byte past the candidate.
A settled quit adds nothing to the matcher's [quit
streak](#reusable-group-zero-forward-cursor).

Word checks while settling a quit can also read one code point on each side.
Java `\b` can walk back to the base of a run of nonspacing marks, but only at
its last mark. The maximum match length bounds how many overlapping attempts
to settle quits can reach that end, keeping work linear. Unbounded matches
such as `\bfoo\w*` and folded-run scans use the quit streak instead. Settling
folded-run hits is unmeasured.

**Costs.** Bulk scanning helps RE2 and Rust on cloud-flare original ReDoS and
rsc no-exponential. On r8i it slows RE2 sherlock name-alt4 and its
case-insensitive form, especially against the latter's fast runs. The
case-insensitive row runs at two speeds there. Both are flat on r9g and
neither comparison with other engines reverses. On x86 the check loop's DFA
row and position spill to the stack every step.
[Removing the divide](#dfa-row-index-without-a-divide), testing row
identity, peeking a byte, moving the exit out of line or combining the
last two left the spill.

Without DFA word checks beside non-ASCII bytes or local handling of quits, one
`É` before an early hit in 899 KB of English forced the rest of the find onto
the NFA. In 2.1 development on Graviton and Intel, counting `\bgot(?i)syou` in
Rust, Java and Trino took 364 to 628 times as long as on the ASCII twin.

### Reusable Group-Zero Forward Cursor

After the [candidate cursor](#bounded-candidate-start-cursor) declines,
a reusable matcher can retain the first-match DFA lazily and reuse the
count traversal for one end per `find()`. This saves repeated setup.
Check for an empty match at the start first. The same literal searches
can take precedence over both cursors.

Recover the start without a reverse search when possible.

- An end zero bytes past the search start means the match starts where the
  search began. So does any match of a nullable program without empty-width
  assertions.
- Subtract a fixed match length from the end, as in .NET.
- For one character such as `\pL`, step back to its valid UTF-8 lead byte.
  Share the UTF-8 helper and its ASCII shortcut. Keep the start checks in
  one flat chain.

Otherwise use the reverse DFA, including for an invalid ending.

Exclude longest match, required prefixes, anchors, assertions the DFA cannot
run, scan plans, class counters that answer the search and word-run plans. Use
the ordinary DFA reader and exclusive mutation rules and fall back on
allocation or search failure. A quit beside malformed text counts once across
both cursors. Skip further forward DFA attempts on that find. A completed
search clears the streak. After four quits skip cursors that can quit on
non-ASCII bytes until reset. A count that skips the forward DFA skips both
too.

For [tagged alternations](#bounded-direct-bitstate-capture) the tagged
program picks the winning capture over the cursor's span with the same
region context. If it declines, search normally from that match start.

Stepping back one character speeds up dense letter rows. A separate step-back
loop slowed sparse Java `\p{Lu}` on r8i `letters-upper` in both native and
safe modes. In 2.0 development on r8i, the shared helper and flat chain of
start checks took 0.86x the separate loop's time there, removing the loss. The
row stayed flat on r9g.

### Match Start Set for Dense All-Match Searches

On dense matches such as the `03-date` tokenizer, two DFA setups per match can
cost more than scanning the text. Following resharp 0.8.0's `find_all_dfa`,
collect all remaining starts in one reverse pass. Each subsequent
forward-cursor find takes the first marked start at or after its position and
runs an anchored first-match search for the end. On `03-date` this reduces
forward DFA steps per find. Resharp's longest end would give `aa` for `a|aa`
on `aa` instead of `a`.

Only library loops on a group-zero matcher can switch. These include count and
`forEachMatch` in all four regex languages and Trino extract-all, split and
both replacements. Counts answered by the pattern's own count route, span
matchers, Trino position, RE2's one-shot `replaceAll` loop and single searches
never switch. A caller's own `find()` loop never switches because it must see
edits between calls, as in the JDK. `forEachMatch` owns its loop and requires
stable input, like Rust's `find_iter`. Callers still handle empty-match
advancement, Rust's skipped empties and retries after failure. The candidate
cursor still runs first.

Decide once, after 64 successful forward-cursor finds. From the first search
position through the last match end, allow at most 64 bytes per find on
average and require at least 4 KiB left. The following requirements also
apply.

- The cursor needs reverse recovery and the reverse program has an
  unanchored start. Exclude fixed lengths, single characters, unconditional
  empty matches, end anchors and inner, window, prefix or transparent
  start literal searches.
- The forward start scan's estimated density on English is at least one in
  eight, or there is no such scan. Stay on individual finds if the DFA's
  density sample would enable its byte scan in any 64 KiB piece of the
  remainder. A dense head can hide a sparse tail.

Run the unanchored reverse many-match DFA from the region end to the
last match end with the preceding context byte, never reading beyond the
region. Longest match would discard lower-priority starts. Without
assertions the [entering step marks the start](#many-match-states-hold-their-own-matches)
and no end step is needed. With assertions the leaving step marks it.
Abandon the pass on a text-dependent step such as Rust Unicode `\b`
beside non-ASCII text. Decoding at nearly every byte can cost more than
individual finds. Any failed reservation, incomplete pass or failed
anchored search leaves the operation on individual searches.

**Memory.** Store one bit per position including the end. The array,
including its header, must fit in 1 MiB, covering just under 8 MiB of
text. Reserve the set object and array first, under the reverse
longest-match DFA's cache lock, within half its free memory. Release on
failure, fallback, reset, region end or operation exit. A `finally`
covers early consumer stops, null callback results and exceptions.

A new many-match DFA borrows half the remaining free memory under that lock.
The reverse longest-match DFA unpublishes it and recalls the loan before
refusing a state or decoded word entry or surrendering its pointer table.
Active passes may finish. As with replaced native tables, count the retired
loan until collection and lend nothing more until then. This bounds
memory by the reverse share plus one retired loan. A later switch can
rebuild the DFA unless the loan could not initialize it or a pass filled
its cache. A full cache triggers immediate recall.

### Bounded Direct BitState Capture

For an unanchored leftmost-first search with subgroups, a reusable matcher can
run BitState once instead of finding the span with two DFAs and then
extracting captures. Require a non-OnePass program and a window of at least 4
KiB within its unanchored BitState limit. When this skips a single-literal
inner search on the partial program, first scan the window for that literal
and report no match if it is absent. Other windows and one-shot caller buffers
keep the ordinary engine order.

With `L` lists, each position needs `L` visited bits, including the end.

- Unanchored searches keep RE2's 256 Kibit (32 KiB) bitmap, including
  fallback when the DFA cannot find the span. The limit is
  `256 Kibit / L − 1` bytes, capped at the anchored limit. Only 63 lists
  or fewer can reach 4 KiB. Clearing the remaining window for every
  find, count or replacement match can cost quadratic work.
- Anchored searches use a 256 KiB (2 Mibit) bitmap, with a text limit of `2
  Mibit / L − 1` bytes. The capture pass clears just the known span and an
  explicit anchor can cover the bounded input. The larger bitmap keeps longer
  server inputs off the NFA.

RE2 gives list heads, and so BitState, only to programs of at most 512
instructions (`prog.cc:644-652`) to keep its two-byte heads within 1 KiB.
Regulator assigns list IDs up to 32,767 lists. As in the Rust crate's bounded
backtracker, the bitmap and stack bound the span, letting large programs such
as a Unicode letter class with a dozen captures use BitState for short
matches.

**Stack.** The bitmap alone would allow 419,429 bytes for `(?:(a)|a)*` and a
67 MB stack. Since each list runs at most once per position, a search over `n`
bytes holds at most `1 + (n + 1) × J` jobs. Count one job in `J` per hinted
`BYTE_RANGE`, per nonfinal `CAPTURE`, `EMPTY_WIDTH` or `NOP`, and per
`CAPTURE` undo. Track slots only through the highest surviving capture, as in
the NFA.

Lower the anchored limit until the bitmap, slots, objects and stack fit
the forward share used to plan the capture NFA. Model doubling from the
program size clamped to 16–64 jobs. Include each array, jobs for the
last capacity and one extra initial array for a retained stack during a
copy. A fresh stack starts at 16 jobs or, if the maximum fits the first
modeled array, at that maximum with a floor of 16. It doubles, jumping
to the maximum near the end. Longer texts skip BitState.

Keep one object per job. In 2.3 development on Graviton, packing three
ints per job made one-shot captures up to 1.73x slower, including extract,
extractAll and replace without a scan plan. Java `URL_4096` boundaries
also slowed on Graviton, and Intel lost on one-shot captures. A possible
cause on aarch64 is failed forwarding from paired stores at a 12-byte
stride. Separate arrays, four-int strides, top-job fields and reordered
loads all lost to objects.

**Tagged alternations.** A first-match, non-OnePass alternation without a
required prefix can tag each branch if each is one capture in order, with no
nested capture or line or text anchor. This includes programs within RE2's
512-instruction limit for BitState. On rebar's
`unicode/overlapping-words/ascii`, tagged captures beat BitState on r9g and
r8i. Charge the program to the forward remainder and its many-match cache to a
third of the DFA memory left. Omit it if either cannot fit or initialize. On
exhaustion reset and retry the byte once. A declined pick leaves captures to
BitState or the other engines. See the [forward
cursor](#reusable-group-zero-forward-cursor).

### Extended OnePass Captures

Keep RE2's 32-bit action and small loop for group zero plus up to four
explicit groups. The Rust regex crate extended OnePass to 16 groups
using slot masks. Regulator supports 32 including group zero.

If the highest surviving capture slot is 10 through 63, charge parallel
64-bit match and transition masks to OnePass. A separate loop visits
only set bits. This keeps deterministic captures on OnePass without
slowing small requests with the extended loop. Larger requests without
masks or beyond 32 groups use the ordinary BitState or NFA fallback.

### OnePass Next-State Offsets

As in the Rust regex crate's DFAs, precompute row offsets. Pack RE2's
action in the low half of a 64-bit step and the next row offset in the
high half. Each byte needs a load, shift and add, avoiding a multiply
on the dependency chain.

Test eligibility with four-byte actions as in RE2, including any parallel
masks in the estimate. The tables must fit a quarter of DFA memory and the
node bound must be below 65,000. Charge eight bytes per action, at most
doubling that estimate. The wider steps alone never disqualify a program or
fail compilation. The DFA keeps at least half the DFA budget.

### Text-Dependent Assertions In OnePass

Following the Rust regex crate's OnePass engine, evaluate Rust CRLF and word
assertions against the text. Also support Java and Trino word boundaries and
final-terminator assertions (Java `$` and `\Z`, Trino `$`). Use the same
predicates and context as BitState and the NFA. A single path preserves Java
priority. Trino multiline `^` excludes OnePass. So do Java multiline `^` and
`$` outside `UNIX_LINES`. With `UNIX_LINES`, Java multiline `^` still excludes
OnePass unless every successful path after it consumes a byte, as in
`(?dm)^(a)`. Trino multiline `$` and Java's under `UNIX_LINES` use the
ordinary line-end bit.

RE2 leaves six assertion bits beside priority, captures and the next
node. Mark a text-dependent check with one of the six and read its full
`EmptyOp` mask from parallel match and transition arrays. A match stores
its own node index in the next-node field to locate the mask. Compare
full masks when building the table. Conflicting assertions rule out
OnePass. Programs without these checks use only the six bits. Under the
[character-boundary rule](#empty-assertions-on-character-boundaries), the
unused bit above the capture bits, or the Trino line-end bit of a full mask,
marks a check that needs the rule.

Charge the masks to OnePass. Tables needing final-terminator assertions [yield
to the forward DFAs](#memory-budgets-and-dfa-caching) and other plans and
routes so they cannot displace them under `maxMemory`. They precede
[short-window required bytes](#short-window-required-bytes-reject). If the
tables no longer fit, use BitState or the NFA. Other OnePass tables keep their
ordinary charge.

Keep final-terminator assertions in the program. Stripping them like RE2's `$`
would force an exact end. When a start-anchored OnePass program searches the
whole input for subgroups and every match ends with such an assertion, check
the input end. If it lacks an accepted final terminator, run a full match to
avoid tracking earlier matches. If it ends in one, run a first match because a
lazy repetition can stop before the terminator.

## Scan plans and generated classes

### RE2 Scan Plans

RE2, Java, Rust and Trino regex share the [bounded scan
plan](#trino-specialized-byte-scans). They use the same analysis, skip
proofs, candidate scans, routing and memory charge. Plans are on by
default. [Generating bytecode](#generated-re2-scan-kernels) is optional.
The plan must give the ordinary engine's answer even on malformed UTF-8.
It reports leftmost-first matches, so longest-match programs keep the
ordinary engine. RE2 Latin-1 also stays off plans. The `Re2.compileParsed`
overloads without `Options` disable planning. RE2's non-multiline `$`
requires the input end.

**Character reads.** Runs that admit non-ASCII characters, including
their minimum and bounded counts, and delimited captures follow RE2's
compiled byte ranges. ASCII input keeps its byte and vector scans.

- A set containing every non-ASCII character accepts leads `C2–DF`,
  `E0–EF` and `F0–F4` with one, two and three continuation bytes
  respectively. This admits overlong three- and four-byte forms,
  encoded surrogates and values above U+10FFFF. Reject bare continuation
  bytes, `C0`, `C1`, `F5–FF` and broken or truncated sequences.
- A set containing only some non-ASCII characters accepts just its
  members' exact encodings, including an encoded surrogate if present.
  Build the trie from the compiler's range split. Merge identical nodes
  as in RE2's rune cache, Daciuk et al. and the Rust regex crate.
  A lead byte gets a full entry if the set holds every character starting
  with it. For `ED`, the set may include all encoded surrogates or none.
  The entry gives the allowed second-byte range. Check only continuation
  bits thereafter. Other leads walk the trie. Derive width from the lead
  byte so the next read need not wait for the table.

An unanchored plan can start with one character of the second kind, as in
`[éè]([a-z]+)=`. Scan for ASCII members and possible lead bytes, never
continuation bytes, then verify the encoding. An unbounded run such as
`([^/\x{85}]+)/` can also lead. It excludes just the following delimiter among
ASCII bytes but can stop at a nonmember such as U+0085. Other variable leading
runs such as Rust's `(\d+)zz` stay on the ordinary engine. See the [skip
proofs](docs/benchmarks/SCAN_PLAN.md#re2-patterns).

**Run scans.** Broadcast up to four ASCII members or excluded bytes
before the loop. C2 does not hoist those broadcasts on aarch64 or x86.
Scan short tails by byte. To stop on non-ASCII or an excluded byte, XOR with
each exclusion and take the unsigned minimum. One signed comparison below 1
detects a zero or negative result. With no exclusions, test below zero. This
saves a comparison per exclusion and the ORs.

For a run admitting all non-ASCII characters and excluding at most one ASCII
byte, keep the stop byte in a field. This avoids needle-array and ASCII
membership loads and keeps the generated scan small enough to inline. With
vectors, a last-block check can resolve a non-ASCII stop. If that check cannot
resolve it and at least 16 bytes remain, use the out-of-line [validating run
skip](docs/reference/OPTIMIZATION_CATALOG.md#validating-run-skip) adapted from
Keiser and Lemire, simdjson and simdutf. Walk by character to the exact stop.
This avoids restarting at every non-ASCII stretch on mixed-script
`(?s)^([^/]+)/.*$`. Without vectors, read ASCII by byte and non-ASCII by
character.

**Java.** Match the JDK on valid UTF-8. Outside full matches, `$` and
`\Z` also accept the position before a final LF under `UNIX_LINES`.
By default they accept one final LF, CR, CR LF, U+0085, U+2028 or U+2029,
never the middle of CR LF. Compare exact bytes to preserve the ordinary
engine's strict terminator check on malformed input. A matcher region
starting on the LF of CR LF uses the NFA with the preceding CR when a
Java end assertion needs that context and there is no required prefix.

For `^x([^\n]+)$` on `xab\r\n` the JDK gives back the CR. A plan cannot.
A variable run with a possibly empty path to the default Java end must
exclude every terminator or admit them all and be unbounded. Thus
`^x(\S+)$` and `(?s)^x(.{1,3})$` also decline. Default dot excludes
all five characters. It and Unicode folds such as `(?iu)k` can use the
trie. Without `UNICODE_CASE`, `(?i)s` and `(?i)k` are ASCII-folded
literals and decline. Multiline anchors, word boundaries and reluctant
runs keep the ordinary engine.

**Rust.** Follow the pinned crate on valid UTF-8 and on all byte-mode inputs.
Outside multiline mode `$` is strict. Dot and `(?i)` follow RE2. Unicode `\w`
and folds such as `(?i)k` can use the trie. In `(?i)key=([^;]+);`, `k` is a
set, but the ASCII-folded literals `e` and `y` rule out a plan. Exclude
multiline anchors including CRLF mode, all word assertions including start,
end and half boundaries, and reluctant runs.

Byte mode can use plans. They cannot match empty, so byte advancement after
empty matches is irrelevant. Reject byte literals and classes marked Latin-1
and the any-byte dot, leaving only constructs that read as in UTF-8 mode. As
with the crate's `Input::range`, ranges and matcher regions keep the whole
input as assertion context. Use the direct start-anchored matcher shortcut
only on the whole input. A partial region takes the Rust search, which can use
the plan only for a region ending at the input end. A start anchor still
requires the input start.

**Costs against the ordinary engine.** On r9g and r8i the Java and Rust
matching benchmarks without dotAll each run faster with plans by geometric
mean. The aim is no slowdown on any row that selects a plan. The following
losses qualify that rule.

- On r8i, RE2 ClickBench `OPTIONAL_FALLBACK` `contains` without dotAll
  retries `www.` and loses to the DFA, which never retries. With dotAll it
  is within noise. Changing the retry would affect Trino too.
- Without dotAll, Java `\z` and RE2 lose on r9g `MIXED` `contains` and `count`
  and r8i `UNANCHORED_END` `count`. The Java rows gain on the other host. The
  Java r8i loss was within noise on an identical rebuild.
- r8i Rust `OPTIONAL_RETRY` `contains` without dotAll loses more in one build
  than its identical twin. The larger loss exceeds r8i's A/A spread over rows
  with one mode but stays within the spread over all rows. Java also loses
  slightly there. Rust gains on r9g.
- On r8i with dotAll, Java `OPTIONAL_RETRY` and `OPTIONALS` `contains` with
  `javaDollar=true` lose to the corresponding `\z` plans because the DFA
  cannot check the Java end. Both still beat the ordinary engine. The Java-end
  benchmarks cover at most a final LF, so the other terminators are not timed.

**Costs of the run reader.** Compiling partial non-ASCII sets costs more than
ordinary compilation. The lead-byte width helps Rust `\d(\d*)zz` on two-byte
Arabic-Indic digits.

- In 2.0 development on r8i, deriving width from the lead byte took 1.31 to
  1.37 times the time with full entries alone for Java
  `UNANCHORED_TAIL_4096_NON_ASCII` `boundaries`, `count`, `extract` and
  `extractAll`. Rust `PERL_UNANCHORED` `boundaries` with Unicode `\d` also
  slowed. Both still beat the ordinary engine.
- With full entries and lead-byte width, Java `URL_NON_ASCII` `count` with
  `javaLineTerminators=true` on r8i is within noise, with two fork modes.

**Rejected run readers.**

- On Rust's Arabic-Indic digit run, walking every lead or just adding full entries
  lost to the ordinary engine at 64 bytes, 1 KiB and 4 KiB on r9g and r8i.
- Walking every lead lost on Java `URL_NON_ASCII` `contains` and `count` with
  `javaLineTerminators=true` on r9g and r8i.
- Measured only with the trie walk, r8i Java `OPTIONALS` `count` with
  `javaLineTerminators=true` lost slightly, as did RE2 `DEEP_REJECTIONS`
  `extractAll`, whose first pattern was then wholly case-insensitive. Both
  were within measurement error.
- A reader for almost universal sets still lost to the ordinary engine on
  `URL_NON_ASCII` `contains` and `count` on r9g and r8i, and slowed r9g
  Java `LONG_HOST_NON_ASCII` `extract` and `extractAll` against the trie
  walk.
- Merging `RE2_RUN` and `RE2_SET_RUN` slowed r9g Java `URL_MALFORMED`
  `contains`. The apparent cost of separate arms on r9g Java
  `URL_NON_ASCII` `extract` without `javaLineTerminators` disappeared
  across C2 register-allocation modes.

**Costs of vector setup.**

- Scalar tails hurt RE2 `URL_MALFORMED` `contains` on Graviton when malformed
  sequences stop runs every few bytes. The interpreted loss with hoisted
  broadcasts is within noise on r9g. Generated code still loses there. The
  small scan for runs excluding at most one ASCII byte lacks a direct
  vector-tail comparison.
- Hoisting slowed r8i ClickBench `HTTP` with dotAll, still ahead of the
  ordinary engine. C2 loop layout explains only part of the cost.
- Short runs can pay for unused broadcasts. r9g Trino `ANCHORED_PREFIX`
  slowed with generation off and on. Skipping broadcasts below 16 bytes
  traded losses. r8i interpreted Trino `RETRY_256`, `RETRY_128` and
  `OPTIONAL_MIXED` slowed in some measurements and were flat in others.

### Generated RE2 Scan Kernels

`Re2`, `JavaRegexp` and `RustRegexp` opt into [the shared
generator](#generated-trino-scan-kernels) with `Options.setGenerateBytecode`,
off by default. Every plan qualifies, including Rust byte mode and plans
whose count bypasses the plan. Plans never get a single-byte table or
match empty. The generator checks nullability too, since count resumes
at the previous end and generated Rust `find` skips the empty-match rule.

The generated pattern itself owns the entries. This follows Kawa,
Jitrex and .NET's per-pattern subclasses and Trino's constant bindings.
Each sealed language class permits package-private
[shapes](#boolean-partial-match-specializations).
Only its non-sealed `CompiledScanRe2`, `CompiledScanJavaRegexp` or
`CompiledScanRustRegexp` extends its sealed scan-plan shape. The hidden
class extends that package-private subclass without adding fields,
keeping the shape's 120-byte layout on the measured JVM. Callers cannot
subclass the pattern. They can bind its public method directly and
check `usesGeneratedBytecode()`. No public generated handles are needed.

Emit an attempt and, for unanchored plans, search methods. Override full-Slice
`find`, `count`, `matches` and `lookingAt` only where they reach the plan. Fix
each route at generation, including the search before an ordinary-engine
handoff and single-attempt versus looping counts. Operations answered without
the plan, such as those using a retained literal kernel, keep the scan-plan
shape's entries. Other plan calls use `matchInternal` with a fixed anchored or
unanchored path. The direct start-anchored matcher shortcut uses
`findWithStartAnchoredScanPlan`.

Short boolean calls stay generated even when the interpreter would
switch to the DFA. Use the full plan because an unused save costs one
null check. Copy the run, delimiter, vector and member readers, including
full lead entries and lead-byte width. Generate Java's end check. The
same eligibility proofs and malformed-input rules apply.

**Costs.** Generation aims to beat interpretation. A field-held
executor shares profiles across patterns. In 2.0 development on r9g,
per-pattern classes took 0.81 times that design's
time on short `BenchmarkPatternDispatch` rows after training the other
13 patterns, the geometric mean of `find`, `count` and `matches` over
three scan-plan targets in RE2, Java and Rust.

- Generation adds compilation cost in all three languages, including
  Java end checks. r8i RE2 `UNANCHORED_TAIL_4096` was especially costly.
- Against interpretation, r9g RE2 `UNANCHORED_TAIL_4096_NON_ASCII` `replace`
  lost in both replicas within error. r8i gained. On r8i the apparent RE2
  `LONG_HOST` loss was unconfirmed both with and without dotAll. r8i Java and
  Rust `LONG_HOST` were within noise, including Java end checks.
- Walking the trie for every lead lost to the ordinary engine on r8i
  generated Java `URL_NON_ASCII` `contains` and `count` with
  `javaLineTerminators=true`. Full entries and lead-byte width avoid it.
- r8i generated Rust `PERL_UNANCHORED` `contains` and `count` with
  Unicode `\d` lose to full entries alone but beat the ordinary engine.

### Trino Specialized Byte Scans

Trino uses the same [scan plans](#re2-scan-plans) as RE2, Java and Rust.
Follow Joni on valid UTF-8 subject to the [documented
differences](#trino-compatibility-adapter). Match the ordinary engine on
malformed input. Joni can consume a lone malformed byte as a character. Doing
so here would require byte-level changes across every route. There is no
public opt-in for that behavior. Keep the semantic program as fallback.
Interpret plans unless [generation](#generated-trino-scan-kernels) is
requested and succeeds.

**Admission.** Adapt ClickHouse's optional forks, limits and disjoint
continuation proof. As with .NET's atomic loops and PCRE2's automatic
possessification, a variable run must never need to give a character
back. Check its member bytes against every possible next first byte,
including both arms of each optional. Exact counts need no such proof.
Finite run bounds count characters. Use RE2's expansion for finite
repeats of fixed literal sequences.

Allow nested captures and optional bodies. Reject nullable patterns,
repeated captures, unbounded literal sequences, nested repeats and other
repeated multi-operation bodies. A capture-free plan needs a run or
variable literal repeat. Compact simple runs and delimited captures
only in start-anchored plans with at most three captures and no forks.
Keep explicit saves in richer plans.

A plan starts at the logical input start or searches unanchored.
Unanchored plans need a capture and a variable run. Past initial capture
saves, start with one of the following.

- A literal. For two or more bytes, verify the whole literal at each
  probe-byte candidate.
- One character of an ASCII set or a set containing some but not all
  non-ASCII characters.
- An unbounded run that admits some or all non-ASCII characters and every
  ASCII byte except the one-byte case-sensitive literal that follows it.
  Examples include `([^/]+)/`, `([^:]+):([0-9]+)` and `([^,]{2,}),`. A pattern
  with a final-LF end assertion cannot use this lead. A malformed sequence or
  a nonmember of a partial set can stop the run before the delimiter.

Optional leads and other leading runs, plain or folded, stay on the
ordinary engine. Retrying inside `(\d+)zz`, `([0-9]+)a`, `(\w+)@(\w+)`
or `([a-z]+)-([0-9]+)` can rescan the same run. Each search strategy
considered for this family slowed some workloads.

**Bounds.** Charge the retained plan, literals, boolean copy and shared
member tables to forward DFA memory, counting each table once. Omit a
plan that does not fit. All four languages can build a partial non-ASCII
set's trie in place. UTF-8 bounds the temporary trie at 17,406 masks
and 277 blocks before node sharing, so it needs no separate reservation.

- Allow 32 operations plus a terminal, 16 capture groups, nesting depth 16
  when emitting operations, explicit run bounds through 1000 and 256 bytes per
  literal, including mandatory repeated copies.
- Optional literals, forks and optional repeat copies share four retry
  checkpoints, giving at most sixteen combinations. Store positions
  in two longs and six-bit operation indices in one int, without allocation.
- For each unanchored search, sum the distances scanned by failed attempts.
  Above 2048 bytes plus four times the distance advanced, continue on the
  ordinary engine at the resume position with unchanged context. This prevents
  quadratic rescans of `x([^z]+)zq` on repeated `xa`. The budget belongs to
  one search, so the plan stays immutable.

When a one-character lead is followed, past any capture saves, by an unbounded
run with minimum zero whose set contains the lead's, a failed attempt can
resume at that run's end. Every intervening candidate fails or reaches the
same end. After the first failure of a run-led search, check once for a
required literal where available. See the [scan-plan
guide](docs/benchmarks/SCAN_PLAN.md) and [bounded plan
origins](docs/reference/OPTIMIZATION_CATALOG.md#bounded-scan-plan).

**Boolean calls.** As in RE2, the Rust crate and .NET, avoid capture work for
existence checks. Resolve a save-free plan at compile time for unanchored
plans and forked start-anchored plans with saves. Use it for full-Slice
boolean `find` and single-attempt anchored count. Unanchored count keeps the
full plan. Omitting saves preserves candidates, run ends, resume positions and
work limits. In an unanchored search the interpreter can skip an initial
one-character run at an ASCII candidate if it writes no group and is not a
boolean tail. At a non-ASCII lead byte the interpreter still executes the run.
Generated attempts always execute the leading operation.

- For an unanchored run-led plan consuming only ASCII, ranged boolean
  `find` can use the ordinary engine directly. Full-Slice boolean `find`
  starts on the plan. Every eight failures, hand off if progress since
  search start averages under 32 bytes per failure and at least 256
  bytes remain. Sparse or early successes avoid DFA setup.
- For start-anchored plans with a fork, interpreted boolean `find` and
  single-attempt count can use the DFA through 48 bytes. Require the ordinary
  general DFA route and no boolean tail, a run whose minimum suffices because
  its continuation accepts every suffix. Without that tail, a short attempt
  can read as far as the DFA and pay extra dispatch at the fork. Non-ASCII
  runs qualify too, because plans agree with the ordinary engine on every
  input. RE2's `OPTIONALS`, `OPTIONAL_RETRY` and forked `OPTIONAL_MIXED` take
  this route. A Trino final-line or Java final-terminator end keeps the plan
  because the DFA cannot check it. Calls reporting positions keep the plan
  too.

These handoffs preserve the match sequence for find, count, boundaries,
extract, position, extract-all, replacements and split on every input.

**Folding.** Keep ASCII folds in runs when the cycles stay in ASCII
and need no multi-character fold. An explicit pair such as `[Kk]` in
a run means just those two letters even when the full cycle leaves
ASCII, as for `k` and `s`. This holds across languages and for Java
without `UNICODE_CASE`. See [pinned folding](#pinned-unicode-case-folding).
An ASCII-folded literal such as `(?i)abc` rules out the plan. So does a
standalone pair such as `[Kk]` that parses as an ASCII-folded literal.
Separate folded executors would add code for shapes absent from the benchmark
report.

**Costs.** Plans add bounded compilation work and retained state, a
cost for short-lived patterns. The trade depends on warm public operations
improving across targets without slowing protected routes.

- Without the save-free plan, short key-value `contains` such as
  `([A-Za-z_][A-Za-z0-9_]*)=([^ ]+)` on `status=200` lost to the ordinary
  engine on r9g and r8i but beat Joni.
- In 2.1 development on r8i, `BenchmarkLanguageComparison` `keyValue`
  `reusedContains` with the initial one-character run skipped at an ASCII
  candidate took 0.634 times its earlier time. r8i `quotedField` `reusedCount`
  slowed marginally.
- On the RE2 plan, `OPTIONALS` and `OPTIONAL_RETRY` up to 40 bytes lost
  to the DFA on r9g, r8g and r8i without short-call routing.
  `OPTIONAL_MIXED` lost on r8i, was mixed on r8g and gained on r9g. At
  64 bytes `RETRY_64` gained on Graviton and broke even on r8i. No
  `BenchmarkTrinoScanPlan` pattern qualifies for the short route.
- r8i `BenchmarkTrinoScanProfiles` `contains` lost without the save-free plan.
  `GROUPED` still lost against no plan in that comparison.
- Declining folded literals gives up the r9g gains folded plans showed on
  `BenchmarkTrinoScanPlan`. With those plans, `FOLDED_OPTIONAL` boolean
  matching and `FOLDED_UNANCHORED` compilation lost to the ordinary engine.
  `FOLDED_RUN` keeps its class plan. The cost of foregoing folded executors on
  `FOLDED_ANCHORED`, `FOLDED_OPTIONAL`, `FOLDED_UNANCHORED` and `FOLDED_MIXED`
  is unmeasured.
- The [archive index](docs/benchmarks/trino-scan-plan-archives.json) covers
  other protected controls with unexplained differences. These differences are
  outside the accepted trade-offs and need qualification before broad
  adoption.

**Rejected alternatives.**

- Selecting separate boolean arrays inside the executor hurt URL and
  mixed controls, RE2 `OPTIONAL_MIXED` extraction on Graviton, Trino
  URL extraction on r8g and Trino `OPTIONAL_RETRY` count on r8i.
- Looking up the boolean plan on every call slowed short `contains` on RE2
  `ANCHORED_HOST`, ClickBench `HTTP` and `WWW` and Trino `URL`.
- Routing by optional count and length hurt four-optional
  `OPTIONAL_RETRY` and `RETRY_*`.
- Fusing captured runs in richer plans hurt interleaved mixes on r9g,
  r8g and r8i.
- A captured-run opcode slowed individual and grouped workloads.
- Saving starts before scanning slowed mixed capture and extraction.
- Compacting richer tails and delimiter captures helped dotAll but hurt
  normal-dot mixed boolean calls on Arm.
- Byte opcodes slowed core URL operations despite saving a dependent
  load. Keep enum dispatch.
- Sending every eligible unanchored boolean call to the ordinary engine
  hurt dense inputs with early hits.
- Handing off at the first miss hurt sparse and miss-heavy inputs.
- Handing off near the end hurt short inputs.
- DFA counting hurt dense counts. The required literal already rules
  out many misses.
- Checking a required literal in literal-led plans duplicated their candidate
  scan and hurt sparse URL and header workloads.

### Generated Trino Scan Kernels

`TrinoRegexp.Options.setGenerateBytecode` opts into a hidden class per
pattern. By default the interpreter runs alone. Generate only for a
pattern that would use the base `TrinoRegexp` and whose plan serves
every operation except possibly `contains`. A specialized pattern or a
count that skips the plan disqualifies it. Reject empty matches because
each loop resumes at the previous match end.

Following ClickHouse's regexp JIT, emit straight-line attempts with
constant literals, lengths and branch targets. Pass each run to a copied
scanner for its bounds and members. Emit an unanchored candidate search
with constant limits where needed. Keep the interpreter's retries,
captures, results and handoffs. Keep a retained literal `contains`
kernel, but run short boolean calls on the generated plan because there
is no interpreter dispatch to avoid.
The class also emits its own batch loops for `filterBatch`, `containsBatch`,
`countBatch`, `extractBatch` and `replaceBatch`, each calling the class's
own operation, so a shared caller dispatches once per batch rather than
once per row. The selection, a range of rows or a list of positions,
follows Trino's columnar `SelectedPositions`. The known loss: a pattern
with a specialized shape class gets no generated class, so its batches
run the shared loops in `TrinoRegexp`, whose per-row call sees every
shape class that reaches it.

**Shared generation rules.** These also apply to
[RE2, Java and Rust](#generated-re2-scan-kernels).

- Generate once at compilation. A runtime exception or linkage failure during
  generation or definition silently leaves the pattern interpreted. There is
  no mandatory mode, first-match compilation or interpreter check for
  generation. With the option off, compilation skips generation entirely.
- Define the class in Regulator's package by hidden-class lookup. The class
  can use package-private helpers and become unreachable with the pattern. The
  pattern budget excludes metaspace and the code cache. Callers can limit
  those costs by bounding how many distinct generated patterns they retain.
- Give each routed operation its own public entry with argument checks.
  Bind the public method to a constant pattern for direct calls. A
  field-held interface shared profiles, went megamorphic above two
  patterns and prevented inlining. HotSpot cannot generally fold an
  ordinary object's final fields.
- Keep hot per-pattern state in class-data constants. Reserve base-field
  reads for cold paths such as handoff and for the mutable replacement
  template cache.
- Isolate generated scan helpers from interpreter profiles, following
  Trino's class isolation and Truffle's call-target splitting. Sharing
  run, byte, literal, candidate and UTF-8 helpers let generated neighbors
  enlarge interpreter scanners and prevent inlining. Share trivial
  accessors, result assembly and ordinary-engine handoff.
- Keep public entries within HotSpot's default 325-byte inline limit.
  Call private static attempt and search methods directly even if too
  large to inline. Plan and retry bounds keep attempts below HotSpot's
  default 8,000-byte huge-method limit without a size guard.
  `TestScanKernel` checks maximum-size examples in RE2, Java and Trino. Rust
  shares RE2's emitter.
  See the [code generation
  origins](docs/reference/OPTIMIZATION_CATALOG.md#straight-line-attempt-code).

Trino's generated class extends the package-private, non-sealed
`CompiledScanTrinoRegexp`. A sealed `TrinoRegexpMatcher` uses a
package-private hook for generated search. Neither public class admits
caller subclasses. Interpreted plans must retain their performance
against the ordinary engine even alongside generated patterns.

### Generated Trino LIKE Kernels

`TrinoLikePattern.Options.setGenerateBytecode` is off by default.
Every LIKE strategy is eligible. Its single-value entry, `matches`, checks
the whole input, so even `%`, `%%` and the empty pattern qualify. Giving
each hot pattern its own entry isolates its profile from the shared
strategy switch. The class also emits its own `filterBatch` and
`matchesBatch` row loops, which call its own kernel, so a shared caller
dispatches once per batch rather than once per row. Preserve the
interpreter's result even on malformed UTF-8.

Use the [Trino generation rules](#generated-trino-scan-kernels) for
compile-time generation, silent fallback, hidden classes, hot constants
and inline size. The generated class extends a package-private non-sealed
subclass of sealed `TrinoLikePattern`. Callers can bind `matches` to the
pattern but cannot subclass it. Keep copies of character width, decoding,
candidate comparison and KMP in `TrinoLikeKernelSupport`, separate from
regex scans.

**Plan code.** Follow Spark SQL's shape selection and Trino's length
bounds and anchored ends. Test the prefix and suffix as constants.
Through 16 bytes use at most two possibly overlapping little-endian
loads, as in [short literal comparisons](#short-like-literal-comparisons).
Use one array comparison for longer literals. Empty, exact, prefix and
suffix plans need no other test.

- Contains and ordered literals get one specialized search per literal,
  in order. Scan two words at a time for a single byte. For longer
  literals use the [first-and-last-byte word
  scan](docs/reference/OPTIMIZATION_CATALOG.md#call-free-pair-word-scan)
  with a separate generated verifier. In-line verification kept C2 from
  unrolling the scan because the rare check failed to inline. Count
  comparisons from the original search start for the [Knuth–Morris–Pratt
  handoff](docs/reference/OPTIMIZATION_CATALOG.md#kmp-handoff-for-dense-false-candidates).
  Literal bytes and shifts are constants.
- For gaps, follow PostgreSQL. Search for the first literal, step each
  gap by character with ASCII inline, compare later literals in place
  and retry at the next candidate as the interpreter does.
- An exact run of `_` steps by character, unrolled through four.
- Other wildcards use Baeza-Yates and Gonnet's Shift-And over Trino's
  states. Switch on the code point to select advancing positions.
  Include `_` in every mask and the default, so malformed characters
  advance only `_`. Keep `%` loops live. Fail when no state remains.
  Accept on reaching the final state, or require it at the middle's
  end for exact matches. From 64 positions carry between words.

**Size.** Unlike bounded regex plans, LIKE can have arbitrarily many
positions. Following Spark SQL's huge-method fallback, interpret if any
method exceeds HotSpot's default 8,000-byte limit for JIT compilation.
Before building a class, reject certain overflows using a lower bound from
literal, gap, state-word and distinct-code-point counts. An exact run of `_`
adds loop code whose size does not grow with a state table.

**Word constants and costs.** Both loops of the multi-byte literal search read
the zero-byte test constant from a non-final static field so on aarch64 C2 can
keep it in a register. Only aarch64 also reads the first and last byte
broadcasts from such fields. Other platforms use constants.
See the [register
technique](docs/reference/OPTIMIZATION_CATALOG.md#swar-constants-held-in-registers)
from `klauspost/compress#1230` and `golang/go#81755`.

In 2.0 development on r9g, splitting verification into its own method took
0.799x the time of verifying in line on the normative rows gate. No win over
Trino LIKE reversed. It slowed TPC-H Q13 on r8i and r9g, Russian
`mid-selective` on r8i and Apache `high-none` and `WILDCARD_CHAIN` on r9g. The
last loss on a synthetic single-byte fill persists with fields and remains
unexplained.

- Constant broadcasts lost on r9g `CONTAINS_LATE`, `WILDCARD_CHAIN`,
  `ORDERED_LATE` and `MIXED_LATE` filled with `x` except for one late
  match. Fields reduced those losses, with `MIXED_LATE` still slightly
  behind in-line verification.
- Fields were flat overall on r8i but lost more rows than they won,
  especially GH Archive `"PullRequestEvent"` against both constants and
  in-line verification. The register explanation is inferred. Aarch64
  has 31 registers and cannot encode most broadcasts as immediates.
  On x86-64, with 16 registers, keeping broadcasts live may cost more
  than `movabs`.
