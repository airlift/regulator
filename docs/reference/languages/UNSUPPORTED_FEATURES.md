# Unsupported regular-expression features

Some constructs are valid in Java, Trino, PCRE, or other regex languages but
are not supported by Regulator. This page explains the execution contract,
which error code each regex compiler raises, why those constructs are absent,
and what adding support would require.

## Current execution contract

For a fixed pattern, each engine run takes time linear in its input and uses
bounded memory. One API call can run the engine several times.

Operations over every match, such as `count`,
repeated `find` calls, and replacement, repeat the search from each match end,
or one character past an empty match, so their total can be quadratic when
each search reads far past its match, as `a+b|a` does over a long run of `a`.
RE2 and the Rust crate behave the same way.

With RE2's opt-in `setUtf8EmptyMatchBoundaries(true)`, the engine runs again
one byte past an empty match that splits a UTF-8 character. Repeated retries
can make a single one-shot search or `RegexpMatcher.find()` call quadratic.

In Rust string mode, [ASCII `\B` or a pair of ASCII half boundaries](RUST_REGEXP.md#when-one-search-can-take-quadratic-time)
can also trigger enough retries to make a single `find` call quadratic.

`Re2`, `TrinoRegexp`, `JavaRegexp`, and `RustRegexp` reject recognized
unsupported constructs at compilation. They do not retry with another language
or silently switch to an engine with different resource guarantees.

## Error codes by construct and language

These examples use default options unless stated otherwise. For rejected
patterns the table gives `RegexpParseException.errorCode()`. Some compilers
accept the same spelling with another meaning.

| Construct | `RustRegexp` | `Re2` | `JavaRegexp` | `TrinoRegexp` |
|---|---|---|---|---|
| Backreferences (`\1`, `\k<name>`) | `UNSUPPORTED_CONSTRUCT` (`\0`–`\9` when octal is off); `BAD_ESCAPE` (`\k<name>`) | `BAD_ESCAPE` (`\1`–`\7` alone, `\8`, `\9`, `\k<name>`) | `UNSUPPORTED_CONSTRUCT` | `UNSUPPORTED_CONSTRUCT` (`\k<name>`, `\k'name'`, numeric references to groups already opened, up to 1,000); `BAD_ESCAPE` (`\1`–`\9` before the group opens) |
| Lookaround (`(?=...)`, `(?!...)`, `(?<=...)`, `(?<!...)`) | `UNSUPPORTED_CONSTRUCT` | `BAD_PERL_OP` | `UNSUPPORTED_CONSTRUCT` | `UNSUPPORTED_CONSTRUCT` |
| Atomic groups (`(?>...)`) | `BAD_PERL_OP` | `BAD_PERL_OP` | `UNSUPPORTED_CONSTRUCT` | `UNSUPPORTED_CONSTRUCT` |
| Possessive quantifiers (`*+`, `++`, `?+`, `{n,m}+`) | Stacked repetition (supported) | `BAD_REPEAT_OP` (Perl mode); stacked in POSIX mode | `UNSUPPORTED_CONSTRUCT` | `UNSUPPORTED_CONSTRUCT` (after a reluctant quantifier, `+` stacks instead, so `a*?+` means `(?:a*?)+`) |
| Previous-match boundary (`\G`) | `BAD_ESCAPE` | `BAD_ESCAPE` | `UNSUPPORTED_CONSTRUCT` | `UNSUPPORTED_CONSTRUCT` |
| Final-terminator boundary (`\Z`) | `BAD_ESCAPE` | `BAD_ESCAPE` | Supported | `UNSUPPORTED_CONSTRUCT` |
| Linebreak escape (`\R`) | `BAD_ESCAPE` | `BAD_ESCAPE` | `UNSUPPORTED_CONSTRUCT` | Literal `R` |
| Grapheme cluster (`\X`, `\b{g}`) | `BAD_ESCAPE` | `BAD_ESCAPE` (`\X`); `\b` + literal `{g}` | `UNSUPPORTED_CONSTRUCT` | Literal `X`; `\b` + literal `{g}` |
| Nullable repeated captures (`(a?)*`) | Supported | Supported | `UNSUPPORTED_CONSTRUCT` unless the maximum count is 1 | Supported (bounded behavior; see below) |
| Canonical equivalence (`(?c)`) | `BAD_PERL_OP` | `BAD_PERL_OP` | `UNSUPPORTED_CONSTRUCT` (`(?-c)` and `(?c-c)` accepted) | `BAD_PERL_OP` |
| Inline flags (`(?d)`, `(?u)`, `(?U)`) | `(?u)`/`(?U)` supported; `(?d)` `BAD_PERL_OP` | `(?U)` supported; `(?d)`/`(?u)` `BAD_PERL_OP` | Supported | `UNSUPPORTED_FLAG` |
| Lone surrogate escapes (`\uD800`, `\x{DC00}`) | `BAD_ESCAPE` | `\x{DC00}` supported in UTF-8 mode (`\u` gives `BAD_ESCAPE`) | `UNSUPPORTED_CONSTRUCT` (`\p{Cs}` still compiles) | `UNSUPPORTED_CONSTRUCT` |
| Non-ASCII byte escapes (`\x80`–`\xFF`, octal `\200`–`\377`) | `\x80`–`\xFF`: `BAD_UTF8` under `(?-u)` outside byte mode (supported otherwise); `\200`–`\377`: `UNSUPPORTED_CONSTRUCT` unless `setOctal(true)` | Supported | `\x80`–`\xFF` supported (U+0080–U+00FF); `\200`–`\377` is `UNSUPPORTED_CONSTRUCT` (Java octal uses `\0...`) | `UNSUPPORTED_CONSTRUCT` (braced `\x{80}`–`\x{FF}` supported) |
| Repetition counts above 1,000 | Supported up to `u32` max (bounded by memory budget; overflow `REPEAT_SIZE`) | `REPEAT_SIZE` | `REPEAT_SIZE` | `REPEAT_SIZE` |
| Empty class intersection (`[a&&]`) | Supported (empty set) | Literal `&` in class | Supported (JDK rule) | `UNSUPPORTED_CONSTRUCT` |
| Class as range endpoint (`[\d-a]`, `[a-\d]`, `[a-[b]]`) | `BAD_CHAR_RANGE` | Literal `-` for `[\d-a]` in Perl mode. `BAD_ESCAPE` for `[a-\d]`, `BAD_CHAR_RANGE` for `[a-[b]]` | `BAD_CHAR_RANGE` for `[a-\d]`; literal `-` for `[\d-a]` and `[a-[b]]` | `UNSUPPORTED_CONSTRUCT` |
| Malformed POSIX class (`[[:a:b:]]`) | Nested class `[:a:b:]` | `BAD_CHAR_RANGE` | Nested class `[:a:b:]` | `UNSUPPORTED_CONSTRUCT` |

Notes on specific cases:

- In `RustRegexp`, enabling `setOctal(true)` turns `\0`–`\777` into octal escapes
  and reports `\8` and `\9` as `BAD_ESCAPE` instead of `UNSUPPORTED_CONSTRUCT`.
- In RE2 POSIX mode, `[\d-a]` fails with `BAD_ESCAPE` because `\d` is disabled.
  With `setPerlClasses(true)`, the misplaced `-` gives `BAD_CHAR_RANGE`.
- In `Re2`, multi-digit `\10`–`\777` are octal escapes (up to `\377`
  in Latin-1). `setAnyByteEscape(false)` rejects `\C` with `BAD_ESCAPE`.
- In `RustRegexp`, exceeding `setNestLimit` or the capture limit throws
  `PATTERN_TOO_LARGE`, and a valid repetition count whose expansion exceeds the
  [memory budget](../MEMORY_USAGE.md#the-memory-budget) throws
  `RegexpCompileMemoryLimitException`.

## Why features are unsupported

| Feature | Current reason |
|---|---|
| Backreferences | A match depends on text captured earlier, not only on finite automaton state. General backreferences do not fit the current linear-time engine contract. |
| Lookaround | Some restricted assertions can be supported without backtracking, but complete Java or Trino semantics require additional assertion, capture, and context handling. |
| Atomic groups and possessive quantifiers | They mark a boundary past which a backtracking search drops the alternatives it saved inside the group. Regulator's compiled programs have no instruction for such a boundary. The DFA and NFA follow every alternative at once, and BitState, a bounded backtracker, saves pending alternatives on a stack but has no way to drop the ones saved inside a group. |
| `\G` | The assertion depends on mutable state from the preceding match operation, not only on the current input position. |
| `\R` | Java treats CRLF as one line break in `\R{2}` but can split it in `\R\R`. A character class alone cannot express both behaviors. |
| Java grapheme clusters | `\X` and `\b{g}` follow Unicode's grapheme cluster segmentation rules, a separate algorithm that no Regulator engine implements. |
| Nullable repeated captures | Java resets captures within repeated nullable groups according to rules not represented by the current capture program. |
| Canonical equivalence | Supporting canonical normalization equivalence requires a defined expansion, matching, and resource policy. |
| Raw byte and lone surrogate escapes | No UTF-8 text contains a lone surrogate, so a lone surrogate escape could match only malformed input. Java patterns represent Unicode code points, and Trino does not assign portable character semantics to raw byte escapes. Patterns must also be valid UTF-8 (outside RE2 Latin-1 mode), so a malformed byte cannot appear as literal pattern text either. |
| Repetition counts above 1,000 | The compiler limit bounds program expansion and follows RE2's implementation restriction. Rust patterns take any `u32` count, as the crate does, and the memory budget bounds their expansion. |

The limits have different causes. General backreferences conflict with the
engine model. Features such as `\R`, `\G`, restricted lookaround, and Java's
capture rules could be implemented, but require substantial implementation and
compatibility work for less commonly used cases.

## Supported syntax with a documented incompatibility

Some accepted Trino patterns have a documented result difference from Joni
rather than being rejected. In a capture-sensitive nullable loop, Joni's
backtracking engine can retain several capture histories and later reconsider a
different iteration path. Regulator stops an unbounded repetition after the
selected iteration makes no input progress and does not retain that backtracking
history.

For example, `(?:(a??)|b)*a` on `baa` produces successive group-zero matches
`ba` and `a` in Regulator, while Joni produces one `baa` match. This form remains
supported because Regulator's result is deterministic, bounded, and consistent
across its execution engines. This is a documented Joni incompatibility, not an
unsupported pattern. If real workloads require exact Joni behavior, a separate
capture-aware engine can be considered without weakening the shared linear-time
engine contract.

## Invalid syntax is different

Syntax outside the selected language generally gets a syntax error code.
For example, `\C` is a byte atom in RE2's Perl mode, an invalid escape in
Java (`BAD_ESCAPE`), and a literal `C` in Trino. Rust follows the crate's
error kinds for lookaround and, by default, numeric backreferences. Both
map to `UNSUPPORTED_CONSTRUCT`. Only `TrinoLikePattern` interprets `%` and
`_` as SQL `LIKE` wildcards.

See [Error contract](../../integrations/REGEXP_LANGUAGES.md#error-contract) for
exception types, error codes, and byte-offset reporting.

## How support could be added

Unsupported today does not mean ruled out permanently. A future proposal could:

1. Lower a regular subset of a construct into the existing tree and engine.
2. Add bounded assertion or capture machinery while preserving the current
   execution guarantees.
3. Introduce a separate, explicitly selected engine for patterns that require
   backtracking or different resource guarantees.

These options need a practical use case and clear correctness and performance
guarantees.

## Language references

- [Rust regular-expression language](RUST_REGEXP.md)
- [RE2 pattern language](RE2.md)
- [Java regular-expression language](JAVA_REGEXP.md)
- [Trino regular-expression language](TRINO_REGEXP.md)
- [Trino SQL LIKE language](TRINO_LIKE.md)
