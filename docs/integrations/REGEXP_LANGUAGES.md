# Choosing a pattern language

Regulator provides a separate compiler for each pattern language. Choose the
compiler for the language your pattern was written for. Regulator never guesses
the language or falls back between compilers, and a pattern that compiles in two
languages does not necessarily match the same text in both.

All patterns and inputs are `io.airlift.slice.Slice` values with byte offsets;
see [Working with Slice inputs](../GETTING_STARTED.md#working-with-slice-inputs).
For matching methods, captures, rewrites, and multi-pattern matching, see the
[API guide](../reference/REGULATOR_API.md).

## Which compiler to use

| Compiler | Choose when | Language reference |
|---|---|---|
| `RustRegexp` | Patterns come from the Rust `regex` crate (string or byte mode), or you want Unicode classes and word boundaries by default | [Rust regular-expression language](../reference/languages/RUST_REGEXP.md) |
| `Re2` | Patterns use RE2 syntax (including many Go `regexp` patterns), or you need POSIX leftmost-longest matching, Latin-1 byte matching, or RE2 `\0`–`\9` rewrites | [RE2 pattern language](../reference/languages/RE2.md) |
| `JavaRegexp` | Patterns come from the regular subset of JDK 26's `java.util.regex.Pattern` | [Java regular-expression language](../reference/languages/JAVA_REGEXP.md) |
| `TrinoRegexp` | Patterns come from Trino SQL and you need its regex operations (`contains`, `count`, `position`, `extract`, `extractAll`, `split`, `replace`) | [Trino regular-expression language](../reference/languages/TRINO_REGEXP.md) |
| `TrinoLikePattern` | Patterns use Trino SQL `LIKE` wildcards (`%` and `_`, with an optional escape character) | [Trino SQL LIKE language](../reference/languages/TRINO_LIKE.md) |

`RustRegexp`, `Re2`, `JavaRegexp`, and `TrinoRegexp` compile onto Regulator's
shared bounded matching engines (DFA, OnePass, BitState, and NFA). Each can
select specialized matchers and scan plans. Latin-1 and longest-match RE2
patterns have no scan plan. `TrinoRegexp` tries its own literal and span
matchers first.
See the [engine map](../reference/ENGINE_MAP.md).

`TrinoLikePattern` parses SQL `LIKE` directly and runs its own wildcard
matcher. It has no captures, partial matches, replacements, or memory budget.
LIKE and regex can share code for literals, ordered literals, and literals
separated by gaps where the rules agree. See [Trino integration](TRINO.md).

## Semantic differences across regex languages

The table assumes default options unless stated otherwise. All four regex
compilers start with case-sensitive matching. `(?s)` lets `.` match line
terminators.

| Aspect | `RustRegexp` | `Re2` | `JavaRegexp` | `TrinoRegexp` |
|---|---|---|---|---|
| `\w`, `\d`, `\s` | Unicode by default (`\w` UTS #18, `\d` `Nd`, `\s` `White_Space`); ASCII with `(?-u)` (`\s` includes `\x0B`) | ASCII by default (`\s` excludes `\x0B`). In UTF-8, `(?i)\w` also matches the Kelvin sign (U+212A) and long s `ſ` | ASCII by default (`\s` includes `\x0B`); Unicode with `(?U)` | ASCII (`\s` includes `\x0B`). `(?i)[\w]` also matches the Kelvin sign (U+212A) and long s `ſ`, while `(?i)\w` does not |
| `\b` and `\B` | Unicode UTS #18 by default, ASCII with `(?-u)`; also `\<`, `\>`, `\b{start}`, `\b{end}`, `\b{start-half}`, `\b{end-half}` | ASCII `[0-9A-Za-z_]` always | Combining-aware ASCII by default; combining-aware Unicode with `(?U)` | `\p{Word}` (excludes Join_Control) plus `²`, `³`, `¹`, `¼`, `½`, `¾` |
| `$`, `^`, and line terminators | Text start/end only by default; `(?m)` uses `\n`, `(?mR)` uses `\r`, `\n` and `\r\n`; `(?m)^` matches at empty input and after a terminal newline | Text start/end by default in Perl mode; `(?m)` (and POSIX unless `setOneLine(true)`) uses `\n` only; `(?m)^` matches at empty input and after a terminal `\n` | `$` matches end or before one final line terminator (`\n`, `\r`, `\u0085`, `\u2028`, `\u2029`, `\r\n`; `\n` only with `(?d)`); `(?m)^` excludes end of input (fails on empty input) | `$` matches end or before one final `\n`; `(?m)` uses `\n` only; `(?m)^` matches at start of empty input and after an internal `\n`, not after a terminal `\n` |
| `.` without `(?s)` | Excludes `\n`, also `\r` with `(?R)` | Excludes `\n` | Excludes all Java line terminators, only `\n` with `(?d)` | Excludes `\n` |
| Case folding (`(?i)`) | Unicode 18.0 simple case folding (`CaseFolding.txt` C and S) by default; ASCII with `(?-u)` | Unicode 18.0 simple case folding (C and S) in UTF-8 mode; ASCII in Latin-1 mode | ASCII by default; JDK 26 Unicode simple case mappings and range closing characters with `(?u)` or `(?U)` | Unicode 18.0 full case folding (`CaseFolding.txt` C and F, multi-code-point folds such as `ß` and `ss`) |
| Match order and empty-match iteration | Leftmost-first. Skips empty matches at the previous match end and, in string mode, inside UTF-8 characters. Advances one code point after an empty match, one byte in byte mode | Leftmost-first, or leftmost-longest with `posix()` or `setLongestMatch(true)`. Allows an empty match at the previous match end or inside a UTF-8 character. Advances one code point after an empty match, one byte in Latin-1. See [empty-match options](../reference/languages/RE2.md#matching) | Leftmost-first; permits one empty match where the previous match ended and advances one UTF-8 code point (stops after an empty match at region end) | Leftmost-first; permits one empty match where the previous match ended and advances one UTF-8 code point (`position()` returns `-1` when starting past the last code point) |
| Malformed UTF-8 input | Unspecified in string mode. Byte mode accepts arbitrary bytes | In UTF-8, `.` and classes follow RE2 byte ranges (see below). `\C` matches any byte. Latin-1 treats each byte as a character | Unspecified (not validated; garbage in, garbage out) | Follows the shared engine's byte ranges. Unlike Joni, `[^/]` rejects a lone `FF` byte |
| Byte vs. character modes | UTF-8 string mode (default) or byte mode (`Options.bytes()`, where `(?-u:.)` matches a byte except LF and `.` still reads UTF-8) | UTF-8 mode (default; `\C` matches one byte in Perl mode unless `setAnyByteEscape(false)`) or Latin-1 byte mode (`Options.latin1()`) | UTF-8 character mode only (byte offsets) | UTF-8 character mode only (matcher uses byte offsets; `position()` uses one-based code points) |
| Notable syntax and API differences | `(?U)` swaps greed; `(?x)` ignores whitespace; any `u32` repeat count; no replacement API | `(?U)` swaps greed; no `(?x)`; repeat counts capped at 1,000; `\0`–`\9` rewrites | `(?U)` enables Unicode classes; `(?x)` comments mode; repeat counts capped at 1,000; no replacement API | `(?U)` throws `UNSUPPORTED_FLAG`; `(?x)` extended mode; `(?i)` scopes to end of enclosing group across `\|`; repeat counts capped at 1,000; `$1`/`${name}` and callback `replace` |

The compilers do not validate input text. In UTF-8 mode, RE2 and Trino
match the byte sequences compiled for each class. For example, `.` rejects a
lone `FF` byte but accepts `ED A0 80` (an encoded surrogate). See
[RE2 matching](../reference/languages/RE2.md#matching).

All four regular-expression compilers read Unicode 18.0 data from Regulator's
pinned database rather than the running JVM, so Unicode properties, word
boundaries, and case folding do not vary across JVMs; see
[Unicode data policy](UNICODE.md). Patterns must be valid UTF-8 in all five
compilers except `Re2` in Latin-1 mode.

## Linear-time contract

For a fixed pattern, each run of the shared matching engines takes time linear
in its input and uses bounded memory. A single API call can run the engine
several times.

- **All-match loops** such as `count`, repeated `find`, `forEachMatch`, and
  `replaceAll` restart from each match end (or one character past an empty
  match), so total time can be quadratic when each search reads far past its
  match (for example, `a+b|a` over a long run of `a`). RE2 and the Rust crate
  behave the same way.
- **RE2's opt-in `setUtf8EmptyMatchBoundaries(true)`** retries one byte past
  an empty match that splits a UTF-8 character. Repeated retries can make a
  single `find` call quadratic.
- **Rust string mode** also retries empty matches that split a character.
  With [ASCII `\B` or a pair of ASCII half boundaries](../reference/languages/RUST_REGEXP.md#when-one-search-can-take-quadratic-time),
  a single `find` call can take quadratic time.

For short inputs or one-off counts, iterating with a matcher can cost
less than `count`. The first count may initialize tables, and a count
without a specialized path creates a matcher on each call. Reusing a matcher
can avoid repeated workspace allocations.

See [Current execution contract](../reference/languages/UNSUPPORTED_FEATURES.md#current-execution-contract)
and [Memory usage](../reference/MEMORY_USAGE.md).

## Error contract

Invalid or unsupported regular-expression patterns throw `RegexpParseException`
(an `IllegalArgumentException`). Its `byteOffset()` is relative to the logical
pattern `Slice` when the parser knows the location, and `errorCode()`
distinguishes invalid syntax, invalid UTF-8 (`BAD_UTF8`), unsupported constructs
(`UNSUPPORTED_CONSTRUCT`), unsupported flags (`UNSUPPORTED_FLAG`), and parser
limits (`REPEAT_SIZE`, `PATTERN_TOO_LARGE`).

The parser distinguishes invalid syntax from features it recognizes but
cannot support, such as lookahead or backreferences. Rust reports
`UNSUPPORTED_CONSTRUCT` for the crate's `UnsupportedLookAround` and
`UnsupportedBackreference` errors (including `\1` with octal disabled).
See [Unsupported features](../reference/languages/UNSUPPORTED_FEATURES.md)
for the code each regex compiler throws per construct.

Compilation resource failures throw `RegexpCompileException`; exceeding the
configured memory budget throws its subclass
`RegexpCompileMemoryLimitException`. `TrinoLikePattern.compile` throws
`TrinoLikePatternSyntaxException` on invalid escape syntax or invalid UTF-8 in
the pattern.
