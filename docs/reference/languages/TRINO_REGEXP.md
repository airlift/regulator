# Trino regular-expression language

**Compiler:** `TrinoRegexp.compile(pattern)`

`TrinoRegexp` implements a regular subset of Trino's
regular-expression language. Trino uses a fork of Joni's Java-syntax language
(`io.airlift:joni:2.1.5.3`), so its syntax and behavior differ from both stock
Joni and Java `Pattern` (see
[Language Authorities](../../../REGULATOR_DECISIONS.md#language-authorities)).
Where pinned and modern Joni disagree, Regulator keeps behavior Trino
intends. For bugs, it follows the rule modern Joni and Oniguruma settled on.
Regulator avoids pinned Joni's compile and search defects even when modern
Joni still has them. See
[Differences from Joni](#differences-from-joni).

Patterns, inputs, and text results are UTF-8 `Slice` values
([Working with Slice inputs](../../GETTING_STARTED.md#working-with-slice-inputs)).
Patterns must be valid UTF-8; an invalid pattern throws `RegexpParseException`
with `BAD_UTF8` at its first invalid byte.

```java
TrinoRegexp regexp = TrinoRegexp.compile(Slices.utf8Slice("([a-z]+)=([0-9]+)"));
Slice input = Slices.utf8Slice("key=42");
boolean containsMatch = regexp.contains(input);
Slice value = regexp.extract(input, 2);
```

Use `TrinoRegexp.parse(pattern)` (or `parse(pattern, options)`) to validate
syntax and read capture metadata without compiling
([Pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata)).
`FilteredTrinoRegexp` selects candidate patterns by their required literal
atoms. It canonicalizes atoms and text with Trino's full case folding, so
`(?i)strasse` keeps the atom `strasse` and remains a candidate for `straße`
([Filtered collections](../REGULATOR_API.md#filtered-collections);
[Language-Specific Filtered Collections](../../../REGULATOR_DECISIONS.md#language-specific-filtered-collections)).
Its `firstMatchResult` returns the first match of the first matching pattern in
ID order, with every capturing group, or `null` if none matches. It throws
`IllegalStateException` if the collection could not build its atom search.

## Matching

- **Match order.** Matching is leftmost-first.
- **Empty matches.** `TrinoRegexpMatcher.find()` and `TrinoRegexp`'s `count`,
  `forEachMatch`, `extractAll`, `split`, and `replace` include empty matches.
  They permit one empty match where a nonempty match ended and advance by
  one UTF-8 code point after an empty match. A terminal empty match can occur
  once.
- **Anchors and line terminators.** Without `(?m)`, `^` matches input start and
  `$` matches input end or before one final LF (`\n`). `\A` and `\z` always
  match input start and end. With `(?m)`, `^` matches input start (including on
  empty input) and after any internal LF, but not after a terminal LF; `$`
  matches before any LF and at input end. `.` excludes `\n` unless `(?s)`.
- **Case folding.** Case-insensitive matching (`(?i)`) uses Unicode 18.0 full
  case folding (`CaseFolding.txt` statuses C and F), including multi-code-point
  folds such as `ß` and `ss`; see
  [Unicode data and case folding](#unicode-data-and-case-folding).
- **Nullable repetitions.** For an unbounded repetition of a nullable
  expression, greedy or reluctant, matching stops when the selected iteration
  succeeds without consuming input, and each iteration runs the body from its
  start so nested repetition counts restart. Capture-sensitive nullable loops
  use bounded state rather than Joni's capture history; see
  [Other matching differences from Joni](#other-matching-differences-from-joni).
- **Malformed UTF-8 input.** Inputs are not validated as UTF-8. On malformed
  input, even specialized matchers give the shared engine's answer. A dot
  or class matches the byte ranges compiled for it. For example, `.` can consume
  an encoded surrogate (`ED A0 80`), but `[^/]` cannot match a lone `FF` byte.

### Operations

`TrinoRegexp` provides Trino-shaped matching, extraction, split, and replacement
operations:

- **`contains(source)`** and **`count(source)`** test for a match and count
  non-overlapping matches.
- **`position(source)`**, **`position(source, start)`**, and
  **`position(source, start, occurrence)`** return a **one-based code-point**
  position, or `-1` when no match is found, unlike matcher byte offsets. For
  example, searching for `x` in `😀x` returns `2` from `position()`, while
  `matcher.start()` returns byte offset `4`. Both `start` and `occurrence` are
  one-based and default to `1`. The search counts non-overlapping matches at
  or after `start`. Either argument below `1` throws `IllegalArgumentException`.
  A start past the last code point (including any start on an empty source)
  returns `-1` even if the pattern matches empty text. An earlier start can
  still find an empty match at the end (`$` on `a` from start `1` returns `2`).
- **`extract(source[, group])`** returns a zero-copy `Slice` view from the first
  match, or `null` if there is no match or the group did not participate.
- **`extractAll(source[, group])`** returns a list of those views, one per
  match, with `null` for a nonparticipating group and an empty list for no
  matches. Both methods default to group `0` (the whole match) and throw
  `IllegalArgumentException` for a group outside `0` to `capturingGroupCount()`.
- **`split(source)`** splits around non-overlapping matches as zero-copy views
  and preserves trailing empty fields.
- **`replace(source, replacement)`** replaces every match. In a `Slice` template,
  `$0` is the whole match, `$1` and `${name}` refer to captures, and a backslash
  quotes the next byte. A number takes the longest valid group prefix. An
  unmatched group contributes no bytes. Invalid references or syntax throw
  `TrinoRegexpReplacementException` at the first match, with `byteOffset()`
  relative to the template. With no match, `replace` returns the original
  source even if the template is malformed.
- **`replace(source, Function<List<Slice>, Slice>)`** calls the function once
  per match with groups `1` through `capturingGroupCount()` in order (`null` for
  unmatched groups). It returns `null` immediately if the function returns
  `null`. With no match, it returns the original source.
- **`forEachMatch(source, consumer)`** passes the zero-based byte offsets of
  each match that `matcher(source, 0)` finds until the consumer returns `false`
  or the search ends ([Matching APIs](../REGULATOR_API.md#matching-apis)).
- **`filterBatch`**, **`containsBatch`**, **`countBatch`**, **`extractBatch`**,
  and **`replaceBatch`** filter a column or project `contains`, `count`,
  `extract`, or `replace` over it in one call
  ([Batch matching](../REGULATOR_API.md#batch-matching)).

Use `matcher` to iterate matches or captures without building extraction lists
or replacement output:

```java
TrinoRegexpMatcher matcher = regexp.matcher(input);
while (matcher.find()) {
    int startByte = matcher.start();
    int endByte = matcher.end();
    Slice captured = matcher.group(2);
}
matcher.reset(Slices.utf8Slice("next=7"));
```

`matcher(source)` retains all groups. The optional second argument sets how
many explicit groups to retain, starting with group 1. It must be between
`0` and `capturingGroupCount()` or the call throws `IllegalArgumentException`.
`groupCount()` reports that count. Group zero is always retained. Offsets
are zero-based bytes relative to the logical `Slice` with an exclusive end.
Unmatched captures have boundaries `-1` and value `null`, distinct from an empty
participating capture. Group access requires a successful current match and
becomes invalid after `reset` or a failed `find`. Matchers are mutable and not
thread-safe; separate matchers can share a compiled `TrinoRegexp`. Returned
group views retain their original input storage after `reset`; do not mutate an
input while matching it.

Warm `contains` and `count` calls can run without allocating. If the DFA
cannot answer a `contains` call, another engine may allocate search state.
A `count`, `position`, or `extract` call without a specialized path can
allocate a matcher. Reusing a `TrinoRegexpMatcher` avoids creating one per call.

## Supported constructs

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, quoted literals (`\Q...\E`), and character classes |
| Composition | Concatenation and ordered alternation with `\|` |
| Repetition | Greedy and reluctant `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}`, including stacked quantifiers such as `a{2}{3}` |
| Groups | Numbered captures, noncapturing `(?:...)`, `(?<name>...)`, and `(?'name'...)` |
| Anchors | `^`, `$`, `\A`, and `\z` |
| Boundaries | Trino-compatible Unicode `\b` and `\B` |
| Character classes | Ranges, negation, union, intersection (`&&`), subtraction, ASCII `\d`/`\s`/`\w`, and Unicode POSIX classes |
| Unicode properties | Categories, scripts, blocks, binary properties, ages, and `java...` properties from the pinned Unicode 18.0 database, using pinned jcodings' names |
| Escapes | `\Q...\E`, `\n`, `\r`, `\t`, `\f`, `\v`, `\a`, `\e`, `\c`, `\x` / `\x{...}`, `\uXXXX`, octal, and unknown ASCII letter escapes as literals |
| Inline flags | `i`, `m`, `s`, and `x`, including scoped forms |
| Comments | `(?#...)` comment groups, and whitespace and `#` comments in extended mode (`(?x)`) |

### Inline flags, comments, and repetitions

- **Isolated inline flags.** As in Joni, a standalone flag such as `(?i)` opens
  a noncapturing group running to the end of its enclosing group or the pattern.
  A later `|` separates alternatives inside that group, so text before the flag
  is required in every alternative: `ab(?i)c|def` means `ab(?i:c|def)` and
  matches `abDEF` but not `def` (Java `Pattern` reads it as
  `ab(?i:c)|(?i:def)`).
- **Stacked quantifiers and possessive `+`.** A quantifier can follow another
  and repeats the repetition before it, so `a{2}{3}` matches six `a`s. Directly
  nested `?`, `*`, and `+` follow modern Joni's reduction table, including when
  greedy and reluctant quantifiers mix. A `+` directly after a non-reluctant
  quantifier makes it possessive, which is rejected
  (`a*+`, `a{2}+`), whereas after a reluctant quantifier it stacks as another
  quantifier (`a*?+` is `(?:a*?)+`).
- **Repetition cap.** Minimum and maximum counts are limited to 1,000, and
  nested or stacked counts multiply toward that limit, so `a{50}{50}` and
  `(?:a{50}){50}` throw `REPEAT_SIZE`. As in Joni, an inverted range such as
  `a{2000,1500}` is `REPEAT_ARGUMENT`; a count above Joni's own limit of
  100,000 is `REPEAT_SIZE` whatever the order, even in a brace that is
  otherwise literal text, such as `a{100001`.
- **Comment groups.** `(?#...)` ends at the first unescaped `)` and is ignored
  anywhere outside a character class or quote, so `a(?#note)*` is `a*`.

### Escapes and character classes

- **Alphabetic and hex/Unicode escapes.** Unknown ASCII letter escapes match the
  literal letter (`\C` matches `C`, not RE2's any-byte atom; `\R` matches `R`;
  `\X` matches `X`). A `\x` with neither braces nor hex digits matches U+0000
  unless it ends the pattern (literal `x`). Braced `\x{...}` accepts Unicode
  scalar values and rejects malformed forms or surrogates. A bare `\u` at
  end of pattern is literal `u` and
  any other `\u` requires four hex digits (rejecting surrogates). `\c` maps
  unescaped `\c?` to DEL and otherwise keeps bits 7 and 0–4 (`& 0x9F`) of the
  following character (decoding an escaped character such as `\n` first), so
  `\ca` is U+0001 and `\cé` is U+0089.
- **Digit escapes.** A leading `\0` always starts an octal escape. Outside a
  class, an escape starting with `\1`–`\9` is a backreference if the entire
  decimal number is at most `9` or at most the number of groups opened so far
  (up to Joni's limit of 1,000). Valid references throw
  `UNSUPPORTED_CONSTRUCT`, and `\1`–`\9` referencing a missing group throw
  `BAD_ESCAPE`. Otherwise — and always inside a character class — it is an octal
  escape or the literal digit `8` or `9`, so `\18` matches U+0001 then `8`,
  `(a)\10` matches U+0008, and `[\8]` matches `8`. Octal escapes above `\377`
  throw `BAD_ESCAPE`, and `\200`–`\377` throw `UNSUPPORTED_CONSTRUCT`.
- **Character-class dashes and properties.** Inside a character class, `\p` or
  `\P` without braces is the literal letter (`[\pL]` matches `p` or `L`; use
  `[\p{L}]` for letters). A dash after a range is a literal even across nested
  classes (`[a-zA-Z0-9-_]` and `[a-c[x]-z]` match `-`), and a second dash starts
  a range unless it ends the class or intersection operand (`[a-c--x]` matches
  `-` through `x`). A dash after a class escape, property, POSIX class, or a
  nested class following a single character or class item must end the class or
  operand (`[\d-]`).

## Unicode data and case folding

Unicode property membership, full case folding (`CaseFolding.txt` statuses C and
F), and word-boundary character classes all come from Regulator's pinned Unicode
18.0 database, so results are identical on every JVM; see
[Unicode data policy](../../integrations/UNICODE.md).

- **Predefined classes and word boundaries.** `\d`, `\s` (including `\x0B`), and
  `\w` denote ASCII sets. A surrounding bracket class can fold them further
  (`(?i)[\w]` matches `ſ`, while `(?i)\w` does not). `\b` and `\B` use
  `\p{Word}` (Alphabetic, marks, decimal digits, connector punctuation) plus `²`,
  `³`, `¹`, `¼`, `½`, and `¾` (matching Joni/Oniguruma's shared Latin-1 table),
  even though `\p{Word}` does not contain those six characters.
- **Property names.** Property names outside POSIX names follow pinned jcodings'
  table generator over the Unicode 18.0 database: every Unicode category,
  script, or binary property name or alias (except scripts without members
  such as `KatakanaOrHiragana` and the binary property `Bidi_Mirrored`), and
  every block with an `In` prefix (plus `InNoBlock`). The generator lowercases
  names and removes spaces, hyphens, and underscores. Examples include
  `UppercaseLetter`, `Qaac`, `WSpace`, `AHex`, and `InLatin1Supplement`.
  Cumulative `age=<version>` (e.g., `age=1.1`), `Any`, `Assigned`, and `Newline`
  complete upstream jcodings' names. Trino's fork of jcodings adds `all`, `L1`,
  `LD`, `perlHorizontalWhiteSpace`, `perlVerticalWhiteSpace`, the earlier block
  names `InGreek`, `InCyrillicSupplementary`, and `InCombiningMarksForSymbols`,
  and the 18 `java...` names computed by the JDK's rules over the database
  ([airlift/jcodings e81c0a3](https://github.com/airlift/jcodings/commit/e81c0a3cc942bee1c8e4c07127b6b7f50d6c3b05)).
  Names match in any ASCII casing. A non-ASCII character makes a name invalid.
  Other spellings such as `InLatin-1Supplement`, `Old_Italic`, `IsGreek`, and
  `script=Greek` also fail.
- **POSIX classes.** POSIX names (`\p{Alpha}`, `[[:alpha:]]`, etc.) use pinned
  Joni's Unicode definitions over the 18.0 database (`\p{...}` accepts any ASCII
  casing and bracket `[[:...:]]` requires lowercase). `[[:punct:]]` includes
  the nine ASCII symbols ``$+<=>^`|~`` that
  [pinned Joni omits](#unicode-version-and-property-table-differences).
  `\p{Punct}` is `General_Category` `P`. `\p{Word}` and `[[:word:]]` exclude
  both `Join_Control` characters (U+200C and U+200D).
  `\p{HexDigit}` is Unicode `Hex_Digit` (not matching Arabic-Indic `٠` U+0660),
  unlike Java's `\p{IsHexDigit}`, which adds decimal digits. The POSIX name
  `xdigit` is ASCII `[0-9A-Fa-f]`.
- **Full case folding.** Statuses C and F keep dotted capital `İ` and dotless
  small `ı` apart from `I` and `i`: `(?i)i` matches neither `İ` nor `ı`,
  `(?i)ı` matches only `ı`, and `(?i)İ` matches `i` followed by U+0307.
  Unicode 18.0 folds include `ß`, `ẞ`, and U+1DF95 to `ss`, and case pairs such
  as U+0277 and U+A7DD. Regex case folding is not SQL `upper` or `lower`, which
  use Slice case conversion without the same multi-character expansions.
  Slice uppercasing leaves `ß` unchanged, while Java's `String.toUpperCase`
  with the root locale produces `SS`.
- **Bracket-class folding.** As in Joni, a case-insensitive bracket class is
  folded once after its set operations, and class or property escapes outside
  brackets are not folded: `(?i)\p{Lu}` does not match `a`, while `(?i)[\p{Lu}]`
  does, and `(?i)[a-z&&[B]]` matches neither `b` nor `B`. A negated class is
  folded before its complement, so `(?i)[^\P{Lu}]` matches neither `a` nor `A`.
  A positive case-insensitive class also matches every whole-character spelling
  of a member's multi-character fold (`(?i)[ﬃ]` matches `ffi`, `ﬀi`, and `fﬁ`),
  without merging across adjacent literals (`(?i)[ß]s` does not match `sß`). A
  negated class consumes one character.
- **Literal runs.** Adjacent literals under the same case-insensitivity form one
  run for full case folding, including through escapes, quotes, extended-mode
  whitespace and comments, comment groups, exact repeat `{1}` / `{1,1}` /
  `{1}?`, non-`i` flag changes, and unquantified noncapturing groups without
  alternation. Any other construct or change of `i` ends the run.

## Compilation options

`TrinoRegexp.Options.defaults()` creates mutable, chainable options. Trino's SQL
functions take no compile flags, so there are no syntax options; write inline
flags such as `(?i)` in the pattern. No option changes what a pattern matches.
For thread safety and option snapshotting, see
[Compiled patterns](../REGULATOR_API.md#compiled-patterns).

| Method | Default | Effect |
|---|---|---|
| `setMaxMemory(long)` | 24 MiB | Sets the [memory budget](../MEMORY_USAGE.md#the-memory-budget) in bytes. Nonpositive values throw `IllegalArgumentException` |
| `setByteFrequencies(ByteFrequencies)` | `uniform()` | Sets the [byte distribution](../REGULATOR_API.md#byte-frequencies) for literal probe selection |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](../REGULATOR_API.md#generated-bytecode) ([binding](../REGULATOR_API.md#binding-a-compiled-pattern)); `usesGeneratedBytecode()` reports whether a class was generated |

See [Shared regex options](../REGULATOR_API.md#shared-regex-options) for details
on these three options. Byte frequencies and generated bytecode can change
performance without changing match results. `TrinoRegexp.parse(pattern, options)`
accepts the same options object for API symmetry, but none of the options
affects parsing and `parse` does not check the memory budget.

## Unsupported features

The following constructs available in Java or Trino's Joni implementation are
rejected at compile time with `RegexpParseException` (carrying an error code, a
feature-specific message when recognized, and `byteOffset()` when known):

- `UNSUPPORTED_CONSTRUCT`:
  - lookahead and lookbehind
  - numeric backreferences to existing groups and named backreferences
    (`\k<name>`, `\k'name'`)
  - atomic groups and possessive quantifiers (`*+`, `++`, `?+`, `{n,m}+`)
  - previous-match boundary `\G`
  - final-terminator boundary `\Z`
  - surrogate escapes (`\uD800`, `\x{DC00}`) and non-ASCII byte escapes
    (`\x80`–`\xFF`, octal `\200`–`\377`)
  - empty character-class intersection operands (`[a&&]`)
  - character classes used as range endpoints (`[\d-a]`, `[a-\d]`, `[a-[b]]`)
  - malformed POSIX classes such as `[[:a:b:]]`
- `UNSUPPORTED_FLAG`:
  - Java-only inline flags `d`, `u`, and `U`
- `REPEAT_SIZE`:
  - repetition counts above 1,000, and nested or stacked repetitions whose counts
    multiply past 1,000

As in Joni, a capture name starts with a word character that is not a decimal
digit, and later characters are not checked, so `(?<²>x)` and `(?<a-b>x)` are
valid. Other first characters and duplicate names give `BAD_NAMED_CAPTURE`. A
reference to a missing group (`\1`–`\9`) gives `BAD_ESCAPE`. Regulator rejects
invalid UTF-8 patterns with `BAD_UTF8` even though pinned Joni accepts them.
Exceeding the memory budget throws `RegexpCompileMemoryLimitException`. There is
no fallback to `Re2` or another language.

Supported capture-sensitive nullable loops have bounded behavior rather than a
compile-time rejection; see
[Other matching differences from Joni](#other-matching-differences-from-joni).
See [Unsupported regular-expression features](UNSUPPORTED_FEATURES.md) for the
cross-language error matrix and policy.

## Differences from Joni

### Intended Trino behavior kept over modern Joni

- **`\d`, `\s`, `\w` character classes.** Modern Joni makes them Unicode in Java
  syntax; pinned Joni and Regulator keep them ASCII (matching Java `Pattern`
  default mode).
- **Braced `\x{41}` hex escapes.** Modern Joni stopped reading the braced form
  in Java syntax; pinned Joni and Regulator keep `\x{41}` as `A`.
- **Brace-less `\pL` outside a class.** Modern Joni reads `\pL` as literal `p`
  then `L` in Java syntax; pinned Joni and Regulator keep it as the letter
  property.
- **Property-name spelling.** Modern Joni ignores spaces, `-`, and `_` in
  property names. Pinned Joni and Regulator reject those characters, so
  `InLatin-1Supplement` and `Old_Italic` fail.
- **`Join_Control` in `\p{Word}` and `[[:word:]]`.** Modern Joni (from 2.2.7)
  adds `Join_Control`; pinned Joni, Oniguruma `doc/RE`, and Regulator exclude it
  (so they do not match U+200C).

### Unicode version and property table differences

- **Unicode 18.0 vs. pinned jcodings' Unicode 6.1 property tables and
  Unicode 4.1 fold tables.**
  - *Property names added after Unicode 6.1:* pinned jcodings rejects names
    such as `Emoji`, `Adlam`, and `age=7.0`. Regulator accepts them by
    jcodings' naming rule over Unicode 18.0.
  - *40-character property-name limit:* Trino's fork of jcodings enforces a
    40-character limit and rejects `InUnifiedCanadianAboriginalSyllabicsExtended`;
    Regulator has no such limit.
  - *Full case folding additions (Unicode 4.1 to 18.0):* Regulator's `(?i:ss)`
    matches capital `ẞ` (added in
    [Unicode 5.1](https://www.unicode.org/Public/5.1.0/ucd/CaseFolding.txt)) and
    U+1DF95 (Unicode 18.0), and new case pairs such as U+0277 / U+A7DD match,
    whereas pinned Joni's Unicode 4.1 tables lack them.
  - *Full case folding removals (Unicode 5.0):* pinned Joni's `(?i)ʔ` matches
    capital glottal stop `Ɂ`; Regulator does not, because Unicode 5.0 paired
    `Ɂ` with small `ɂ` instead of `ʔ`.
- **`[[:punct:]]` ASCII symbols.** Pinned Joni omits the nine ASCII symbols
  ``$+<=>^`|~`` from `[[:punct:]]` (a bug fixed in modern Joni 2.1.14);
  Regulator includes them, so `[[:punct:]]` matches `$`.

### Other matching differences from Joni

- **Invalid UTF-8 patterns.** *Joni:* accepts invalid UTF-8 patterns and
  compares malformed bytes byte-for-byte. *Regulator:* rejects them with
  `RegexpParseException` (`BAD_UTF8`) at the first invalid byte.
- **Malformed UTF-8 input.** *Joni:* reads a lone `FF` byte as one character,
  so `[^/]` matches it. *Regulator:* rejects that byte for `[^/]` and `.`.
  For `first(?s:.*)second` on `first`, `FF`, `second`, Joni matches while
  Regulator's `contains` returns `false` and `extract` returns `null`. Conversely,
  `\p{Cs}` can consume `ED A0 80` as one surrogate where Joni sees three bytes.
- **Escaped non-ASCII letters.** Pinned Joni treats `\é` as a literal `é`.
  Regulator rejects it with `BAD_ESCAPE`. Write `é` directly.
- **Repetition count limit.** *Joni:* accepts repetition counts above 1,000 and
  nested or stacked counts multiplying past 1,000 (`a{50}{50}`,
  `(?:a{50}){50}`).
  *Regulator:* rejects counts or products above 1,000 with `REPEAT_SIZE` to
  bound program expansion.
- **Capture-sensitive nullable loops.** *Joni:* retains capture histories and
  can revisit an earlier iteration to extend a match, so `(?:(a??)|b)*a` on
  `baa` produces one match `baa`. *Regulator:* tracks input progress with
  bounded state instead of capture history, producing two matches `ba` and `a`.
  The syntax is supported; this is a documented incompatibility rather than a
  compile-time rejection. See the
  [capture-aware engine policy](UNSUPPORTED_FEATURES.md#supported-syntax-with-a-documented-incompatibility).
- **Literal runs.** *Pinned Joni:* splits some literal runs, so `(?i:s(?:s))`
  misses `ß` and `(?i:f(?s)f)` misses `ﬀ`. *Regulator:* joins adjacent literals
  under the same `i` flag into one full-fold run and matches both.
  Neither engine matches `ﬀ` with `(?i)ff{0}f`. Pinned Joni's tokenization
  differs in several ways independent of the Unicode version:
  - splitting literal runs across escapes and quotes;
  - the case-fold expansion limit under which `(?i:sß)` rejects `ßs` while
    `(?i)xyzsß` accepts `xyzßs`;
  - rewriting exact repeats into one string, under which `(?i)ß{2}` matches
    `sßs`;
  - splitting strings of mixed UTF-8 byte width, under which `(?i)aaİ` does not
    match `aaİ`;
  - mishandling the 63 Greek letters with iota subscript, whose folds have
    two or three code points (54 partnered:
    U+1F80–1FAF, U+1FB3, U+1FBC, U+1FC3, U+1FCC, U+1FF3, U+1FFC; 9 unpartnered:
    U+1FB2, U+1FB4, U+1FB7, U+1FC2, U+1FC4, U+1FC7, U+1FF2, U+1FF4, U+1FF7):
    pinned Joni matches only the full fold for U+1F80–1FAF, U+1FB2, U+1FC2, and
    U+1FF2 (`(?i)ᾀ` matches `ἀι` but neither `ᾀ` nor `ᾈ`), and both pinned Joni
    and modern Joni 2.2.9 miss all 63 before a class (`(?i)ᾳ[0-9]` misses `ᾳ5`).
- **Directly nested `(?:x+?)+` and `(?:x+?)*`.** *Pinned Joni:* reduces them to
  `x+?` and `(?:x+?)?`, changing results so `(?:a+?)+` matches each `a` of `aa`
  separately. *Regulator:* follows modern Joni and Oniguruma, which removed both
  reductions as bugs, so `(?:a+?)+` matches all of `aa`.
- **Multiline `^` after an optional one-character prefix.** *Pinned Joni:* can
  throw `ArrayIndexOutOfBoundsException` (e.g., `\W?(?m)^b` on `abaaaa\nb`).
  *Regulator:* returns the match (bytes 6 to 8, matching the JDK).
- **`\u` escapes with fewer than four hex digits.** *Pinned Joni:* reads `\u12`
  as U+0012 and `[\u]` as U+0000. *Regulator:* follows modern Joni and
  Oniguruma, requiring four hex digits except for bare `\u` at end of pattern,
  and rejecting `\u12` and `[\u]`.
- **Overflowing decimal backreference numbers.** *Pinned and modern Joni:* wrap
  overflowing numbers in 32-bit arithmetic, so `(a)\8589934593` matches `aa`.
  *Regulator:* follows Oniguruma and does not wrap overflowing numbers into
  backreferences.
- **Octal escapes above `\377`.** *Pinned Joni:* wraps values above `\377` to a
  byte, so `\400` matches U+0000. *Regulator:* follows modern Joni and rejects
  them (`BAD_ESCAPE`).
- **Dash after a range in a character class.** *Pinned Joni:* drops a dash after
  a range unless it ends the class/operand or another dash follows (so
  `[a-zA-Z0-9-_]` does not match `-`), reads `[` in `[a-c-[x]]` as literal `[`,
  and fails on `[a-c-\d]`. *Regulator:* follows modern Joni and Oniguruma,
  treating a dash after a range (even across nested classes) as a literal so
  `[a-zA-Z0-9-_]` and `[a-c[x]-z]` match `-` and `[a-c--x]` matches `-` through
  `x`.

#### Pinned Joni compile and search defects not copied

Each defect below causes pinned Joni to depart from what the pattern says. Links
cite the commit that introduced the defect, a modern Joni or Oniguruma fix, or
an upstream issue report:

- **Braced property in class after greedy quantifier or brace-less `\pL`.**
  *Pinned Joni:* misreads the braced property as brace-less and rejects
  `a?[\p{Greek}]` because the lexer stores the quantifier's flag in the
  field Trino's fork added for brace-less `\pL`
  ([airlift/joni 807c625](https://github.com/airlift/joni/commit/807c62538b6b3d4b18d3f7b7edcae509cd109fc6)).
  *Regulator:* parses the braced property normally.
- **Empty group repeated 2 through 100 times.** *Pinned Joni:* fails with an
  internal error on patterns such as `(?:){2}`. *Regulator:* compiles and
  matches normally.
- **Case-insensitive string ending inside a multi-character fold.** *Pinned
  Joni:* fails with an internal error on patterns such as `(?i)İsf` against
  `İsﬁ`. *Regulator:* finds no match because the final `f` would consume only
  part of the `fi` fold of `ﬁ`.
- **Reluctant `{0}?` and reluctant counted repeat of an empty capture.** *Pinned
  Joni:* runs `{0}?`'s body when what follows fails (`a{0}?$` matches `a`), and
  lets a reluctant counted repeat of an empty capture terminate an enclosing
  loop (`(?:(){2}?.)*` matches `ab` one character at a time) (Oniguruma
  [2b725c1](https://github.com/kkos/oniguruma/commit/2b725c132854cd2e253321bd1bfc3dbac5647589),
  [ca64663](https://github.com/kkos/oniguruma/commit/ca64663ca8bb34ca7dc219d18ec6e475cca9dec8)).
  *Regulator:* finds only the terminal empty match in the first case and
  matches all of `ab` on the first iteration of `find()` in the second.
- **Nullable body with count of two or more.** *Pinned Joni:* gives results
  depending on repeat compilation — `(\p{L}?){2}.` on `a` reports group 1 ending
  before it starts, `(?:\P{Sm}+x^|\S|\A){3}` matches only empty text in `0`, and
  `(?:(?:\As*){2,}){2,}s` matches `s` in `ss` though writing out the outer repeat
  twice matches `ss`. *Regulator:* reports an empty group at offset 0 in the
  first case and matches `0` and `ss` in the other two.
- **`\b` and `\B` directly after greedy `.*` or `.+`.** *Pinned Joni:* reads a
  stale previous character, so `.*\b` matches all of `a!` and `.+\B` matches
  `a b` (Joni
  [e97e5bf](https://github.com/jruby/joni/commit/e97e5bf0bac9664d93fc13ac6c0d382e84cfab9c),
  [Onigmo #96](https://github.com/k-takata/Onigmo/issues/96)). *Regulator:*
  evaluates the boundary against the actual previous character.
- **Character class holding a negated class.** *Pinned Joni:* can test a
  non-ASCII character by its first byte alone, so `[[^\P{ASCII}]]` matches `é`,
  `[,-ω&&[^c-ß²-𐐀]]` matches the Ohm sign U+2126, and `[^[^[:^ascii:]]]` rejects
  `é` (Oniguruma
  [ce189d1](https://github.com/kkos/oniguruma/commit/ce189d190417b783ba0e249eca7cc1875c012861)
  fixed the first two). *Regulator:* evaluates set operations on full code
  points.
- **Nullable expression before `$` or `\z` on a multibyte final character.**
  *Pinned Joni (and modern Joni 2.1.31):* misses an empty match at end of input
  when the expression's max length is at least one byte and shorter than the
  last UTF-8 character, so `q?$` misses `Ω` while `$` matches (Oniguruma
  [b77e5f3](https://github.com/kkos/oniguruma/commit/b77e5f34d3640ae46cc63b71f08aafe5362c7092),
  [Ruby #8210](https://bugs.ruby-lang.org/issues/8210)). *Regulator:* finds the
  empty match.
- **Dotall `.*` preceded only by anchors and boundaries.** *Pinned Joni:* tries
  only the search start, so `(?s)$.*` misses `ab`. *Regulator:* searches the
  entire input.
- **Pinned jcodings property-ID collisions.** *Pinned jcodings:* assigns `Olck`,
  `Sundanese`, and `Saurashtra` the internal IDs pinned Joni uses for ASCII
  `\s`, `\d`, and `\w`, so `\p{Olck}`, `\p{Sundanese}`, and `\p{Saurashtra}`
  match only ASCII whitespace, digits, and word characters, while `OlChiki`,
  `Sund`, and `Saur` do not collide (Joni
  [416f5f9](https://github.com/jruby/joni/commit/416f5f9bcd8ce9482648702fbe428aa5ae0b51e6)).
  *Regulator:* resolves all six spellings to their Unicode scripts.
- **Closing parenthesis in a capture name.** *Pinned Joni:* ends the name scan
  at the `)` and reads the rest of the pattern as the name, so `(?<a)>x)`
  compiles one group named `a)>x)` that matches `>x`. *Regulator:* rejects the
  name (`BAD_NAMED_CAPTURE`).
