# Rust regular-expression language

**Compiler:** `RustRegexp.compile(pattern)`

`RustRegexp` implements the pattern language of the Rust `regex` crate's
`Regex` type — and in [byte mode](#byte-mode), its `regex::bytes::Regex` type —
pinned at `regex` 1.13.1, `regex-syntax` 0.8.11, and `regex-automata` 0.4.18
(see [Language Authorities](../../../REGULATOR_DECISIONS.md#language-authorities)).
Patterns and inputs are `Slice` values with byte offsets
([Working with Slice inputs](../../GETTING_STARTED.md#working-with-slice-inputs)).
Patterns must be valid UTF-8 in both modes; an invalid pattern throws
`RegexpParseException` with `BAD_UTF8`.

```java
RustRegexp regexp = RustRegexp.compile(
        Slices.utf8Slice("(?<key>[a-z]+)=(?<value>\\w+)"));
RegexpMatcher matcher = regexp.matcher(Slices.utf8Slice("name=Renée"));
if (matcher.find()) {
    Slice value = matcher.group("value");
}
```

`RustRegexp` provides the shared matching, capture, and iteration APIs
([Matching APIs](../REGULATOR_API.md#matching-apis)) and has no replacement
methods. Use `RustRegexp.parse(pattern, options)` to validate syntax and read
capture metadata without compiling
([Pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata));
all syntax options — including byte mode and `setNestLimit` — apply to `parse`.
`FilteredRustRegexp` prefilters collections of Rust patterns (in either mode)
using simple case folding; a raw byte above `0x7F` in byte mode (such as
`(?-u:\xFF)`) produces no atom, so `(?-u:\xC3\x89)xyz` requires only `xyz`
([Filtered collections](../REGULATOR_API.md#filtered-collections)).

## Matching

Matching is leftmost-first, as the crate documents it. Where the pinned crate's
HIR constructors depart from leftmost-first on a shared variable-length prefix,
Regulator follows leftmost-first; see
[Differences from the Rust regex crate](#differences-from-the-rust-regex-crate).

- **Empty matches.** Outside byte mode, a search never reports an empty match
  that splits a UTF-8 character. An empty pattern on `é` matches at byte
  offsets 0 and 2, and anchored `lookingAt` or `matches` at a mid-character
  offset fails. Successive `find()` calls, `count`, and `forEachMatch` skip an
  empty match ending where the previous match ended (as the crate's `find_iter`
  does), so `a*` on `a` yields only `a`.
- **Anchors and line terminators.** `^` and `$` match text start and end by
  default, and `\A` and `\z` always do. With multiline mode (`(?m)`), `^` and
  `$` match line boundaries separated by `\n` (`^` matches at start of empty
  input and after a terminal `\n`). In `(?mR)` mode, `\r`, `\n` and `\r\n` each
  count as one terminator, so neither anchor matches inside `\r\n`. Without
  `(?s)`, `.` excludes `\n` and, with `(?R)`, also `\r`.
- **Case folding.** Case-insensitive matching (`(?i)`) uses Unicode 18.0 simple
  case folding (`CaseFolding.txt` statuses C and S) by default, and ASCII case
  folding when Unicode mode is off (`(?-u)`).
- **Ranges and matcher regions.** Both range overloads (`find(input, start, end)`,
  etc.) and `matcher.reset(input, start, end)` search `[start, end)` while
  keeping the whole `Slice` as assertion context, as the crate's `Input::range`
  does. `\bb` therefore does not match `b` in `[1, 2)` of `ab`.
- **Malformed UTF-8 input.** Outside byte mode, inputs are not validated,
  because `regex::Regex` accepts only valid UTF-8. Matching malformed UTF-8
  produces unspecified results; use [byte mode](#byte-mode) or validate the
  input first if it may contain malformed bytes.

Unicode `\b` and `\B`, start/end/half word boundaries, and CRLF multiline
anchors can run on the DFA and OnePass engines over valid UTF-8 (including
non-ASCII text such as Cyrillic, Greek, and accented characters). The crate's
lazy DFA gives up on non-ASCII bytes for Unicode word assertions. Regulator's
DFA uses the lead byte when it determines the word class and otherwise decodes
the text. If malformed UTF-8 forces the DFA to quit, the search reruns on
OnePass, BitState or the NFA.

### Empty assertions inside characters

Outside byte mode, ASCII `\B` (`(?-u:\B)` or `\B` with `setUnicode(false)`)
and the ASCII half-boundary pair `(?-u:\b{start-half}\b{end-half})` can hold
inside a multibyte UTF-8 character while failing at the boundaries around it.
The `regex` crate skips such an empty match and searches again one byte past
its previous search start, so on repeated `a☃` a single crate `find` of
`(?-u:\B)|.+z` can rescan the rest of the text for `.+z` repeatedly and take
quadratic time. Regulator keeps
[these assertions on character boundaries](../../../REGULATOR_DECISIONS.md#empty-assertions-on-character-boundaries):
ASCII `\B`, and the ASCII non-word side after the position that
`\b{end-half}`, `\b{end}` and `\>` read, hold before a continuation byte only
at the start or end of the text. Every Regulator search stays linear. The
default Unicode `\B` and `\b` never match inside a character, and byte mode
reports such matches.

On valid UTF-8 this changes one result, as a fix: a failed `find(int)` leaves
the next `find()` searching from the start of the input, because `find(int)`
[resets the matcher](../REGULATOR_API.md#findint-and-post-failure-state). For `(?-u:\B)` on `aaéa`, `find(2)` fails and the next `find()` returns `1-1`.
Before, the skipped empty match inside `é` moved the retry position, and that
`find()` found nothing.

Results on malformed input are not specified. Currently, no match ends before
a stray continuation byte through one of these assertions: `é(?-u:\B)` does
not match `é` followed by the stray byte `80`, and `a(?-u:\b{end})` does not
match `a` followed by it, while byte mode matches both. The rule gives such a
pattern's DFA at most one more byte class than in byte mode.

### Byte mode

`RustRegexp.Options.bytes()`, or `setBytes(true)`, compiles the pattern as
`regex::bytes::Regex`, which matches arbitrary bytes. Results match the crate
on every input, including malformed UTF-8, apart from the differences listed in
[Differences from the Rust regex crate](#differences-from-the-rust-regex-crate):

- Without Unicode mode (`(?-u)`), `.`, negated classes, `\W`, `\D`, `\S`, and
  `\x80`–`\xFF` match single bytes: `(?-u:.)` matches `0xFF`, and `(?-u:\xFF)`
  matches only that byte. Outside a class, non-ASCII literals, braced or Unicode
  escapes such as `\x{E9}`, and enabled octal escapes keep their UTF-8 encoding.
  A non-ASCII character inside a class and any Unicode property still fail.
- In Unicode mode (`(?u)`), constructs match only valid UTF-8: `.` and `[^a]`
  never match a malformed byte, and `\xFF` is U+00FF.
- After an empty match, iteration advances one byte. Empty matches can split
  a UTF-8 character, and `lookingAt` and `matches` may start inside one. An
  empty pattern on `é` matches at byte offsets 0, 1, and 2.
  Iteration still skips an empty match ending where the previous match ended.
- Unicode word boundaries decode the character on each side and treat a side
  that does not decode as non-word. `\B` requires each present side to decode,
  so it never matches inside a character. `\b{start-half}` requires the side
  before the position to be non-word and `\b{end-half}` the side after it, and
  each requires that side to decode if present. Missing sides at text edges
  count as valid and non-word. The character before a position is decoded from
  the nearest non-continuation byte within four bytes before the position,
  ignoring stray continuation bytes after it, so in `a\x80` `\b` matches at
  offset 2, and in `a\x80b` `\B` matches at offset 2.

## Supported constructs

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, and character classes |
| Composition | Concatenation and ordered alternation with `\|` |
| Repetition | Greedy and lazy `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}`, with any `u32` count the crate accepts |
| Groups | Numbered captures, `(?P<name>...)`, `(?<name>...)`, and noncapturing `(?:...)` groups, with the crate's capture-name rules |
| Anchors | `\A`, `\z`, `^`, and `$`, with multiline and CRLF modes |
| Boundaries | `\b`, `\B`, `\<`, `\>`, `\b{start}`, `\b{end}`, `\b{start-half}`, and `\b{end-half}`, in Unicode and ASCII forms |
| Character classes | Nested classes, ranges, negation, union, intersection `&&`, difference `--`, symmetric difference `~~`, and `[[:alpha:]]`-style ASCII classes |
| Predefined classes | Unicode `\d`, `\s`, and `\w` by default; ASCII forms when Unicode mode is off |
| Unicode properties | `\pL`, `\p{Greek}`, `\p{sc=Greek}`, `\p{sc:Greek}`, and `\p{sc!=Greek}`, with the crate's names and loose matching |
| Escapes | `\x`, `\u`, and `\U` in fixed and braced forms, `\a`, `\f`, `\t`, `\n`, `\r`, `\v`, escaped metacharacters, and octal escapes when enabled |
| Inline flags | `i`, `m`, `s`, `R`, `U`, `u`, and `x`, including scoped and negated forms |

- **Non-Unicode mode (`(?-u)`).** Outside [byte mode](#byte-mode), any construct
  that could match part of a UTF-8 character (`(?-u:.)`, `(?-u:\xFF)`, negated
  ASCII classes) fails with `BAD_UTF8`, as `regex::Regex` does. Unicode literals
  remain UTF-8 literals, and Unicode properties fail with `BAD_CHAR_CLASS`.
- **Octal escapes.** Without `setOctal(true)`, any escaped digit (`\0`–`\9`) is
  a backreference and fails with `UNSUPPORTED_CONSTRUCT`. With `setOctal(true)`,
  `\0`–`\777` are code points of up to three octal digits, and `\8` and `\9` are
  unrecognized escapes (`BAD_ESCAPE`).
- **Repetition counts.** Counts above 1,000 and nested counts whose product
  exceeds 1,000 are accepted up to `u32` max (overflow throws `REPEAT_SIZE`),
  bounded during compilation by the
  [memory budget](../MEMORY_USAGE.md#the-memory-budget).
- **Nest limit.** `setNestLimit` bounds the depth of groups, repetitions,
  alternations, concatenations, and classes as the crate counts it (so `ab`
  needs a limit of 1). Any non-negative value is accepted; exceeding it throws
  `PATTERN_TOO_LARGE`.

## Unicode

Unicode `\d` is `Decimal_Number`, `\s` is `White_Space`, and `\w` and Unicode
word boundaries use the UTS #18 word characters. With `(?-u)`, `\d`, `\s`
(including `\x0B`), `\w`, and word boundaries use ASCII definitions.
Case-insensitive matching uses simple case folding (`CaseFolding.txt` statuses C
and S).

All Unicode properties, classes, word boundaries, and case folding come from
Regulator's pinned Unicode 18.0 database, so results are identical on every JVM;
see [Unicode data policy](../../integrations/UNICODE.md).

### Unicode properties

Every property family the crate supports is supported:

- general categories, including `Any`, `ASCII`, and `Assigned`
- scripts and `Script_Extensions`
- `Age` (cumulative: matches characters assigned in the given version or earlier)
- `Grapheme_Cluster_Break`, `Word_Break`, and `Sentence_Break`
- the binary properties of `PropList.txt`, `DerivedCoreProperties.txt`, and
  `emoji-data.txt`, plus `Bidi_Mirrored`

Property and value names follow the crate's lookup order, loose matching, and
error reporting, with names that `RustUnicodePropertyTables` builds from the
property and value aliases in Regulator's Unicode 18.0 database using the
crate's naming rules. A value the crate names that has no characters, such as
`Surrogate` or `Unknown`, fails with the crate's value-not-found error
(`BAD_CHAR_RANGE`). Because the crate's tables are Unicode 16.0 and Regulator's
database is Unicode 18.0, names and changes introduced after 16.0 follow Unicode
18.0; see
[Differences from the Rust regex crate](#differences-from-the-rust-regex-crate).

## Compilation options

`RustRegexp.Options.defaults()` creates mutable, chainable options for UTF-8
string mode (`regex::RegexBuilder`). `RustRegexp.Options.bytes()` selects
byte mode and leaves Unicode enabled. For thread safety and option
snapshotting, see
[Compiled patterns](../REGULATOR_API.md#compiled-patterns).

| Method | Default | Effect |
|---|---|---|
| `setCaseInsensitive(boolean)` | `false` | Enables case-insensitive matching (`i`; crate `case_insensitive`) |
| `setMultiline(boolean)` | `false` | Lets `^` and `$` match line boundaries (`m`; crate `multi_line`) |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match `\n` and `\r` (`s`; crate `dot_matches_new_line`) |
| `setCrlf(boolean)` | `false` | Recognizes `\r`, `\n` and `\r\n` in multiline mode and excludes `\r` from `.` unless `s` is set (`R`; crate `crlf`) |
| `setSwapGreed(boolean)` | `false` | Swaps greedy and lazy quantifiers (`U`; crate `swap_greed`) |
| `setComments(boolean)` | `false` | Ignores whitespace and `#` comments (`x`; crate `ignore_whitespace`) |
| `setUnicode(boolean)` | `true` | Enables Unicode character classes and case folding (`u`; crate `unicode`) |
| `setOctal(boolean)` | `false` | Enables octal escapes up to 3 digits (`octal`) |
| `setBytes(boolean)` | `false` | Enables [byte mode](#byte-mode) (`true` in `bytes()`; `regex::bytes::RegexBuilder`) |
| `setNestLimit(int)` | `250` | Maximum syntax nesting depth, must be `>= 0` (`nest_limit`) |
| `setMaxMemory(long)` | 24 MiB | Sets the positive [memory budget](../MEMORY_USAGE.md#the-memory-budget) in bytes (replaces crate `size_limit` and `dfa_size_limit`) |
| `setByteFrequencies(ByteFrequencies)` | `uniform()` | Sets the [byte distribution](../REGULATOR_API.md#byte-frequencies) for literal probe selection |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](../REGULATOR_API.md#generated-bytecode) ([binding](../REGULATOR_API.md#binding-a-compiled-pattern)) |

See [Shared regex options](../REGULATOR_API.md#shared-regex-options) for the
three engine options. Byte frequencies and generated bytecode can change
performance without changing match results.

The crate's default 10 MiB `size_limit` rejects `\w{1000}`. Regulator uses
its [memory budget](../MEMORY_USAGE.md#the-memory-budget) instead. It normally
charges repetitions as written out and rejects most oversized expansions
before building them. An expansion that does not fit throws
`RegexpCompileMemoryLimitException` (so
`(?:a{1000}){1000}` fails at the default budget). If the whole pattern is
a long run of one large class, a group around it, or a long repeat of a group
around the class, as in `\w{1000}`, `(\w{1000})` or `(\w){1000}`, a class
counter of about 116 KB can replace the expanded program. Regulator can also
reject patterns the crate accepts. At the default 24 MiB budget it rejects
`\w{n}x` for `n` from 124 (just over 24 MiB) to 209
(the crate's max, needing about 41 MiB), and `(?:\w+\s){122}` (just over 24 MiB).

## Unsupported features

The following crate features are not offered:

- the crate's replacement syntax
- the `line_terminator` setting (see [Matching](#matching) for the LF and
  CRLF rules)
- the `size_limit` estimate (replaced by `setMaxMemory`)

Except for the Unicode differences below, syntax rejected by the crate also
fails here. A pattern the crate rejects only for its size can still compile
here (see [Compilation options](#compilation-options)).

For syntax errors, `RegexpParseException` names the crate's error kind (such as
`UnsupportedLookAround`). Its `byteOffset()` is the start of the crate's error
span, and `errorCode()` maps the kind to the closest Regulator code. Invalid
UTF-8 fails before syntax parsing, at the first invalid byte.

- `UNSUPPORTED_CONSTRUCT` — lookaround (`UnsupportedLookAround`) and
  backreferences when octal is off (`UnsupportedBackreference`)
- `BAD_PERL_OP` — atomic groups `(?>...)`, unrecognized or duplicate flags,
  repeated or dangling flag negation (an unfinished `(?i` gives `MISSING_PAREN`)
- `BAD_ESCAPE` — unrecognized escapes (`\G`, `\Z`, `\R`, `\X`, `\k<name>`,
  `\b{g}`), invalid hex or lone surrogate escapes (`\uD800`)
- `BAD_UTF8` — invalid UTF-8 in the pattern, or non-Unicode constructs that can
  match partial UTF-8 bytes outside byte mode
- `BAD_CHAR_CLASS` — Unicode properties and non-ASCII class literals when
  Unicode is off
- `BAD_CHAR_RANGE` — unknown property names or values, invalid ranges
- `MISSING_PAREN` / `UNEXPECTED_PAREN` / `MISSING_BRACKET` / `BAD_NAMED_CAPTURE`
  / `REPEAT_ARGUMENT` / `REPEAT_SIZE` — syntax and `u32` count overflow errors
- `PATTERN_TOO_LARGE` — `setNestLimit` or capture limit exceeded

Exceeding the memory budget throws `RegexpCompileMemoryLimitException`. There is
no fallback to another language. See
[Unsupported regular-expression features](UNSUPPORTED_FEATURES.md) for the
cross-language error matrix and policy.

## Differences from the Rust regex crate

Results match the pinned crate (`regex` 1.13.1 / `regex-syntax` 0.8.11 /
`regex-automata` 0.4.18) on valid UTF-8 input — and in byte mode on arbitrary
bytes — for patterns both accept, subject to the differences below:

1. **Unicode 18.0 vs. 16.0.** Regulator uses Unicode 18.0 data while the pinned
   crate uses Unicode 16.0. Names added after 16.0 (such as `\p{Age=17.0}` and
   the script `Jurchen`) compile in Regulator and fail in the crate. Characters
   assigned or reclassified after 16.0 (such as U+0295, changed from `Ll` to
   `Lo` in 17.0) follow Unicode 18.0, including in case-insensitive matching.
2. **Alternation with a shared variable-length prefix.** Regulator follows the
   documented leftmost-first rule: `a*a|a*b` on `ab` matches `a`. The pinned
   crate's HIR constructors lift the shared prefix out (`a*(?:a|b)`) and match
   `ab` (tracked upstream as `rust-lang/regex#1400`). See
   [Rust Frontend](../../../REGULATOR_DECISIONS.md#rust-frontend).
3. **Memory budget vs. `size_limit`.** Regulator uses its 24 MiB default
   [memory budget](../MEMORY_USAGE.md#the-memory-budget) instead of the crate's
   10 MiB `size_limit` and 2 MiB `dfa_size_limit`, so the two limits accept and
   reject different large patterns. For example, `\w{1000}` compiles here,
   while `\w{124}x` and `(?:\w+\s){122}` compile in the crate but need more
   than 24 MiB here.
4. **Omitted crate APIs.** Regulator does not offer the crate's replacement
   syntax or `line_terminator` option.
