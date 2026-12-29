# Regulator Java API

Regulator provides a separate compiler for each pattern language:

| Compiler | Pattern language | Primary operations |
|---|---|---|
| `Re2` | RE2 syntax | `find`, `lookingAt`, `matches`, `count`, `forEachMatch`, captures, `matcher`, RE2 rewrites |
| `RustRegexp` | Rust `regex` crate (string and byte modes) | `find`, `lookingAt`, `matches`, `count`, `forEachMatch`, captures, `matcher` |
| `JavaRegexp` | Regular subset of Java `Pattern` | `find`, `lookingAt`, `matches`, `count`, `forEachMatch`, captures, `matcher` |
| `TrinoRegexp` | Trino regular-expression language | `contains`, `count`, `forEachMatch`, `position`, `extract`, `extractAll`, `split`, `replace`, `matcher` |
| `TrinoLikePattern` | Trino SQL `LIKE` | `matches` |

For matching many patterns against the same input, use `Re2Set` or a filtered
collection (`FilteredRe2`, `FilteredJavaRegexp`, `FilteredRustRegexp`, or
`FilteredTrinoRegexp`). Reusable stateful iteration uses `RegexpMatcher` (for
`Re2`, `RustRegexp`, and `JavaRegexp`) or `TrinoRegexpMatcher` (for
`TrinoRegexp`); immutable capture snapshots use `MatchResult`.

Choose the compiler for your pattern's language. Compiling successfully in two
languages does not mean a pattern behaves the same way in both; see the
[language overview](../integrations/REGEXP_LANGUAGES.md) for each compiler's
compatibility contract. The four regex compilers share Regulator's bounded
matching engines, while `TrinoLikePattern` uses its own wildcard matcher. Their
compiled plans can also share specialized literal and literal-gap kernels where
the languages agree.

Patterns, inputs, captures, and transformed text use `io.airlift.slice.Slice`;
there are no `String` or `CharSequence` overloads. The
[batch methods](#batch-matching) read a column as its values slice, offsets, and
validity bits. Boolean, count, position, and pattern-ID operations return
primitive values or arrays, and decoding bytes into strings is always explicit. Captures are zero-copy `Slice` views that retain
the input's backing storage. See
[Working with Slice inputs](../GETTING_STARTED.md#working-with-slice-inputs) for
conversion guidance. Regex matching can use an existing `Slice` directly
without converting or copying the input.

Regulator requires Java 25 or newer. Releases are tested on Java 25 and the
current feature release used by Trino, including short-term-support releases.
Unicode properties, case folding, word boundaries, and Java named code points
use Regulator's pinned Unicode 18.0 data on every JVM.

## Compiled patterns

Compile a pattern once and share it across threads:

```java
Re2 pattern = Re2.compile(Slices.utf8Slice("(?<key>[a-z]+)=(?<value>[0-9]+)"));
RustRegexp rustPattern = RustRegexp.compile(Slices.utf8Slice("\\p{Greek}+"));
JavaRegexp javaPattern = JavaRegexp.compile(Slices.utf8Slice("(?i)error:\\s+(\\d+)"));
TrinoRegexp trinoPattern = TrinoRegexp.compile(Slices.utf8Slice("foo|bar"));
```

Compilation copies the pattern bytes and snapshots the mutable `Options` object.
Compiled patterns are immutable, thread-safe, and do not need to be closed.
Lazily built DFA caches belong to the compiled pattern and are reclaimed when
the pattern is no longer reachable. Their integer and object transition tables
stay on the Java heap; only an eligible DFA's optional pointer table moves to
native memory when native access is enabled (see
[Runtime flags](../GETTING_STARTED.md#runtime-flags)).

- **Equality and cache keys.** A compiled pattern of any language, `Re2Set`, or
  filtered collection equals another of the same public type compiled from equal
  pattern bytes and equal effective compilation options. Performance settings
  count too, including bytecode generation for regex and LIKE patterns and the
  memory budget and byte frequencies for regex patterns. Compiled instances
  can serve as cache keys.
  `Re2Set` compares patterns in ID order, syntax settings, budget, and
  match mode, and in UTF-8 `setUtf8EmptyMatchBoundaries`. It ignores byte
  frequencies, bytecode generation, longest-match and `setEmptyMatchAfterMatch`
  for equality. Filtered collections compare their
  compiled patterns in ID order, minimum atom length, and atom-search budget.
- **Memory budget.** Each regex compiler defaults to a 24 MiB **memory budget**
  (`Re2.Options.DEFAULT_MAX_MEMORY`), configurable via `setMaxMemory`
  (non-positive values throw `IllegalArgumentException`) and readable via
  `maxMemoryBytes()`. See [Memory usage](MEMORY_USAGE.md#the-memory-budget) for
  what the budget covers, how capture-search workspaces are bounded alongside
  it, and how threads share caches.
- **Counted repetition.** When compiling a regex program, the budget counts
  repetitions as written out. For example, `x{n}` costs `n` copies of `x`.
  Copies in a branch removed because it can never match are not counted, nor
  are copies after the first of a repeated assertion or, in Java, of any body
  that matches only the empty string, which simplification collapses to one
  copy. A long greedy run of one large Unicode class, such as `\pL{150}`,
  `(\pL{150})` or `(\pL){150}`, compiles to a class counter instead and is
  charged the counter.
- **Regex errors.** Invalid syntax, malformed UTF-8 in the pattern (except
  RE2 Latin-1), and unsupported constructs throw `RegexpParseException` with
  `errorCode()` and `byteOffset()` (logical pattern byte offset, or `-1` if
  unavailable). Compilation resource failures throw `RegexpCompileException`.
  Its subclass `RegexpCompileMemoryLimitException` identifies a configured
  memory-budget failure rather than JVM heap exhaustion, and reports a proven
  lower bound via `requiredMaxMemoryBytes()` when one is known (see
  [Limits and defaults](#limits-and-defaults)).

### Compilation options

Every `Options` class is mutable, chainable, and not thread-safe. Call
`Options.defaults()` (or a preset factory where listed) and pass it to
`compile(pattern, options)`. The four regex compilers also accept options in
`parse(pattern, options)`. The tables show defaults from `defaults()`.

#### Shared regex options

`Re2.Options`, `RustRegexp.Options`, `JavaRegexp.Options`, and
`TrinoRegexp.Options` share these three engine options:

| Method | Default | Effect |
|---|---|---|
| `setMaxMemory(long)` | 24 MiB | Sets the positive [memory budget](MEMORY_USAGE.md#the-memory-budget) in bytes |
| `setByteFrequencies(ByteFrequencies)` | `uniform()` | Sets the non-null [byte distribution](#byte-frequencies) for literal probe selection |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](#generated-bytecode) (RE2 Latin-1 and longest-match patterns are ineligible) |

`TrinoRegexp.Options` has only these three options (Trino syntax has no
compile-time syntax flags).

#### `Re2.Options`

Presets: `defaults()` (UTF-8, Perl-like syntax, leftmost-first), `posix()`
(UTF-8, POSIX syntax, leftmost-longest), `latin1()` (Perl-like syntax, Latin-1).

| Method | Default | Effect |
|---|---|---|
| `setEncoding(Re2.Options.Encoding)` | `UTF8` | Non-null `UTF8` or `LATIN1` byte interpretation |
| `setPosixSyntax(boolean)` | `false` | Restricts syntax to POSIX ERE (`true` in `posix()`) |
| `setLongestMatch(boolean)` | `false` | Selects leftmost-longest matching (`true` in `posix()`) |
| `setLiteral(boolean)` | `false` | Treats pattern text literally in the selected encoding |
| `setNeverNewline(boolean)` | `false` | Excludes `\n` from literals, classes and dot, even in dot-all mode. The raw byte escape `\C` still matches it |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match `\n` |
| `setNeverCapture(boolean)` | `false` | Treats all parentheses as non-capturing |
| `setCaseSensitive(boolean)` | `true` | Controls case-sensitive matching (`false` enables case folding) |
| `setPerlClasses(boolean)` | `false` | Enables `\d`, `\s`, `\w` in POSIX mode |
| `setWordBoundary(boolean)` | `false` | Enables `\b`, `\B` in POSIX mode |
| `setOneLine(boolean)` | `false` | Makes `^` and `$` match only text start/end in POSIX mode |
| `setExtendedUnicodeProperties(boolean)` | `false` | Outside POSIX mode, enables extended Unicode 18.0 `\p`/`\P` properties (`Cn`, `Script_Extensions`, `Age`, binary properties, `name=value`) |
| `setAnyByteEscape(boolean)` | `true` | Allows the `\C` any-byte escape outside POSIX mode |
| `setUtf8EmptyMatchBoundaries(boolean)` | `false` | Requires empty matches at UTF-8 character boundaries (including matcher region edges). Ignored in Latin-1. Also keeps `\B` on character boundaries unless the compiled program contains `\C`, so on malformed input a non-empty match such as `é\B` cannot end before a stray continuation byte, and a pattern with `\B` may need a little more memory budget. May make a single search of a pattern with `\C` quadratic |
| `setEmptyMatchAfterMatch(boolean)` | `true` | Allows `find()` iteration, `count` and `forEachMatch` to return an empty match where the previous match ended. `replaceAll` always skips it |

#### `RustRegexp.Options`

Presets: `defaults()` (UTF-8 string mode), `bytes()` (byte mode,
`regex::bytes::Regex`). These correspond to the crate's `RegexBuilder` settings.

| Method | Default | Effect |
|---|---|---|
| `setCaseInsensitive(boolean)` | `false` | Enables case-insensitive matching (`i`) |
| `setMultiline(boolean)` | `false` | Lets `^` and `$` match line boundaries (`m`) |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match `\n` (`s`) |
| `setCrlf(boolean)` | `false` | Recognizes CR, LF and CRLF in multiline anchors and excludes `\r` from `.` unless dot-all is on (`R`) |
| `setSwapGreed(boolean)` | `false` | Swaps greedy and lazy quantifiers (`U`) |
| `setComments(boolean)` | `false` | Ignores whitespace and `#` comments (`x`, crate's `ignore_whitespace`) |
| `setUnicode(boolean)` | `true` | Uses Unicode classes and folding (`u`). With Unicode off, constructs that could split a UTF-8 character require byte mode |
| `setOctal(boolean)` | `false` | Enables octal escapes (up to 3 digits) instead of rejecting escaped digits |
| `setBytes(boolean)` | `false` | Enables byte mode (`true` in `bytes()`). Unicode stays on unless disabled separately |
| `setNestLimit(int)` | `250` | Maximum syntax nesting depth (must be `>= 0`) |

#### `JavaRegexp.Options`

Factory: `defaults()`. Exposes supported Java `Pattern` compile flags without an
integer flag mask; inline flags (`(?i)`, `(?m)`, etc.) can still toggle modes
for the whole pattern or a scoped group.

| Method | Default | Effect |
|---|---|---|
| `setUnixLines(boolean)` | `false` | Recognizes only `\n` as a line terminator (`(?d)`) |
| `setCaseInsensitive(boolean)` | `false` | Enables case-insensitive matching (`(?i)`) |
| `setComments(boolean)` | `false` | Ignores whitespace and `#` comments (`(?x)`) |
| `setMultiline(boolean)` | `false` | Lets `^` and `$` match line boundaries (`(?m)`) |
| `setLiteral(boolean)` | `false` | Treats the pattern as a literal string (`Pattern.LITERAL`) |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match line terminators (`(?s)`) |
| `setUnicodeCase(boolean)` | `false` | Uses Unicode folding for case-insensitive matching (`(?u)`) |
| `setUnicodeCharacterClasses(boolean)` | `false` | Enables Unicode character classes and implies Unicode case (`(?U)`) |

#### `TrinoLikePattern.Options`

Factory: `defaults()`. SQL `LIKE` has no memory budget or byte-frequency option.

| Method | Default | Effect |
|---|---|---|
| `setEscape(int)` | None | Sets the escape character (must be a Unicode scalar value, not a surrogate) |
| `clearEscape()` | — | Removes any configured escape character |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](#generated-bytecode) |

## Matching APIs

`Re2`, `RustRegexp`, and `JavaRegexp` share the matching API below. Call
matching methods directly on the compiled pattern:

```java
Slice input = Slices.utf8Slice("user=alice key=42");

if (pattern.find(input)) {
    // Matched somewhere in input.
}
```

| Requirement | API | Capture storage |
|---|---|---|
| Match anywhere | `pattern.find(input)` | Usually none (see empty matches below) |
| Match at the beginning | `pattern.lookingAt(input)` | None |
| Match complete input | `pattern.matches(input)` | None |
| Count non-overlapping matches | `pattern.count(input)` | Dedicated routes can avoid capture storage. A scan that hands its search to the general engine may allocate a two-slot span array. The general fallback creates a group-zero matcher |
| Repeated matching with captures | `pattern.matcher(input)` | One reusable capture buffer and workspaces |
| Every match's span | `pattern.forEachMatch(input, consumer)` | One matcher per call |
| Caller-owned captures | `pattern.findInto(input, groups)` | No separate result array. An oversized buffer may require a temporary copy of up to 64 slots |
| Immutable capture snapshot | `pattern.findResult(input)` | One capture array |

`lookingAtInto`, `matchesInto`, `lookingAtResult`, and `matchesResult` provide
the beginning-of-input and complete-input forms. Range overloads
(`find(input, start, end)`, `lookingAt(input, start, end)`,
`matches(input, start, end)`, and their `*Into` and `*Result` counterparts)
search `[start, end)` while keeping the complete `Slice` as assertion context.

`count(input)` returns a `long` and includes the same empty matches as a
`find()` loop on `pattern.matcher(input, 0)`. Even with caller-owned capture
storage, searches can allocate engine workspaces and scratch arrays.

For a Rust string-mode pattern that can match empty, `find` uses a two-element
span array when no capture buffer is supplied. A UTF-8 `Re2` pattern that can
match empty and is compiled with `setUtf8EmptyMatchBoundaries(true)` allocates
a two-element span array in `find` and other searches given no capture array,
unless the search is anchored at a character boundary.

### Captures and `MatchResult`

Use `findResult`, `lookingAtResult`, or `matchesResult` for an immutable
`MatchResult` (or `null` when nothing matches):

```java
MatchResult result = pattern.findResult(input);
if (result != null) {
    Slice key = result.groupSlice("key");
    Slice value = result.groupSlice("value");
    int numericValue = result.parseInt(2);
}
```

`MatchResult` snapshots boundaries and metadata. Group `Slice` values
(`groupSlice()`) retain the input storage and reflect later mutations.
`groupUtf8()` decodes explicitly to `String`. An unmatched optional group returns
`null` from `groupSlice` and `groupUtf8`, and `-1` from `start`, `end`, and
`length`.
Numeric parsers (`parseInt`, `parseLong`, `parseUnsignedInt`,
`parseUnsignedLong`, with optional radix) throw `NumberFormatException` for
unmatched, malformed, or out-of-range values.

To reuse capture storage in tight loops, pass a caller-owned `int[]` to
`findInto`, `lookingAtInto`, or `matchesInto`:

```java
int[] groups = new int[2 * (pattern.capturingGroupCount() + 1)];
if (pattern.findInto(input, groups)) {
    int matchStart = groups[0];
    int matchEnd = groups[1];
}
```

The array holds `[group0Start, group0End, group1Start, group1End, ...]`. Its
length must be even and include group zero; a `null` array requests a
boolean-only match. Groups that did not participate, and slots beyond the
pattern's group count, are written as `-1, -1`.

### Matchers, regions, and reuse

Use `RegexpMatcher` to iterate over non-overlapping matches while reusing its
capture storage and execution workspaces across `find`, `matches`, `lookingAt`,
and `reset` calls, even across inputs:

```java
RegexpMatcher matcher = pattern.matcher(input);
while (matcher.find()) {
    Slice key = matcher.group("key");
    Slice value = matcher.group("value");
}
matcher.reset(nextInput);
```

`pattern.matcher(input, retainedCapturingGroupCount)` retains the requested
number of leading groups, from zero (whole match only) through the pattern's
capturing group count. `RegexpMatcher` is mutable and not thread-safe. Keep one
per thread.
`toMatchResult()` snapshots the current match into an immutable `MatchResult`.

Use `forEachMatch` when you need only `[start, end)` byte offsets:

```java
long[] matchedBytes = new long[1];
pattern.forEachMatch(input, (start, end) -> {
    matchedBytes[0] += end - start;
    return true;
});
```

`forEachMatch` passes each match's byte offsets to a `MatchSpanConsumer` in the
same order and with the same empty matches as a `find()` loop on
`pattern.matcher(input, 0)`. Returning `false` stops after that match;
exceptions thrown by the consumer propagate. Because `forEachMatch` owns its
loop, the input must not be mutated until it returns (like Rust's `find_iter`).
In return, dense matches may switch to a
[match start set](../../REGULATOR_DECISIONS.md#match-start-set-for-dense-all-match-searches),
which a caller's own `find()` loop never does because the caller may mutate the
input between calls. `TrinoRegexp` provides `forEachMatch` with Trino's rules.

A matcher's `retainedSizeInBytes()` estimates what it retains beyond the pattern
and input. See
[Measuring what a pattern holds](MEMORY_USAGE.md#measuring-what-a-pattern-holds).

#### Range overloads vs. matcher regions

All exposed offsets are always relative to the complete logical input `Slice`,
never relative to the region or backing array. Assertion context differs between
range overloads and `matcher.reset(input, start, end)`:

- **Range overloads (`pattern.find(input, start, end)`, etc.)** search
  `[start, end)` while keeping the complete `Slice` as context for anchors and
  boundary assertions. For `JavaRegexp`, a range behaves like a JDK matcher
  region with transparent, non-anchoring bounds.
- **Matcher regions (`matcher.reset(input, start, end)`)** restrict matching
  without allocating a `Slice` view on DFA-only paths:
  - For `Re2`, the region itself is the assertion context (matching a logical
    `Slice` view).
  - For `RustRegexp`, a region keeps the complete `Slice` as assertion context;
    see [Rust regexp](languages/RUST_REGEXP.md#matching).
  - For `JavaRegexp`, the region is the context, except that (as in the JDK) `$`
    and `\Z` do not match at the start of a nonempty region that splits a
    `CR LF` without `(?d)`; see [Java regexp](languages/JAVA_REGEXP.md#matching).

#### `find(int)` and post-failure state

- As with JDK's `Matcher.find(int)`, `matcher.find(int)` resets the region to
  the whole input and searches from the given byte offset (anywhere in the
  input, end included).
- A failed `find`, `matches`, or `lookingAt` leaves the next `find()` searching
  again from the end of the last match, or from the region start if nothing has
  matched since the last reset.
  - For `JavaRegexp`, `TrinoRegexp`, and default `Re2`, `find()` with `^` on
    `"ab"` alternates between a match and a failure.
  - For `RustRegexp`, and for `Re2` with `setEmptyMatchAfterMatch(false)` (which
    skips an empty match where the previous match ended), `^` on `"ab"` returns
    the initial empty match once and subsequent `find()` calls fail.
  - A `find()` right after an empty match at the region end fails without
    searching (as in the JDK), so subsequent `find()` calls also fail.
  - A `while (matcher.find())` loop always stops at the first failure.
  - After a failure inside quantified atoms, `JavaRegexp` can resume elsewhere
    than the JDK; see [Java regexp](languages/JAVA_REGEXP.md#matching).

### Relationship to Java regex

Like `java.util.regex`, Regulator separates the immutable compiled pattern from
mutable matcher state. `find`, `lookingAt`, and `matches` have the same high-level
meanings in both libraries. Share the compiled pattern across threads and keep
a separate matcher per thread.

| Concern | `java.util.regex` | Regulator |
|---|---|---|
| Pattern and input | `String` pattern and `CharSequence` input | `Slice` (UTF-8 bytes by default) |
| Position unit | UTF-16 code-unit offset | Byte offset relative to the logical `Slice`. Trino's `position` returns a one-based code-point position |
| Captures | `String` from `Matcher` or `MatchResult` | Zero-copy `Slice` views, mutable matcher, immutable `MatchResult`, or caller-owned `int[]` |
| One-shot matching | Create a `Matcher` or use `Pattern.matches` for a full match | Direct methods on the compiled pattern plus reusable matchers |
| Repeated matching | Mutable `Matcher` | Mutable `RegexpMatcher` reusing captures and workspaces |
| Replacement grammar | `$1`, `${name}`, backslash escaping | Native RE2 `\0`–`\9` in `Re2`; Trino `$1`/`${name}` (and lambda) in `TrinoRegexp`; none in `JavaRegexp` or `RustRegexp` |
| Convenience APIs | Splits, streams, predicates, and `CharSequence` regions | Caller-owned capture buffers, multi-pattern matching, and Trino operations |
| Worst-case execution | Ordered backtracking can take exponential time | Each engine run takes linear time with bounded working memory. Retries can make a single `find` call quadratic for a `Re2` pattern with `\C` under the opt-in `setUtf8EmptyMatchBoundaries(true)`. All-match loops can also be quadratic (see [execution contract](languages/UNSUPPORTED_FEATURES.md#current-execution-contract)) |

After a nonempty match, iteration resumes at its end. After an empty match,
it advances one code point in UTF-8 or one byte in RE2 Latin-1 and Rust byte
mode. Rust and `Re2` with `setEmptyMatchAfterMatch(false)` skip empty matches
at the previous match end. Rust string mode and UTF-8 `Re2` with
`setUtf8EmptyMatchBoundaries(true)` skip empty matches inside a character.

Each compiler (`Re2`, `TrinoRegexp`, `JavaRegexp`, `RustRegexp`) parses its own
language (for example, `(?U)` and character-class intersection differ across
languages) and compiles onto the shared matching engines. Common extraction
shapes also select a [scan plan](../benchmarks/SCAN_PLAN.md), which agrees with
the ordinary engine on valid UTF-8 and malformed input alike. See the
[RE2](languages/RE2.md), [Trino regexp](languages/TRINO_REGEXP.md),
[Java regexp](languages/JAVA_REGEXP.md), [Rust regexp](languages/RUST_REGEXP.md),
and [Trino LIKE](languages/TRINO_LIKE.md) references for exact language rules.

## Rewrites

`Re2` supports native RE2 rewrites through `replaceFirst(input, rewrite)`,
`replaceAll(input, rewrite)` (returning `Re2.ReplaceAllResult(replacementCount,
result)`), and `extract(input, rewrite)`. Use `Re2.quote(unquoted)` to escape
literal bytes for RE2 syntax.

In RE2 rewrite templates, `\0` through `\9` reference capturing groups and `\\`
writes a literal backslash. Invalid syntax or an out-of-range capture reference
throws `RegexpRewriteException`. No match is not an error: `replaceFirst`
returns the original `Slice`, `replaceAll` returns zero replacements, and
`extract` returns `null`.

This grammar is intentionally separate from `TrinoRegexp` (`$1` and `${name}`).
`JavaRegexp` and `RustRegexp` have no replacement API.

## Trino adapter

`TrinoRegexp` implements Trino's SQL regular-expression language (a fork of
Joni's Java-syntax language, distinct from stock Joni and JDK `Pattern`) and
Trino's operations: `contains`, `count`, `forEachMatch`, `position`, `extract`,
`extractAll`, `split`, and `replace`, and filter or project a whole column with
[batch forms](#batch-matching) of `contains`, `count`, `extract`, and `replace`.
See the [Trino regular-expression language reference](languages/TRINO_REGEXP.md)
for the complete contract. Integration into Trino still requires SQL function
registration, block construction, cancellation, and error translation in the
Trino repository. SQL string literals and Java source strings use different
escaping rules.

- **`TrinoRegexp.matcher(input)`** (and
  `matcher(input, retainedCapturingGroupCount)`) returns a reusable
  `TrinoRegexpMatcher` with zero-based logical byte offsets, exclusive end
  offsets, and zero-copy groups, without building extraction lists or
  replacement output. Retain zero explicit groups for whole-match boundaries
  only. Higher-level operations use their own operation-specific plans.
- **`TrinoRegexp.position(input)`** (with overloads taking one-based code-point
  `start` and one-based `occurrence`) returns the one-based **code-point**
  position of the first or requested match, or `-1` if absent. Searching for
  `x` in `😀x` returns `2` from `position(input)`, while `matcher.start()` returns
  the byte offset `4`.
- **`TrinoRegexp.replace(source, replacement)`** accepts a `Slice` template
  with `$1` and `${name}` references. Invalid syntax or unknown groups throw
  `TrinoRegexpReplacementException` on the first match. Its `byteOffset()`
  identifies the error in the replacement `Slice`. With no match, the
  original input is returned even for an invalid template.
- **Functional replacement** takes a `Function<List<Slice>, Slice>` instead.
  The callback receives groups 1 onward, with `null` for unmatched groups.
  Returning `null` stops replacement and makes `replace` return `null`.

## Trino SQL LIKE

`TrinoLikePattern` compiles Trino SQL `LIKE` syntax independently of regular
expressions. See the [Trino SQL LIKE language reference](languages/TRINO_LIKE.md)
for the complete contract.

```java
TrinoLikePattern pattern = TrinoLikePattern.compile(Slices.utf8Slice("%error_%"));
boolean matched = pattern.matches(input);

TrinoLikePattern escaped = TrinoLikePattern.compile(
        Slices.utf8Slice("100\\%"),
        TrinoLikePattern.Options.defaults().setEscape('\\'));
```

`matches(input)` always matches the complete input. `%` matches zero or more
characters, `_` matches one character, and an optional escape (`setEscape` /
`clearEscape`) quotes `%`, `_`, or itself. One character is one Unicode code
point (in malformed UTF-8, each maximal invalid subpart counts as one
character). Redundant wildcard runs are normalized during compilation. Invalid
escape syntax or invalid UTF-8 in the pattern throws
`TrinoLikePatternSyntaxException` with `byteOffset()` relative to the logical
pattern `Slice`.

To filter a column or match it as a value, use
[batch matching](#batch-matching).

Compiled LIKE patterns are immutable and thread-safe. Their `pattern()` method
returns a copy of the pattern bytes. They have no captures, partial-input
matching, `MatchResult`, replacements, memory budget, or conversion to RE2.

## Multi-pattern matching

### `Re2Set`

`Re2Set` compiles multiple RE2 patterns into one program and reports which
pattern IDs match an input, avoiding a separate search per pattern. The
single-use builder assigns stable integer IDs in insertion order and builds
an immutable set.

```java
Re2Set.Builder builder = Re2Set.builder(Re2.Options.defaults(), Re2Set.MatchMode.FIND);
int errorId = builder.add(Slices.utf8Slice("error"));
int warningId = builder.add(Slices.utf8Slice("warning"));
Re2Set patterns = builder.build();

int[] matches = patterns.matchingPatternIds(input);
```

- **Allocations.** `matchesAny` is allocation-free once the DFA is warm, as is
  `matchingPatternIds` when no pattern matches. When at least one pattern
  matches, `matchingPatternIds` allocates one working `int[]` of
  `65 + ceil(patternCount / 32)` ints plus its primitive result array (whose
  ordering is unspecified).
- **Memory guarantee.** A set that passes `build()` never fails a search for
  memory: `build()` rejects any set whose many-match DFA, after its initial
  tables, lacks room for three of the largest reachable states (counting every
  match ID) plus the state hash table kept across a reset. Because a reset can
  always restore its state, searches continue through resets.
  `RegexpMatchMemoryLimitException` remains only as a defensive check for an
  internal invariant failure, not a budget outcome to plan for.
- **Empty-match options.** Because a set reports which patterns matched rather
  than where, a UTF-8 `FIND` set with `setUtf8EmptyMatchBoundaries(true)`
  rejects in `add` any pattern whose structure allows an empty match (such as
  `\B`, `a*`, or even `\b\B|a` whose assertions never hold together) with
  `IllegalArgumentException`. `LOOKING_AT` and `FULL` sets match only at offset
  0 (a character boundary) and accept every pattern. With the option, a UTF-8
  set of any mode keeps `\B` on character boundaries as `Re2` does, unless its
  program contains `\C`. That changes non-empty matches on malformed input,
  such as `é\B` before a stray continuation byte, and can make `build()` need a
  little more budget. `Re2Set` ignores `setEmptyMatchAfterMatch`.

### Filtered collections

For large pattern collections, use a filtered collection in the pattern
language of your choice. It selects candidates by required literal atoms,
then verifies each candidate against the original input with its own pattern.

| Language | Collection | Options | `pattern(id)` type |
|---|---|---|---|
| RE2 | `FilteredRe2` | `Re2.Options` | `Re2` |
| Java | `FilteredJavaRegexp` | `JavaRegexp.Options` | `JavaRegexp` |
| Rust | `FilteredRustRegexp` | `RustRegexp.Options` | `RustRegexp` |
| Trino | `FilteredTrinoRegexp` | `TrinoRegexp.Options` | `TrinoRegexp` |

```java
FilteredRe2.Builder builder = FilteredRe2.builder();
builder.add(Slices.utf8Slice("(?i)firefox/(\\d+)"), Re2.Options.defaults());
builder.add(Slices.utf8Slice("chrome/(\\d+)"), Re2.Options.defaults());
FilteredRe2 rules = builder.build();

int[] matches = rules.matchingPatternIds(input);
FilteredRe2.PatternMatch first = rules.firstMatchResult(input);
```

- **Language specifics.** Only `FilteredRe2` exposes `encoding()` and static
  canonicalization helpers (`canonicalizeUnicodeCodePoint`,
  `canonicalizeLatin1Byte`), and its builder rejects mixed UTF-8 and Latin-1
  patterns. The other collections canonicalize text as UTF-8.
  `FilteredRustRegexp` accepts both string-mode and byte-mode patterns and
  verifies each in its own mode. `FilteredTrinoRegexp.firstMatchResult` uses
  a `TrinoRegexpMatcher` to return the first match of the first matching
  pattern in ID order, including all captures. `TrinoRegexp` has no `findResult`.
- **Per-pattern and atom-search budgets.** Each pattern keeps its options'
  memory budget, which also bounds its prefilter expansion (a pattern whose
  expansion exceeds its budget is left unfiltered and checked against every
  input). `build()` compiles an atom search alongside the patterns: a `FIND`
  `Re2Set` of the distinct quoted atoms in the collection's encoding. Each
  atom's ID is its index in `atoms()`. The default minimum atom length is
  three bytes. With no atoms the search is omitted. `setAtomSearchMaxMemory`
  sets its positive byte budget (24 MiB by default).
  - If the atom search with its many-match DFA exceeds that budget,
    `build()` drops the DFA and keeps the atom program within the same budget,
    searching with the NFA. It finds the same atoms but re-enters the program
    at every byte, so work per byte grows with the atom count. Each call
    allocates working memory sized to the atom program.
  - If even the atom program exceeds the budget (for example, 1 byte) or the
    compiler's instruction limit, the collection builds without an atom search:
    two-step methods work, while `matchingPatternIds(input)` and
    `firstMatchResult(input)` throw `IllegalStateException` naming the budget
    and any proven lower bound (or the instruction limit).
  - `atomSearchRequiredMaxMemoryBytes()` returns a lower bound on the budget
    needed to rebuild with the atom search's DFA (exact when the program fit and
    only the DFA did not; empty when the DFA built, there are no atoms, or no
    bound is known).
- **One-step matching.** `matchingPatternIds(input)` (ascending IDs) and
  `firstMatchResult(input)` (lowest matching ID with its `MatchResult`, or
  `null`) canonicalize a copy of the input, run the atom search, and verify
  candidates. For a candidate with capturing groups eligible for an anchored
  capture search, `firstMatchResult` first runs `find` (`contains` in Trino) to
  rule out misses. A hit runs a second search for captures, which can skip
  the DFA when the text fits OnePass or BitState. With a built atom search
  (DFA or NFA), searches never fail for atom-search memory. The canonical
  input copy is outside the budget and must fit in the JVM heap and a single
  Java array (collections without atoms make no copy).
- **Two-step matching.** Callers with an external atom scanner read `atoms()`
  (atoms and IDs may differ from upstream `FilteredRE2`; see
  [Prefilter Atoms](../../REGULATOR_DECISIONS.md#prefilter-atoms)), scan
  `canonicalizeText(input)`, and pass matched atom IDs to
  `potentialPatternIds`, `matchingPatternIds(text, atomIds)`, or
  `firstMatchingPatternId(text, atomIds)` (unknown IDs are ignored and
  duplicates count once). Surrogate code points (such as `\x{D800}` in RE2)
  produce no atom; literals containing one require the runs around it.
- **Canonicalization rules.** Each collection folds atoms and text with its
  language's case folding (see [Language-Specific Filtered
  Collections](../../REGULATOR_DECISIONS.md#language-specific-filtered-collections)):
  - UTF-8 `FilteredRe2` and `FilteredRustRegexp`: simple Unicode case folding.
    In Rust byte mode, raw bytes above `0x7F` (such as `(?-u:\xFF)`) give no
    atom (`(?-u:\xC3\x89)xyz` has the single atom `xyz`).
  - Latin-1 `FilteredRe2`: ASCII lowercasing only.
  - `FilteredJavaRegexp`: Java case classes (e.g., dotted capital `İ` and
    dotless small `ı` canonicalize to `i`).
  - `FilteredTrinoRegexp`: Trino full case folding (`ß` canonicalizes to `ss` in
    both case-insensitive and case-sensitive literals). The pattern
    `(?i)strasse` matches the input `straße`. Both `(?i)strasse` and the
    case-sensitive pattern `straße` have the atom `strasse`.
    A UTF-8 canonical copy can grow up to 3x input length under full folding.

## Pattern validation and capture metadata

Use `parse(pattern)` on `Re2`, `TrinoRegexp`, `JavaRegexp`, or `RustRegexp` to
validate syntax with the same parser as `compile` and get immutable capture
metadata without building a matching engine.

```java
PatternInfo info = Re2.parse(Slices.utf8Slice("(?<word>\\w+)([0-9]+)"));
int groups = info.capturingGroupCount(); // 2, excluding the whole-match group 0
Map<String, Integer> names = info.namedCapturingGroups(); // {word=1}
Map<Integer, String> groupNames = info.capturingGroupNames(); // {1=word}
```

Compiled patterns of those four languages expose the same three metadata methods
plus `pattern()`, which returns a copy of the pattern bytes passed to `compile`
(`TrinoLikePattern` also provides `pattern()`).

The overload `parse(pattern, options)` applies the same syntax settings as
`compile` and ignores compilation/matching settings such as `setMaxMemory`,
`setByteFrequencies`, and `setGenerateBytecode` (so `TrinoRegexp.Options` never
changes `parse` results). Both overloads throw `RegexpParseException` with the
same error codes and byte offsets as `compile`. Neither `PatternInfo` nor a
parse error retains the input `Slice` or any matching engine, and parsing does
not check compilation memory limits. `TrinoLikePattern` has no capturing groups
and no `parse` method.

### TeaVM

The parsing API supports TeaVM JavaScript and Wasm GC. Applications can opt into
`io.airlift.regulator.teavm.TeaVMParsingSupport` to substitute `Slice`'s
byte-array operations and include Regulator's pinned Unicode data; register the
providers as described in [tools/teavm](../../tools/teavm/README.md). Consumers
use the normal Regulator and `Slice` APIs with no second parser or Unicode
implementation, while the JVM continues using Airlift `Slice`.

The substitution covers operations reachable from parsing, including nonzero
`Slice` offsets and UTF-8 diagnostics; unsupported `Slice` operations fail TeaVM
dependency checking rather than falling back to JVM code. Programs using
`JavaRegexp.parse` also include the character names for Java's `\N{name}`
escapes. Full pattern compilation, matching, and retained-size estimates remain
JVM-only.

## Generated bytecode

All five compilers offer `setGenerateBytecode(true)` in their `Options` (off by
default) to compile an eligible pattern into a dedicated hidden JVM class during
`compile` (never lazily on first use):

- `Re2.Options.setGenerateBytecode(true)` — compiles an eligible pattern's scan
  plan into a hidden class (Latin-1 and longest-match patterns have no scan plan
  and are never eligible).
- `RustRegexp.Options.setGenerateBytecode(true)` — compiles an eligible
  pattern's scan plan into a hidden class.
- `JavaRegexp.Options.setGenerateBytecode(true)` — compiles an eligible
  pattern's scan plan into a hidden class.
- `TrinoRegexp.Options.setGenerateBytecode(true)` — compiles an eligible
  pattern's scan plan into a hidden class declaring its own `count`, `position`,
  `extract`, `extractAll`, `split`, and `replace` (and `contains` when
  `contains` runs the plan rather than a retained literal kernel), and batch
  loops that call them; other overloads delegate to these.
- `TrinoLikePattern.Options.setGenerateBytecode(true)` — compiles the LIKE
  pattern's `matches` and batch loops into a hidden class, lacking one only if
  class generation fails or would be too large for HotSpot to compile.

Regex scan plans require a pattern that cannot match empty. Operations
outside the plan keep their usual routes. Results are identical whether
bytecode is generated or not.
`usesGeneratedBytecode()` reports whether the pattern has a generated class;
ineligible patterns or patterns whose class cannot be generated compile normally.
A pattern without a generated class runs in the **default interpreted form**:
Regulator's shared engine code runs the pattern's compiled program and plans
as data.
`Re2`, `TrinoRegexp`, `JavaRegexp`, `RustRegexp`, and `TrinoLikePattern` are
sealed classes that callers cannot extend, and `compile` may return a generated
or specialized subclass.

### Binding a compiled pattern

A caller holding a pattern as a constant — such as a query engine generating
code per query — binds the public method directly to the compiled pattern
instance:

```java
MethodHandle find = MethodHandles.publicLookup()
        .findVirtual(Re2.class, "find", methodType(boolean.class, Slice.class))
        .bindTo(pattern);

MethodHandle extract = MethodHandles.insertArguments(
        MethodHandles.publicLookup()
                .findVirtual(TrinoRegexp.class, "extract", methodType(Slice.class, Slice.class, int.class))
                .bindTo(trinoPattern),
        1,
        group);
```

Binding works identically for all five compilers (`Re2`, `RustRegexp`,
`JavaRegexp`, `TrinoRegexp`, and `TrinoLikePattern`), whether or not the pattern
uses generated bytecode. Always look up the method on the public class: a
generated class is hidden and cannot be resolved by name.

A pattern with generated bytecode is an instance of its hidden class, whose
entry points fix each route at compile time. When the bound `MethodHandle` is a
constant at the call site (for example, a class-data constant of the caller's
own hidden class), the JIT can see the exact receiver class and inline the
entry with no megamorphic dispatch or shared profile. C2 can also call a large
entry directly when its size heuristics decline to inline it. In matcher
iteration (`RegexpMatcher` or `TrinoRegexpMatcher`), the matcher reads the
pattern from a field, so different patterns share the same call site.

Fix constant arguments such as an extract group with
`MethodHandles.insertArguments`. Generated entries perform the same argument
checks as the public methods, and the JIT can eliminate checks whose outcomes are
known at the call site (such as a constant group's range check or a null check
the caller already ran).

## Batch matching

A query engine whose generated code holds many patterns in one shared filter or
projection class calls each pattern from the same call site, which sees every
pattern's generated class. The batch methods of `TrinoLikePattern` and
`TrinoRegexp` cross that call site once per batch instead of once per row:

```java
int selected = likePattern.filterBatch(values, offsets, valid, base, start, count, negated, output);
int narrowed = likePattern.filterBatch(values, offsets, valid, base, positions, positionsOffset, count, negated, positions);
boolean anyNullMatch = likePattern.matchesBatch(values, offsets, valid, base, start, count, matches, outputValid);
boolean anyNullGroup = regexp.extractBatch(values, offsets, valid, base, start, count, group, sliceOutput, outputOffsets, outputValid);
```

The arguments are a column as Trino's `VariableWidthBlock` stores one, passed
unchanged from its raw slice, offsets, validity bits, and array base:

- Row `p` holds the bytes of `values` from `offsets[base + p]` to
  `offsets[base + p + 1]`, offsets relative to the start of `values`.
- `valid` holds a bit per row, bit `i` in bit `i % 64` of `valid[i / 64]`, where
  bit `base + p` is set when row `p` is not NULL; `null` means no row is NULL.
- The rows are a range, `start` through `start + count - 1`, or a list,
  `positions[positionsOffset]` through `positions[positionsOffset + count - 1]`,
  in any order and possibly repeated. Every batch method has both forms.

`filterBatch` filters. Each call writes the position of every selected row to
the start of `output`, in the order of the range or list, and returns how many
it wrote; it writes nothing past them. A row is selected when it is not NULL and
matches, or with `negated`, when it is not NULL and does not match: a NULL row
is never selected, as SQL drops it from the result of a predicate and of its
negation. Each row matches as `TrinoLikePattern.matches` or
`TrinoRegexp.contains` matches its bytes. `output` may be `positions` itself,
which narrows the selection in place: the narrowed list starts at
`positions[0]`, even when `positionsOffset` is not 0.

`TrinoLikePattern.matchesBatch` and `TrinoRegexp.containsBatch`, `countBatch`,
`extractBatch`, and `replaceBatch` project. Result `i` is for the `i`th row of
the range or list, and is what `matches`, `contains`, `count`,
`extract(source, group)`, or `replace(source, replacement)` returns for the
row's bytes, or NULL for a NULL row and for an extraction that returns `null`.
`matchesBatch` and `containsBatch` give `LIKE` and `regexp_like` as values, as a
`CASE` or a projection needs them. Each projection writes:

- For `matchesBatch` and `containsBatch`, bit `i` of `matches`, in the layout
  of `valid` from bit 0, set for a true result and cleared for a false or NULL
  one.
- For `countBatch`, result `i` in `counts[i]`, 0 for a NULL result.
- For `extractBatch` and `replaceBatch`, each result's bytes, appended to
  `sliceOutput`, a `DynamicSliceOutput` that may already hold bytes, with
  `outputOffsets[i]` set to its size before result `i` and
  `outputOffsets[count]` to its size after the last. A NULL result appends
  nothing.
- For every projection, bit `i` of `outputValid`, in the layout of `valid` from
  bit 0, set for a result that is not NULL and cleared for a NULL one.

A projection writes every bit below `count` of `outputValid` and `matches`, and
no other. It returns whether any result is NULL. The results of `matchesBatch`
and `containsBatch` then form a column as
`new BitArrayBlock(count, anyNull ? Optional.of(outputValid) : Optional.empty(), matches)`
builds one, and those of `extractBatch` and `replaceBatch` a column as
`new VariableWidthBlock(count, sliceOutput.slice(), outputOffsets, anyNull ? Optional.of(outputValid) : Optional.empty())`
builds one. The counts of `countBatch` are the values of its column, and
`outputValid` marks which are NULL.

An output must not share storage with an input that the loop reads after
writing that output, or with another output. A call throws
`IllegalArgumentException` when:

- `output` or `outputOffsets` is `offsets`.
- `outputOffsets` is `positions`.
- `matches`, `counts`, or `outputValid` is `valid`.
- `outputValid` is `matches` or `counts`.
- `values`, or the replacement of `replaceBatch`, shares its backing array with
  the slice `sliceOutput` writes to. A `DynamicSliceOutput` keeps its array
  across `reset()`, so a slice that `sliceOutput.slice()` returned before a
  `reset()` shares it.

`output` may still be `positions`, as above.

A call checks its arguments before it reads a row, including the group of
`extractBatch` as `extract` checks it. The exception is each listed position,
which a call checks, with the validity word it reads, as it reads it, after the
results before it are written. A call checks each row that is not NULL before
reading it, and throws `IndexOutOfBoundsException` for a row outside `values`;
a NULL row's offsets are not read. Each row then fails as its
single-value call would, after the results before it. `replaceBatch` parses its
replacement as `replace` does, on the first match, so a malformed replacement
fails only at a row that is not NULL and holds a match. The pattern's cached
replacement template serves later rows as it serves later `replace` calls.

No LIKE batch form allocates once the thread's wildcard workspace is warm. A
`TrinoRegexp` batch passes each row that is not NULL to its operation as a view
of `values`, and copies each result of `extractBatch` and `replaceBatch` into
`sliceOutput`; `replaceBatch` first builds each replaced row, as `replace`
does.

A pattern with generated bytecode declares its own batch loops. Each calls the
class's own `matchesRange` for LIKE, or the class's own operations for a
regular expression, so the per-row call has one target and the shared call site
makes one virtual call per batch. An interpreted pattern runs the same loops in
`TrinoLikePattern` or `TrinoRegexp`. A `TrinoRegexp` pattern that compiles to a
specialized shape class, such as `abc`, `cat|dog`, `[0-9]+`, or `.*foo.*`, gets
no generated class even with generation on. It runs the shared loops in
`TrinoRegexp`, whose per-row call sees every shape class that reaches it, so
that call is not monomorphic across shapes. Every form can be
[bound](#binding-a-compiled-pattern) like any public method.

## Byte frequencies

By default, unanchored searches that probe a single byte of a case-sensitive
literal (such as a plain literal or a pattern's leading literal) probe its first
byte. Call `setByteFrequencies(frequencies)` on `Re2.Options`,
`RustRegexp.Options`, `JavaRegexp.Options`, or `TrinoRegexp.Options` to supply a
byte distribution matching your data so the scanner can probe a rarer byte
instead:

```java
ByteFrequencies frequencies = ByteFrequencies.builder()
        .add(sampleLogLines)
        .build();
Re2 pattern = Re2.compile(
        Slices.utf8Slice("user=(\\w+)"),
        Re2.Options.defaults().setByteFrequencies(frequencies));
```

Available distributions:

- `ByteFrequencies.builder()` — learns from sample `Slice`s of your own data
  (most reliable; a few hundred kilobytes of whole lines sampled across the
  data is a good sample). May probe any byte after the first, including
  punctuation, digits, and bytes `>= 0x80`.
- `ByteFrequencies.fromCounts(counts)` — builds from a `long[]` of 256
  nonnegative byte counts. Like a learned distribution, it can move the
  probe to any byte after the first.
- `ByteFrequencies.englishText()` and `ByteFrequencies.json()` — presets
  measured on pinned public English corpora and JSON examples (regenerated via
  `tools/byte-frequencies`). These presets move a single-byte probe only to
  an ASCII byte. The original first byte can be non-ASCII.
- `ByteFrequencies.uniform()` — the default; keeps first-byte scanning for
  case-sensitive single-byte probes.

What `setByteFrequencies` affects:

- **Case-sensitive single-byte literal probes.** Outside scan plans, `Re2`,
  `JavaRegexp`, and `RustRegexp` move the probe only for a multi-byte literal
  whose first byte is ASCII; scan plans (in all four regex languages) can also
  move the probe for a leading literal starting with a non-ASCII byte.
- **Case-insensitive prefix scans and folded runs.** Ranks the folded byte pairs
  and folded runs probed by case-insensitive prefix scans, decides whether a
  find scans for a folded run behind a leading assertion's literal in place of
  that literal (under any case folding), and admits a three-byte run only when
  its first byte is an ASCII letter rated rare (counting both cases, falling
  back to `englishText()` under the `uniform()` default).

What `setByteFrequencies` does **not** affect:

- Contained-literal searches (`.*lit.*`) and dot-star literal spans probe the
  first and last bytes together for literals of two or more bytes in windows
  of at least 64 bytes when the search fits its budget
  (see [Limits and defaults](#limits-and-defaults)). Otherwise they use
  `Slice.indexOf`.
- The ordered-literal matcher (for example, RE2's `a\C*b`) probes both ends
  of each multi-byte literal even in short windows and scans directly for
  single-byte literals.
- Start literal filters, start class filters, inner-literal set filters,
  inner-literal rare class pairs, window-literal selection (such as `river` in
  `Tom.{10,25}river|river.{10,25}Tom`), required-byte selection and short-window
  scans, fixed-width candidate-position selection, and the choice of a class
  counter for counting a single member always use English text frequencies.
- The bytes probed by a scan for the literal behind a leading assertion — these
  probe the literal's first and last bytes (or, in vector scans of a literal led
  by a multibyte UTF-8 character ending before the last byte, that character's
  last byte and the literal's last byte; or, in vector scans of a periodic
  literal whose smallest period is `> 1` and `<= length / 2`, the first two
  adjacent bytes that differ from that pair's first byte on). The distribution
  decides only whether a folded run replaces that literal.

A mismatched distribution can make literal scans several times slower per byte
than first-byte scanning by probing bytes that are common in the input. It
never changes results or the linear cost of the scan. Compilation chooses
the probe offsets and retains the `ByteFrequencies` instance for equality
comparison with other compiles (presets are shared and add zero
retained bytes; learned and custom distributions are counted in
`retainedSizeInBytes()`).

## Runtime acceleration

Regulator requires no special JVM flags, but two optional flags
(`--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED`)
enable vectorized scanning and native-memory DFA pointer tables without changing
matching semantics or failure behavior. See
[Runtime flags](../GETTING_STARTED.md#runtime-flags) for setup and the
[FAQ](../FAQ.md#should-i-enable-the-vector-api-or-native-access) and
[interactive benchmark report](https://airlift.github.io/regulator/benchmarks/)
for measured impact.

API-relevant lifecycle of the optional DFA pointer table (native memory with
native access, or an equivalent Java array without it):

- Every DFA keeps its transitions in Java object rows. Eligible DFA searches may
  also build a pointer table of 8-byte transition entries in memory, without
  a backing file. Its initial capacity is rounded to whole rows based on the
  DFA graph already built. It grows geometrically when useful, is charged to
  the DFA's existing memory budget, and is reclaimed with the compiled pattern.
- A table replaced by a reset or growth, or given back by the DFA, becomes
  reclaimable once in-flight searches finish. Under memory pressure, the table
  can be withheld so searches continue on Java object rows until it is allocated
  again.
- A DFA that would otherwise fall back to the NFA for resetting too often gives
  its pointer table back instead, as may a DFA whose budget cannot hold a new
  state while the table takes a large share of it: it keeps its states and runs
  on Java object rows for the rest of the compiled pattern's life. See
  [Bounded DFA Pointer Transition
  Table](../../REGULATOR_DECISIONS.md#bounded-dfa-pointer-transition-table).

## Retained memory

Every compiled pattern, `TrinoLikePattern`, `Re2Set`, filtered collection,
`RegexpMatcher`, and `TrinoRegexpMatcher` provides `retainedSizeInBytes()`,
estimating current heap bytes plus live native DFA pointer tables without
locking. Compiled regex patterns and `Re2Set` also expose `maxMemoryBytes()`,
and filtered collections expose `atomSearchRequiredMaxMemoryBytes()`.

See [Memory usage](MEMORY_USAGE.md) for the complete memory model: what the
memory budget covers, what `retainedSizeInBytes()` includes and leaves out, how
budget exhaustion behaves, and how threads share a pattern's caches.

## Limits and defaults

Within the configured [memory budget](MEMORY_USAGE.md#the-memory-budget) (24 MiB
default), compilation and matching enforce these limits and thresholds.

### Compilation and program limits

- **Instruction caps and flattening.** Compilation caps instructions as RE2 does
  and charges each instruction as flattening emits it. A forward program that
  outgrows its two-thirds share fails to compile unless a specialized route
  can replace it, such as a [large literal set](#large-literal-sets), a compact
  class counter, or a Trino literal alternation or fixed-width matcher.
  A lazily compiled reverse program that does not fit its one-third share is
  dropped, and searches run without it. If a DFA fails to initialize, later
  searches do not retry building it.
- **Optional plans yielding to forward DFAs.** The following optional plans are
  kept only when their memory does not prevent the forward first-match or
  longest-match DFA from initializing:
  - Contained-literal searches of up to 64 bytes outside Trino.
  - Dot-star literal and byte-gap ordered-literal matchers.
  - The dense rows and skip table of a large literal set. At the trie root,
    a separate scan can skip bytes that start no literal. This scan requires
    room for both DFAs beside the set without the dense rows and skip table.
  - OnePass tables needed only for Java's or Trino's final-line end anchors.
  - The bit-parallel position automaton (which replaces the Pike NFA when the
    forward DFA cannot initialize or abandons a search, and replaces a DFA that
    thrashed across calls in boolean searches, for bounded, assertion-free,
    non-empty patterns).
  - Required-byte checks.
  - The literal searched behind a leading assertion is kept only when both
    forward DFAs keep their minimum memory beside it (leaving out start-byte
    tables), and a folded run that replaces that literal is kept only when both
    DFAs keep that minimum beside both.
- **Other forward plans** can reserve memory whenever they fit. These include
  scan plans, Trino's ordered-literal matcher and contained-literal search,
  and contained-literal searches longer than 64 bytes in the other regex
  languages.
- **Short-window literal search.** In every regex language, boolean search for a
  contained literal (`.*lit.*`) and its dot-star literal spans use
  `Slice.indexOf` on windows shorter than 64 bytes.

### Large literal sets

- **Dictionary compilation.** An eligible capture-free alternation of more than
  64 nonempty literals (such as a word dictionary) can compile as a
  [literal set](../../REGULATOR_DECISIONS.md#large-literal-alternations).
  Literal extraction has its own size, nesting, and work limits.
  - `TrinoRegexp` keeps only the set when it fits and compiles `english-10`
    (rebar's 43,029-word dictionary) from 2.63 MiB.
  - `Re2`, `JavaRegexp`, and `RustRegexp` keep the program whenever it fits the
    budget. With a 96 MiB budget, `english-10` retains about 14.7 MB, including
    the program and a literal set with a skip table. When the budget is too
    small for the program (below about 23.9 MiB for `english-10`), they can
    answer every operation from the set alone. A minimal no-match program
    still takes part of the forward share. The rest must first fit a temporary trie of all
    literals, then the set together with a list of literals that extend
    another literal.
    `english-10` compiles from 3.11 MiB — set by the temporary trie — and
    retains about 2.8 MB. RE2's longest-match mode and most case-insensitive
    literals always require the program.
- **Dense rows.** A large literal set keeps dense transition rows for states up
  to depth 3, reduced to a shallower depth if row entries would exceed 1 MiB or
  the set's memory budget, and omitted if no depth fits.
- **Skip table.** A large literal set whose literals all have at least 4 bytes
  builds a 1 KiB to 64 KiB skip table (before dense rows, where it fits the
  set's memory), omitted when more than a quarter of its hashes have distance
  zero. On searches of 64 bytes or more, it skips ahead in windows of at most 16
  bytes; trie walks may follow `4,096 + 2 * bytesPassed` edges (checked after
  each failed walk) before handing the rest of the search to the automaton.

### Dense all-match searches (match start set)

- `count`, `forEachMatch`, and Trino `extractAll`, `split`, and `replace` loops
  that run on the engine's matcher (never a pattern's dedicated count route, a
  Trino span matcher, or a caller's own `find()` loop) may switch dense matches
  to a
  [match start set](../../REGULATOR_DECISIONS.md#match-start-set-for-dense-all-match-searches).
- The match start set is a bitset of at most 1 MiB, with one bit per remaining
  byte position including the region end. The set, including its wrapper, must fit
  within half the reverse longest-match DFA's free memory. The pattern charges and
  reports it in `retainedSizeInBytes()` only while the operation holds it.
- The collecting many-match DFA borrows half the remaining free reverse DFA
  memory when created and builds all its states within that loan. Later
  operations can reuse the collecting DFA. The reverse longest-match DFA
  recalls the loan when it needs memory for its own states or when a pass
  fills the collecting DFA's cache. In the latter case, later operations
  skip the switch. An in-flight pass finishes on a retired
  collecting DFA; until GC finds that retired DFA unreachable, its loan stays
  counted and no new loan is made, bounding reverse memory to at most one
  retired loan beyond its share.

### Capture and fallback engines

- **BitState.** Programs with up to 32,767 output lists are eligible (upstream
  RE2 caps at 512 instructions), so the text limit rather than program size
  decides which spans BitState captures. Anchored BitState searches allow a
  visited bitmap up to 256 KiB (upstream RE2 caps at 256 Kibit); unanchored
  searches keep RE2's 256 Kibit bitmap. Compilation lowers BitState's text limit
  until its bitmap, capture slots, job stack, and objects fit within the forward
  share. A program with the rule of
  [Empty Assertions On Character Boundaries](../../REGULATOR_DECISIONS.md#empty-assertions-on-character-boundaries)
  is not eligible; OnePass or the Pike NFA captures it.
- **Bit-parallel position automaton.** Admits bounded, assertion-free, non-empty
  forward programs without an end anchor and with 1 to 512 byte positions.
  Each fan-in group tests every word of state. Together the groups must
  make at most 32 word tests per byte. The automaton hands a window
  around the earliest match end to another engine. BitState searches it only
  if the window fits BitState's text limit and its visited bitmap is at most
  8 KiB. Otherwise the Pike NFA searches it.
- **Capture NFA.** If the usual workspace exceeds the forward share, the NFA
  runs one or more bounded passes. Each tracks group zero and as many capture
  slots as fit. Together they report the same captures as a single pass.

### Native pointer-table segments

- With native access enabled, each DFA counts every pointer-table segment
  replaced by a reset, growth, or budget release until GC finds it unreachable,
  and allocates a new segment only while its counted superseded segments total
  at most twice the new segment's size. Above that limit, searches use Java
  object rows until the count drops.
- A DFA's counted native memory stays within 3x its newest segment. Only
  segments awaiting the JDK cleaner can push the memory it actually holds
  above that bound.

### Compile memory-limit lower bounds

When compilation fails with `RegexpCompileMemoryLimitException`, it reports a
proven lower bound on the required memory budget whenever one is known:

- When a bound is known, the message ends with `"the pattern needs a larger
  memory budget, at least N MiB"` or the equivalent in smaller units. It
  shows bytes below 1 KiB, rounds up to KiB through 1023 KiB, then rounds
  up to MiB. Without a bound it gives no estimate.
- `requiredMaxMemoryBytes()` returns the unrounded bound in bytes, or an empty
  `OptionalLong` when no bound beyond the rejected budget is proven or when no
  budget compiles the pattern.
- No budget below the unrounded bound compiles the pattern by any route it can
  take (including literal sets, compact class counters, and fixed-width
  matchers). When the failed check directly measures its need (flattened
  program, long prefix shift table, capture plan, or an `Re2Set`'s DFA), the
  unrounded bound is often the exact minimum budget that compiles; when the
  instruction limit stops compilation, it is derived from the minimum
  instructions the pattern must compile to.
- A larger budget may still be needed: later compilation steps can need more
  than the failed step, and DFAs may need more to search without cache resets.
- **`Re2Set` gap.** When an `Re2Set`'s program is rejected, the reported bound
  counts the program alone without the start-up reserve of its many-match DFA
  (room for 20 states sized without match IDs and a separate check for what
  a reset restores). Both checks must pass against the same memory, so a
  retry can need two or more times as much at any set size. A set whose program
  fits but whose DFA does not reports the exact least budget that builds it.
  Single compiled patterns have no such gap.
- Patterns that exceed the largest representable program on every route report
  that they are too large to compile at any memory budget.
