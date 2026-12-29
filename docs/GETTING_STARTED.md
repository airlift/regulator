# Getting started

This guide walks through adding Regulator to a project, matching UTF-8 `Slice`
inputs, extracting captures, handling pattern errors, and configuring optional
JVM flags.

## Adding the dependency

Regulator requires Java 25 or newer. Add `io.airlift:regulator` to your Maven
build:

```xml
<dependency>
    <groupId>io.airlift</groupId>
    <artifactId>regulator</artifactId>
    <version>2.3</version>
</dependency>
```

Runtime dependencies are `io.airlift:slice` and `io.airlift:classfile`. The
classfile library is loaded only when a pattern is compiled with generated
bytecode enabled.

## Working with Slice inputs

Patterns and inputs are `io.airlift.slice.Slice` values; there are no `String`
or `CharSequence` overloads. The Trino batch methods read a column as its
values slice, offsets, and validity bits
([Batch matching](reference/REGULATOR_API.md#batch-matching)).

- **Match and capture spans use byte offsets** from the start of the logical
  `Slice`. These differ from UTF-16 `String` indexes and backing-array offsets.
  `TrinoRegexp.position` uses one-based code-point positions, as in Trino.
- **Captures are zero-copy views** of the input `Slice`. They retain the input's
  backing storage and reflect later mutations to it; do not mutate an input
  `Slice` while matching it.
- **String conversion is explicit.** Encoding with `Slices.utf8Slice(str)` and
  decoding with `Slice.toStringUtf8()` can allocate and scan the entire value.
  Convert once at the boundary when possible.
- **Compilation copies the pattern bytes it needs**, so mutating the pattern
  `Slice` after `compile` cannot affect the compiled pattern.

## Compiling and thread safety

Compile a pattern once and reuse it. Every compiled pattern (`RustRegexp`,
`Re2`, `JavaRegexp`, `TrinoRegexp`, and `TrinoLikePattern`) is immutable,
thread-safe, and does not need to be closed:

- **Share compiled patterns across threads.** A compiled regex owns its lazy
  DFA caches and the pool of capture workspaces for one-shot searches. Searches
  can read a warm cache and borrow workspaces without locking. Updating the DFA
  cache can take a lock. The caches and pool are eligible for garbage
  collection with the pattern.
- **Give each thread its own matcher.** `RegexpMatcher` and `TrinoRegexpMatcher`
  hold mutable state and reusable execution workspaces, so they are not
  thread-safe. Reuse a matcher across inputs on the same thread with
  `reset(input)`.
- **`Options` builders are mutable and not thread-safe.** `compile` snapshots
  their current values.
- **`MatchResult` is immutable** and safe to share across threads as long as the
  input `Slice` is not mutated.

## Matching, counting, captures, and iteration

`RustRegexp`, `Re2`, and `JavaRegexp` share the matching API below.
(`TrinoRegexp` provides Trino SQL operations such as `contains`, `count`,
`extract`, `extractAll`, `position`, `split`, and `replace`; `TrinoLikePattern`
provides `matches`.)

### Finding, full matches, and counting

Call boolean and count methods directly on the compiled pattern:

```java
import io.airlift.regulator.MatchResult;
import io.airlift.regulator.Re2;
import io.airlift.regulator.RegexpMatcher;
import io.airlift.slice.Slice;

import static io.airlift.slice.Slices.utf8Slice;

Re2 pattern = Re2.compile(utf8Slice("[a-z]+=[0-9]+"));
Slice input = utf8Slice("user=1 count=42");

boolean anywhere = pattern.find(input);       // true: matches anywhere
boolean atStart = pattern.lookingAt(input);   // true: matches at byte 0
boolean whole = pattern.matches(input);       // false: must match entire Slice
long total = pattern.count(input);            // 2: non-overlapping matches
```

Range overloads (`find(input, start, end)`, `lookingAt(input, start, end)`, and
`matches(input, start, end)`) search `[start, end)` while retaining the complete
`Slice` as assertion context. `count(input)` takes the whole `Slice`.

### Captures and named groups

Use `findResult`, `lookingAtResult`, or `matchesResult` for an immutable
`MatchResult` of a single match (or `null` when nothing matches):

```java
Re2 kv = Re2.compile(utf8Slice("(?<key>[a-z]+)=(?<value>[0-9]+)"));
MatchResult match = kv.findResult(utf8Slice("user=1 count=42"));
if (match != null) {
    Slice key = match.groupSlice("key");       // zero-copy view ("user")
    int value = match.parseInt(2);             // 1 (group 1 is "key", group 2 is "value")
    String keyText = match.groupUtf8("key");   // explicit UTF-8 decode when needed
    int startByte = match.start();             // 0
    int endByte = match.end();                 // 6
}
```

Unmatched optional groups return `null` from `groupSlice` and `groupUtf8`, and
`-1` from `start(group)`, `end(group)`, and `length(group)`.

To reuse a capture buffer, pass a caller-owned `int[]` to
`findInto(input, groups)`, `lookingAtInto`, or `matchesInto`. Each pair holds
a start byte offset and an exclusive end offset. Use length
`2 * (pattern.capturingGroupCount() + 1)` for the whole match (group zero) and
all captures. A shorter array must have even length and room for at least
group zero. It receives as many leading groups as fit.

### Iterating matches

Use `RegexpMatcher` to iterate non-overlapping matches with captures, and call
`reset(input)` to reuse its capture buffer and workspaces across inputs:

```java
RegexpMatcher matcher = kv.matcher(utf8Slice("user=1 count=42"));
while (matcher.find()) {
    Slice key = matcher.group("key");
    Slice value = matcher.group("value");
}

matcher.reset(utf8Slice("retries=3"));
while (matcher.find()) {
    Slice key = matcher.group("key");
}
```

When you need only `[start, end)` byte offsets, use `forEachMatch` (available on
`RustRegexp`, `Re2`, `JavaRegexp`, and `TrinoRegexp`). Return `false` to stop
early, and do not mutate the input until `forEachMatch` returns:

```java
kv.forEachMatch(utf8Slice("user=1 count=42"), (start, end) -> {
    // process [start, end)
    return true;
});
```

## Invalid and unsupported patterns

The four regex compilers (`RustRegexp`, `Re2`, `JavaRegexp`, and `TrinoRegexp`)
report pattern errors with two exception families:

- **`RegexpParseException`** (extends `IllegalArgumentException`): thrown for
  invalid syntax, invalid UTF-8 (except in RE2 Latin-1 mode), unsupported
  flags, and constructs such as backreferences or lookaround. Call
  `errorCode()` for the `RegexpParseErrorCode` category (such as
  `UNSUPPORTED_CONSTRUCT`, `UNSUPPORTED_FLAG`, or `BAD_UTF8`) and `byteOffset()`
  for the byte offset in the logical pattern `Slice` (`-1` if unavailable).
- **`RegexpCompileException`** (extends `RuntimeException`): thrown when a valid
  pattern cannot be compiled. Exceeding the
  [memory budget](reference/MEMORY_USAGE.md#the-memory-budget) during compilation
  (24 MiB by default, configurable via `setMaxMemory`) throws its subclass
  **`RegexpCompileMemoryLimitException`**, whose `requiredMaxMemoryBytes()`
  returns an `OptionalLong` lower bound in bytes when compilation proves one.

Call `parse(pattern)` or `parse(pattern, options)` on any of the four regex
compilers to validate syntax and get `PatternInfo` (capture counts and group
names) without compiling an engine or checking compilation memory limits.

For SQL `LIKE`, `TrinoLikePattern.compile` throws
**`TrinoLikePatternSyntaxException`** (extends `IllegalArgumentException`, with
`byteOffset()`) on invalid escape syntax or invalid UTF-8 in the pattern.
`TrinoLikePattern` has no public `parse` method and no memory budget.

## Choosing a compiler

Use the compiler for your pattern's language: `RustRegexp` for the Rust `regex`
crate (Unicode-aware by default), `Re2` for RE2, `JavaRegexp` for the regular
subset of Java `Pattern`, `TrinoRegexp` for Trino SQL regex functions, and
`TrinoLikePattern` for Trino SQL `LIKE`. Regulator never guesses or falls back
between languages, and the same pattern text can mean different things in two
languages. See [Pattern languages](integrations/REGEXP_LANGUAGES.md).

## Runtime flags

Regulator works without special JVM flags. Two optional flags enable faster
paths without changing syntax, matching semantics, capture boundaries, or
failure behavior, and can be enabled independently:

```text
--add-modules jdk.incubator.vector
--enable-native-access=ALL-UNNAMED
```

- **Vector API (`--add-modules jdk.incubator.vector`)** enables vectorized
  candidate scanning on eligible long searches when the JVM's preferred byte
  vector holds 16 to 64 bytes. Without the module, or on a JVM outside that
  16-to-64-byte range (such as with `-XX:MaxVectorSize=8`), Regulator uses
  scalar or SWAR (word-at-a-time) scanners.
- **Native access (`--enable-native-access=ALL-UNNAMED`)** lets eligible DFA
  searches keep an optional pointer table of DFA transitions in native memory
  via the JDK's Foreign Function & Memory API. The table can grow within the
  DFA budget. The other transition tables stay on the Java heap.
  - This uses native memory storage only — there is **no JNI and no native
    code** — and the public API **never exposes native pointers**. Patterns,
    inputs, captures, and results remain Java and `Slice` data.
  - Without native access, Regulator uses a Java array for the pointer table.
    This avoids native-access warnings and initialization failures.
  - Both tables avoid following Java object references for DFA rows and decoding
    compressed references (compressed oops) per transition. A transition to
    another row stores its address in native memory or its byte offset in the
    Java array. The JVM adds the offset to the array base to address the row.
  - The benefit depends on the pattern, input, and matching engine. Native
    access mainly helps DFA-heavy operations. SQL `LIKE` shares some literal
    matchers with the regex engines but has its own parser, planner, and
    wildcard matcher and does not use the regex DFA.

Enable both flags in production when possible. The
[interactive benchmark report](https://airlift.github.io/regulator/benchmarks/)
shows Regulator results with the Vector API enabled, separately for native
access and pure Java (which uses the Java-array table when eligible). See the
[FAQ](FAQ.md#should-i-enable-the-vector-api-or-native-access) for measured
differences.

## Generated bytecode

All five compilers accept `setGenerateBytecode(true)` in their `Options` (off by
default) to compile an eligible pattern into a dedicated hidden JVM class.
Ineligible patterns compile normally, and results never change;
`usesGeneratedBytecode()` reports whether a class was generated:

```java
Re2 pattern = Re2.compile(
        utf8Slice("https?://([^/]+)/"),
        Re2.Options.defaults().setGenerateBytecode(true));
boolean generated = pattern.usesGeneratedBytecode();
```

To realize the speedup, bind the compiled pattern as a constant so the JIT can
inline its generated code; see
[Binding a compiled pattern](reference/REGULATOR_API.md#binding-a-compiled-pattern).

## Where to go next

- [Pattern languages](integrations/REGEXP_LANGUAGES.md): compare compilers and
  open each language reference.
- [API guide](reference/REGULATOR_API.md): regions, rewrites, multi-pattern
  matching (`Re2Set` and filtered collections), and options.
- [Memory usage](reference/MEMORY_USAGE.md): memory budgets, retained sizes, and
  how threads share caches.
- [Unsupported features](reference/languages/UNSUPPORTED_FEATURES.md):
  linear-time contract and omitted backtracking constructs.
- [FAQ](FAQ.md) and [Why Regulator is fast](WHY_FAST.md): trade-offs and
  performance mechanisms.
