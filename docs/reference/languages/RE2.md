# RE2 pattern language

**Compiler:** `Re2.compile(pattern)`

`Re2` implements the pattern language of Google RE2, following pinned upstream
C++ RE2 (commit `972a15cedd008d846f1a39b2e88ce48d7f166cbd`) through its code
and generated goldens (see
[Language Authorities](../../../REGULATOR_DECISIONS.md#language-authorities)).
Patterns and inputs are `Slice` values with byte offsets
([Working with Slice inputs](../../GETTING_STARTED.md#working-with-slice-inputs)).
UTF-8 mode requires valid UTF-8 patterns (`BAD_UTF8`);
[Latin-1 mode](#latin-1-mode) interprets each byte as one character.

```java
Slice input = Slices.utf8Slice("key=42");
RegexpMatcher matcher = Re2.compile(Slices.utf8Slice("(?<key>[a-z]+)=([0-9]+)"))
        .matcher(input);
while (matcher.find()) {
    Slice key = matcher.group("key");
    Slice value = matcher.group(2);
}
```

`Re2` provides the shared matching, capture, and iteration APIs
([Matching APIs](../REGULATOR_API.md#matching-apis)), native RE2 rewrites
(`replaceFirst`, `replaceAll`, `extract`, and `Re2.quote`; see
[Rewrites](../REGULATOR_API.md#rewrites)), `Re2.parse(pattern, options)`
([Pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata)),
and multi-pattern matching through `Re2Set` and `FilteredRe2`
([Multi-pattern matching](../REGULATOR_API.md#multi-pattern-matching)).
`FilteredRe2` rejects mixed UTF-8 and Latin-1 patterns, canonicalizes with
simple case folding in UTF-8 (ASCII lowercasing in Latin-1), and may produce
longer or differently numbered atoms than upstream `FilteredRE2`
([Prefilter Atoms](../../../REGULATOR_DECISIONS.md#prefilter-atoms)).

## Matching

- **Match order.** Default Perl mode uses leftmost-first matching.
  `Re2.Options.posix()` or `setLongestMatch(true)` selects POSIX
  leftmost-longest matching.
- **Empty matches.** `RegexpMatcher.find()`, `count()`, and `forEachMatch()`
  include empty matches, permit one empty match where the previous match ended
  (matching the JDK rule), and advance one UTF-8 code point after an empty
  match (one byte in Latin-1). On malformed UTF-8 they can advance several
  bytes, for example two bytes past a truncated `E2 82`. `replaceAll()` skips
  an empty match at the end of the previous match, matching upstream RE2's
  `GlobalReplace`. Two options change these rules:
  - `setEmptyMatchAfterMatch(false)` makes `find()`, `count()`, and
    `forEachMatch()` skip an empty match at the previous match end (matching
    `replaceAll()` and `GlobalReplace`). On malformed UTF-8, each still steps
    past an empty match as it does by default. `Re2Set` ignores this option.
  - `setUtf8EmptyMatchBoundaries(true)` makes UTF-8 searches skip an empty match
    (such as `\B`) that splits a valid multi-byte character, or fail it in an
    anchored search. Character boundaries are those of the whole `Slice` for
    one-shot calls and of the region for a matcher (region edges count as
    boundaries). For whole-input boundaries, keep both region edges on
    character boundaries. Filtering runs on the selected match, so a skipped
    empty alternative can shadow a `\C` alternative at the same offset. Pair
    with `setAnyByteEscape(false)` to prevent nonempty matches from splitting
    valid UTF-8 too.
    The option also keeps `\B` on character boundaries: `\B` holds before a
    continuation byte only at an edge of the search context, the whole `Slice`
    or the matcher region. So a search selects an empty `\B` inside a
    character only at a region edge inside one, never at a `find(int)` start,
    and stays linear. On malformed UTF-8, `\B` fails before a stray
    continuation byte strictly inside the context, and no match ends there
    through `\B`: `\B` on the lone byte `80` matches at offsets 0 and 1, on
    the bytes `61 80 80` only at offset 3, and `é\B` does not match `é`
    followed by `80`. A region edge inside a character cuts it into such
    bytes, so `\B` on `a☃` in the region `[0,3)` matches only at offset 3. A
    pattern whose compiled program contains `\C` keeps only the filter, and
    an unanchored search that retries one byte past each skipped empty match
    can make one `find` call quadratic in the input length.
    `FilteredRe2` honors this option. A UTF-8 `Re2Set` applies the same `\B`
    rule unless its compiled program contains `\C`. For a UTF-8 `Re2Set` in
    `FIND` mode, `Builder.add` rejects any pattern whose structure allows an
    empty match. `LOOKING_AT` and `FULL` sets match only at the input start,
    so they accept such patterns and take only the `\B` rule.
- **Anchors and line terminators.** In default Perl mode, `^` and `$` match only
  text start and end. `\A` and `\z` always do. With `(?m)` (or in
  POSIX mode unless `setOneLine(true)`), `^` and `$` match line boundaries on
  `\n` only (`^` matches at start of empty input and after a terminal `\n`). `.`
  excludes `\n` unless `(?s)` or `setDotMatchesNewline(true)`;
  `setNeverNewline(true)` excludes `\n` even with `(?s)`, except for `\C`.
- **Case folding.** Case-insensitive matching (`(?i)` or
  `setCaseSensitive(false)`) uses Unicode 18.0 simple case folding
  (`CaseFolding.txt` statuses C and S) in UTF-8 mode, and ASCII folding in
  Latin-1 mode. Without folding, `[Kk]` matches only its two letters, even
  inside an alternation (`[Kk]|x` does not match the Kelvin sign).
- **Ranges and matcher regions.** Range overloads keep the whole `Slice` as
  assertion context, while `matcher.reset(input, start, end)` uses the region
  itself as assertion context; see
  [Range overloads vs. matcher regions](../REGULATOR_API.md#range-overloads-vs-matcher-regions).
- **Malformed UTF-8 input.** In UTF-8 mode, matching follows upstream RE2: `.`
  and classes match their compiled byte ranges. For example, `.` rejects a
  lone `FF` byte but accepts overlong three- and four-byte forms, encoded
  surrogates and some values above U+10FFFF. `\C` matches any single byte.

### Latin-1 mode

`Re2.Options.latin1()`, or `setEncoding(Encoding.LATIN1)`, interprets both
patterns and inputs as raw Latin-1 bytes (`0x00`–`0xFF`), one byte per
character. Patterns need not be valid UTF-8, `.` and negated classes match
single bytes, case folding is ASCII-only, and empty matches advance by one byte.
Capture names also read one character per byte: the byte `FF` in a name is
`ÿ`, a valid name character that capture-name maps report in UTF-8, while a
UTF-8 encoded `ÿ` is the invalid `Ã¿`.
Latin-1 patterns have no scan plan and do not generate bytecode.

## Supported constructs

The table describes the default Perl-like syntax.

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, character classes, negated classes, and `\C` for one byte |
| Composition | Concatenation and ordered alternation with `\|` |
| Repetition | `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}`, including reluctant forms |
| Groups | Numbered captures, `(?P<name>...)`, `(?<name>...)`, and noncapturing `(?:...)` groups |
| Anchors | `^`, `$`, `\A`, `\z`, ASCII word boundary `\b`, and non-boundary `\B` |
| Character classes | Ranges, negation, ASCII POSIX classes, ASCII Perl classes, and Unicode properties from the pinned database |
| Escapes | C-style escapes (`\a`, `\f`, `\t`, `\n`, `\r`, `\v`), octal and hexadecimal escapes, `\x{...}`, and `\Q...\E` quoting |
| Inline flags | `i`, `m`, `s`, and `U`, including scoped and negated forms |

- **Repetition counts.** Minimum or maximum counts above 1,000, nested counts
  whose expansion exceeds 1,000, and, as in upstream, inverted ranges such as
  `a{2,1}` fail with `REPEAT_SIZE`, even with nothing before them to repeat.
  Upstream reads at most nine digits of a count, so a longer count leaves its
  braces as literal text: `a{1000000000}` matches itself. Unbounded forms such
  as `x*` and `x{3,}` are supported.
- **POSIX syntax mode.** `setPosixSyntax(true)` selects RE2's POSIX syntax.
  `setPerlClasses(true)`, `setWordBoundary(true)`, and `setOneLine(true)`
  selectively re-enable `\d`/`\s`/`\w`, `\b`/`\B`, and one-line `^`/`$`.
- **Any-byte escape `\C`.** Accepted by default in Perl mode, as in upstream
  RE2. POSIX mode and `setAnyByteEscape(false)` both reject `\C` with
  `BAD_ESCAPE` in UTF-8 and Latin-1.

See the [RE2 syntax reference](https://github.com/google/re2/wiki/Syntax) for
the complete upstream syntax table.

## Unicode

Predefined classes `\d`, `\s`, and `\w` and word boundaries `\b` and `\B` are
ASCII by default (`\s` is `[\t\n\f\r ]`, excluding `\x0B`). In UTF-8 mode,
`(?i)` adds the Kelvin sign `K` and long s `ſ` to `\w`. Word boundaries stay
ASCII even then. POSIX mode requires `setPerlClasses(true)` for the classes
and `setWordBoundary(true)` for the boundaries.

Unicode property groups and simple case folding read Regulator's pinned
Unicode 18.0 database, so results are identical on every JVM. See
[Unicode data policy](../../integrations/UNICODE.md). Both default and
extended property escapes require Perl mode.

- **Default properties.** `\pL`, `\p{Name}`, `\p{^Name}`, `\PL`, and `\P{Name}`
  match a `General_Category` value, a major-class union such as `L`, a script by
  its long name such as `Greek`, or `Any`, using an exact, case-sensitive match.
  Unassigned code points are in no category except `Any`, so `\p{C}` is `Cc`,
  `Cf`, `Co`, and `Cs`.
- **Extended properties (`setExtendedUnicodeProperties(true)`).** Resolves `\p`
  and `\P` as the Rust language does over the same Unicode 18.0 database: the
  properties, loose matching, and `name=value`, `name:value`, and `name!=value`
  forms in [Unicode properties](RUST_REGEXP.md#unicode-properties). RE2 keeps
  its `\p{Cs}` group (omitted by Rust) and `\p{^...}` negation. Every default
  name keeps its group except `C`, which gains unassigned code points (`^\pC$`
  matches U+0378 only with this option).
- **Case folding.** UTF-8 mode uses Unicode 18.0 simple case folding (`(?i)k`
  matches the Kelvin sign; `(?i)i` matches neither dotted capital `İ` nor
  dotless small `ı`).

## Compilation options

Presets: `Re2.Options.defaults()` (UTF-8, Perl-like syntax, leftmost-first),
`Re2.Options.posix()` (UTF-8, POSIX syntax, leftmost-longest), and
`Re2.Options.latin1()` (Perl-like syntax over Latin-1 bytes). For thread safety
and option snapshotting, see
[Compiled patterns](../REGULATOR_API.md#compiled-patterns).

| Method | Default | Effect |
|---|---|---|
| `setEncoding(Encoding)` | `UTF8` | `UTF8` or `LATIN1` byte interpretation |
| `setPosixSyntax(boolean)` | `false` | Selects RE2's POSIX syntax (`true` in `posix()`) |
| `setLongestMatch(boolean)` | `false` | Selects leftmost-longest matching (`true` in `posix()`) |
| `setLiteral(boolean)` | `false` | Treats metacharacters literally, preserving case and newline options |
| `setNeverNewline(boolean)` | `false` | Excludes `\n` from literals, classes and dot. `\C` still matches it |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match `\n` (`(?s)`) |
| `setNeverCapture(boolean)` | `false` | Treats all groups as non-capturing, named groups included |
| `setCaseSensitive(boolean)` | `true` | Controls case-sensitive matching (`false` enables case folding) |
| `setPerlClasses(boolean)` | `false` | Enables `\d`, `\s`, `\w` in POSIX mode |
| `setWordBoundary(boolean)` | `false` | Enables `\b`, `\B` in POSIX mode |
| `setOneLine(boolean)` | `false` | Makes `^` and `$` match only text start/end in POSIX mode |
| `setExtendedUnicodeProperties(boolean)` | `false` | Outside POSIX mode, enables extended Unicode 18.0 `\p`/`\P` properties |
| `setAnyByteEscape(boolean)` | `true` | Outside POSIX mode, controls whether `\C` is accepted (`false` rejects with `BAD_ESCAPE`) |
| `setUtf8EmptyMatchBoundaries(boolean)` | `false` | Requires UTF-8 empty matches to fall on character boundaries |
| `setEmptyMatchAfterMatch(boolean)` | `true` | Controls whether repeated searches return an empty match where the previous match ended |
| `setMaxMemory(long)` | 24 MiB | Sets the positive [memory budget](../MEMORY_USAGE.md#the-memory-budget) in bytes |
| `setByteFrequencies(ByteFrequencies)` | `uniform()` | Sets the [byte distribution](../REGULATOR_API.md#byte-frequencies) for literal probe selection |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](../REGULATOR_API.md#generated-bytecode) ([binding](../REGULATOR_API.md#binding-a-compiled-pattern)); Latin-1 and longest-match patterns are ineligible |

See [Shared regex options](../REGULATOR_API.md#shared-regex-options) for the
three engine options. Byte frequencies and generated bytecode can change
performance without changing match results.

## Unsupported features

In default Perl mode, `Re2` rejects these patterns with `RegexpParseException`:

- `BAD_ESCAPE` — backreferences (`\1`–`\7` alone, `\8`, `\9`, `\k<name>`),
  `\G`, `\Z`, `\R`, `\X`, and `\C` with `setAnyByteEscape(false)`
- `BAD_PERL_OP` — lookaround (`(?=...)`, `(?!...)`, `(?<=...)`, `(?<!...)`),
  atomic groups `(?>...)`, conditionals, recursive calls `(?R)`, embedded
  code `(?{...})` and unknown flags such as `(?c)`, `(?d)`, `(?u)`
- `BAD_REPEAT_OP` — possessive quantifiers (`*+`, `++`, `?+`, `{n,m}+`) in Perl
  mode
- `REPEAT_SIZE` — repetition counts above 1,000, or nested counts expanding past
  1,000
- `BAD_UTF8` — invalid UTF-8 in a UTF-8-mode pattern

Exceeding the memory budget throws `RegexpCompileMemoryLimitException`. There is
no fallback to another language. See
[Unsupported regular-expression features](UNSUPPORTED_FEATURES.md) for the
cross-language error matrix and policy.

## Differences from upstream RE2

Regulator departs from pinned upstream RE2 (commit
`972a15cedd008d846f1a39b2e88ce48d7f166cbd`) in these documented cases:

1. **Unicode 18.0 vs. 15.1.** Upstream RE2's generated tables use Unicode 15.1.
   Scripts, characters, and simple case folds added after 15.1 (such as Garay,
   Jurchen, Proto_Cuneiform, Seal, and U+1DF95 folding to `ß`, so
   `(?i)[\x00-\x{FFFD}]` also matches U+1DF95) match only in Regulator, and
   reclassified code points (such as U+0295 from `Ll` to `Lo` and U+1171E from
   `Mn` to `Mc`) follow Unicode 18.0.
2. **Explicit letter pairs in alternations.** Regulator keeps `[Kk]` as its two
   letters inside an alternation: `[Kk]|x` does not match the Kelvin sign,
   whereas pinned upstream RE2's alternation factoring widens the pair to its
   full case-fold orbit.
3. **`setNeverCapture(true)` on named groups.** Regulator makes named groups
   non-capturing too (`(?P<name>a)(b)` has zero capturing groups); upstream's
   parser keeps named groups capturing.
4. **Opt-in Regulator extensions.** `setExtendedUnicodeProperties(true)`,
   `setAnyByteEscape(false)`, `setUtf8EmptyMatchBoundaries(true)`, and
   `setEmptyMatchAfterMatch(false)` are Regulator additions.
5. **Matcher and count empty-match rule.** Upstream RE2 has no matcher or
   `count` API. Its only all-match loop is `GlobalReplace`. Regulator's
   `RegexpMatcher.find()`, `count()`, and `forEachMatch()` permit one empty
   match where the previous match ended by default (the JDK rule), while
   `replaceAll()` follows `GlobalReplace`. Use `setEmptyMatchAfterMatch(false)`
   to match that empty-match rule in iteration.
6. **Memory budget and `Re2Set` guarantee.** Regulator defaults to a 24 MiB
   [memory budget](../MEMORY_USAGE.md#the-memory-budget) (upstream defaults to
   8 MiB `max_mem`). `Re2Set.Builder.build()` rejects sets without room for
   everything a DFA cache reset must restore. Once a set builds, its searches
   never fail for lack of memory.
7. **`FilteredRe2` atoms.** Extracted atoms can be longer than upstream
   `FilteredRE2`'s and are numbered differently; see
   [Prefilter Atoms](../../../REGULATOR_DECISIONS.md#prefilter-atoms).
