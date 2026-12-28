# Java regular-expression language

**Compiler:** `JavaRegexp.compile(pattern)`

`JavaRegexp` implements a regular subset of
`java.util.regex.Pattern` using JDK 26's rules over
Regulator's pinned Unicode 18.0 database (see
[Language Authorities](../../../REGULATOR_DECISIONS.md#language-authorities)).
It is not a drop-in replacement for `Pattern`: patterns and inputs are UTF-8
`Slice` values with byte offsets rather than UTF-16 indexes
([Working with Slice inputs](../../GETTING_STARTED.md#working-with-slice-inputs)).
Patterns must be valid UTF-8; an invalid pattern throws `RegexpParseException`
with `BAD_UTF8` at its first invalid byte.

```java
JavaRegexp regexp = JavaRegexp.compile(
        Slices.utf8Slice("error: ([a-z]+)"),
        JavaRegexp.Options.defaults().setCaseInsensitive(true));
RegexpMatcher matcher = regexp.matcher(Slices.utf8Slice("ERROR: timeout"));
if (matcher.find()) {
    Slice reason = matcher.group(1);
}
```

`JavaRegexp` provides the shared matching, capture, and iteration APIs
([Matching APIs](../REGULATOR_API.md#matching-apis)) and has no replacement
methods. Use `JavaRegexp.parse(pattern, options)` to validate syntax and read
capture metadata without compiling
([Pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata)).
`FilteredJavaRegexp` canonicalizes literal atoms using Java's case classes.
Java's `\s` also includes line tabulation (`\x0B`). Both differences can
give a pattern different atoms from `FilteredRe2`'s
([Filtered collections](../REGULATOR_API.md#filtered-collections)).

## Matching

- **Match order.** Matching is leftmost-first; `find`, `lookingAt`, and
  `matches` have the same high-level meanings as their JDK counterparts.
- **Empty matches.** `RegexpMatcher.find()`, `count()`, and `forEachMatch()`
  include empty matches, permit one empty match where the previous match ended,
  and advance by one UTF-8 code point. Because positions are UTF-8 byte offsets,
  a match the JDK finds only between UTF-16 surrogates (such as `(?U)\B` on
  U+10400) does not occur. After an empty match at the region end, `find()` and
  every later `find()` fail without searching (as in the JDK), and accessing
  `start()` or `end()` throws (unlike the JDK; see
  [Differences from JDK 26](#differences-from-jdk-26)).
- **Anchors and line terminators.** Java recognizes `\n`, `\r`, `\u0085`,
  `\u2028`, `\u2029`, and `\r\n` as line terminators — or `\n` only in
  Unix-lines mode (`(?d)`). Without `(?m)`, `^` matches input start and `$`
  matches input end or before one final line terminator. `\A` and `\z` match
  input start and end, and `\Z` matches like non-multiline `$`. Only `(?d)`
  allows `$` and `\Z` to match between `\r` and `\n`. With `(?m)`, `^` matches
  input start and the position after a line terminator except at end of input
  (so `(?m)^` fails on empty input and after a terminal line break). Multiline
  `$` matches before any line terminator and at end of input. `.` excludes line
  terminators unless `(?s)`.
- **Case folding.** `(?i)` folds ASCII letters only by default; `(?u)` and
  `(?U)` enable JDK 26 Unicode case folding (see [Unicode](#unicode)).
- **Regions, ranges, and post-failure state.**
  - `matcher.reset(input, start, end)` behaves like JDK `Matcher.region` with
    default bounds: anchors and boundaries see only the region, except that (as
    in the JDK) `$` and `\Z` still read a preceding `CR`, so without `(?d)` they
    do not match at the start of a nonempty region beginning on the `LF` of
    `CR LF`.
  - Range overloads (`find(input, start, end)`, etc.) search `[start, end)`
    while keeping the whole `Slice` as assertion context, like a JDK region with
    transparent, non-anchoring bounds. Without `(?m)`, `^` fails at range
    start unless it is input start. `\bb` does not match `b` in `[1, 2)` of `ab`.
  - `matcher.find(start)` resets the region to the whole input before searching
    from `start`, as in the JDK.
  - After a failed `find`, `matches`, or `lookingAt`, the next `find()` searches
    again from the end of the last match, or from the region start if nothing
    has matched since the last reset. Unlike the JDK's backtracker, Regulator
    does not move that resume point inside `?`, `{n,m}`, lazy quantifiers, or
    repeated groups: on `123 45 x`, after `find(4)` fails, the next `find()`
    finds `123` for both `\d{3}` and `\d\d\d`, while the JDK finds it only for
    `\d\d\d`.
- **Captures in repeated groups.** A capture inside a repeated group reports the
  last iteration the match used; see
  [Differences from JDK 26](#differences-from-jdk-26) for cases where the JDK's
  group loop retains abandoned captures.
- **Malformed UTF-8 input.** Inputs are not validated as UTF-8. The JDK assigns
  no meaning to malformed UTF-8, so malformed input is garbage in, garbage out:
  Regulator makes no promise about how a Java pattern matches it.

## Supported constructs

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, quoted literals, and character classes |
| Composition | Concatenation and ordered alternation with `\|` |
| Repetition | Greedy and reluctant `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}` |
| Groups | Numbered captures, `(?<name>...)`, and noncapturing `(?:...)` groups |
| Anchors | `^`, `$`, `\A`, `\Z`, and `\z`, including Java final-terminator, multiline, and Unix-lines behavior |
| Boundaries | Combining-aware `\b` and `\B` in ASCII and Unicode-character-class modes |
| Character classes | Union, nested intersection (`&&`), subtraction, negation, quoted atoms, ranges, and Java's empty intersection operands |
| Predefined classes | ASCII and Unicode forms of `\d`, `\s`, `\w` and POSIX classes. `\h` and `\v` include non-ASCII whitespace in both modes |
| Unicode properties | Categories, scripts, blocks, binary properties, and `java...` properties from the pinned Unicode 18.0 database |
| Escapes | `\Q...\E`, hex, Unicode, octal, control, `\N{name}`, `\h`/`\H`, `\v`/`\V`; backslash also escapes any character other than an ASCII letter or digit |
| Inline flags | `d`, `i`, `m`, `s`, `u`, `U`, and `x`, including scoped forms; `(?-c)` and `(?c-c)` are allowed, while `(?c)` throws `UNSUPPORTED_CONSTRUCT` |

### Quoting and comments mode

As in the JDK, `\Q...\E` quotes are rewritten into escapes before parsing,
without regard to character classes or comments. An unfinished escape before an
empty quote therefore reads past it (`\x4\Q\E1` matches `A`), and a quote opened
inside a comment escapes text after the comment ends. Error offsets still refer
to the pattern as written.

In comments mode (`(?x)`), whitespace and comments are skipped exactly where the
JDK skips them, which is not everywhere: `(?x)a{1 2}` is `a{12}`, while
`(?x)a{ 1}` is an error; `(?x)( ?<n>a)` is a named group, while `(?x)(? <n>a)`
is an error. Inside a character class, an `&` separated by whitespace or a
comment from a character other than `&` is dropped, so `(?x)[& ]x]` matches `]`
and `x`. As in the JDK, the class resumes one character before that next
character; when a comment after `&` ends at a line terminator other than LF or
CR (such as U+2028), that terminator is a class member, and if the comment had
text after `#`, its last character is one too.

### Character classes

As in the JDK, a character class stores single characters below U+0100
separately from its other members, and an intersection reads them when the class
closes. An empty operand after `&&` keeps those characters when they are all the
class has so far, keeps only the last member when that member was stored
separately, and is otherwise an error: `[ab&&]` matches `a` and `b`, `[bā&&]`
matches only `ā`, and `[\db&&]` is an error. Under Unicode case folding, a few
characters below U+0100 — such as `k`, `s`, and `ß` — count as other members.

### Repetitions

- **Empty atom before `{`.** As in the JDK, a count with no atom before it
  repeats the empty match, even right after another repetition: `{2}x` matches
  `x` and `x{2}{3}` matches `xx`. Leading `*`, `+`, and `?` are errors
  (`REPEAT_ARGUMENT`).
- **Nullable bodies.** As in the JDK, a repetition whose body can match the
  empty string ends on an iteration that consumes nothing, even before its
  minimum count is reached: `(?:^a?){2}b` does not match `ab`. Each iteration,
  greedy or lazy, also restarts nested counts from the start of the body:
  `(?:a*?|ab)*?b` matches `aab` in `aabb`.
- **Repetition cap.** Minimum and maximum counts are limited to 1,000, and
  nested counts whose product exceeds 1,000 fail with `REPEAT_SIZE`. As in the
  JDK, an inverted range such as `a{2000,1500}` is an illegal range
  (`REPEAT_ARGUMENT`) even when its counts exceed 1,000, and so is a count past
  the `int` range.

## Unicode

Unicode properties, case folding, word boundaries, and `\N{name}` (the names of
`Character.codePointOf`) use JDK 26's computations over Regulator's pinned
Unicode 18.0 database, so results are identical on every JVM; see
[Unicode data policy](../../integrations/UNICODE.md).

- **Predefined classes and word boundaries.** `\d`, `\s` (including `\x0B`),
  `\w`, POSIX classes, and combining-aware `\b`/`\B` use ASCII definitions by
  default and switch to Unicode under `(?U)` (which implies `(?u)`). The
  boundary check also reads nonspacing marks and their base letters or digits.
- **Property names.** Names resolve by `Pattern`'s rules. A name may take one of
  the prefixes `In`, `Is`, `gc=`, `general_category=`, `sc=`, `script=`, `blk=`,
  or `block=`. A name without a prefix is a `General_Category` short name, `LD`,
  `L1`, `all`, a POSIX class, or a `java...` property; scripts therefore require
  `Is`, `sc=`, or `script=` (`\p{IsLatin}` is valid, while `\p{Latn}` and
  `\p{Uppercase_Letter}` are errors). Under `(?U)`, a bare POSIX name may use
  any case, such as `\p{lower}`.
- **Case folding (JDK 26 rules).** Under Unicode case folding (`(?iu)` or
  `(?iU)`), code points whose simple uppercase has the same simple lowercase
  share a class:
  - A literal character, alone or in a class, matches its whole case class, so
    `(?iu)[K]` matches the Kelvin sign, and `(?iu)ß` and `(?iu)[ß]` match `ẞ`.
  - A range matches a character when the character, its uppercase, or the
    lowercase of its uppercase lies in the range — so `(?iu)[A-Z]` matches
    neither the Kelvin sign nor `İ` — or when its uppercase or lowercase of
    uppercase is one of the range's closing characters. A closing character is
    Unicode's simple case fold of a character in the range that lies outside the
    range and does not map back by upper/lower case (such as `σ` for final sigma
    `ς`, so `(?iu)[ς-ς]` matches `σ` and `Σ`). `Pattern` also maps `İ` to `i`
    and `ı` to `I`, so `(?iu)[ı-ı]` matches `I` and `i` but not `İ`.
  - Case-insensitive matching never folds predefined classes (such as `\w`) or
    properties, so `(?iu)\w` does not match the Kelvin sign (`Pattern` itself
    defines properties such as `\p{Lower}` to match more case-insensitively).

## Compilation options

`JavaRegexp.Options.defaults()` creates mutable, chainable options matching the
supported `java.util.regex.Pattern` compile flags. For thread safety and option
snapshotting, see [Compiled patterns](../REGULATOR_API.md#compiled-patterns).

| Method | Default | Effect |
|---|---|---|
| `setUnixLines(boolean)` | `false` | Recognizes only `\n` as a line terminator (`Pattern.UNIX_LINES`, `(?d)`) |
| `setCaseInsensitive(boolean)` | `false` | Enables case-insensitive matching (`Pattern.CASE_INSENSITIVE`, `(?i)`) |
| `setComments(boolean)` | `false` | Ignores whitespace and `#` comments (`Pattern.COMMENTS`, `(?x)`) |
| `setMultiline(boolean)` | `false` | Lets `^` and `$` match line boundaries (`Pattern.MULTILINE`, `(?m)`) |
| `setLiteral(boolean)` | `false` | Treats the pattern as a literal string (`Pattern.LITERAL`) |
| `setDotMatchesNewline(boolean)` | `false` | Lets `.` match line terminators (`Pattern.DOTALL`, `(?s)`) |
| `setUnicodeCase(boolean)` | `false` | Enables Unicode-aware case folding (`Pattern.UNICODE_CASE`, `(?u)`) |
| `setUnicodeCharacterClasses(boolean)` | `false` | Enables Unicode character classes and implies Unicode case (`Pattern.UNICODE_CHARACTER_CLASS`, `(?U)`) |
| `setMaxMemory(long)` | 24 MiB | Sets the positive [memory budget](../MEMORY_USAGE.md#the-memory-budget) in bytes |
| `setByteFrequencies(ByteFrequencies)` | `uniform()` | Sets the [byte distribution](../REGULATOR_API.md#byte-frequencies) for literal probe selection |
| `setGenerateBytecode(boolean)` | `false` | Enables [generated bytecode](../REGULATOR_API.md#generated-bytecode) ([binding](../REGULATOR_API.md#binding-a-compiled-pattern)) |

See [Shared regex options](../REGULATOR_API.md#shared-regex-options) for the
three engine options. Byte frequencies and generated bytecode can change
performance without changing match results.

## Unsupported features

The following valid Java constructs are rejected at compile time with
`RegexpParseException` (with a feature-specific message and `byteOffset()` when
known) or have no compile option:

- `UNSUPPORTED_CONSTRUCT`:
  - lookahead and lookbehind
  - numeric and named backreferences (`\1`–`\9`, `\k<name>`)
  - atomic groups and possessive quantifiers
  - previous-match boundary `\G`
  - linebreak escape `\R`
  - grapheme cluster `\X` and grapheme cluster boundary `\b{g}`
  - lone surrogate escapes such as `\uD800`, `\x{DC00}`, or
    `\N{HIGH SURROGATES D800}`. This restriction applies to escapes naming
    a surrogate. `\p{Cs}` and ranges with non-surrogate endpoints such as
    `[\x{D7FF}-\x{E000}]` still compile.
  - canonical equivalence (`(?c)`, and there is no `CANON_EQ` option)
  - a repeated body that contains a capture and can match empty, unless its
    maximum count is 1 (`(a?)*` fails, `(a?)?` compiles)
- `REPEAT_SIZE`:
  - repetition counts above 1,000, or nested counts expanding past 1,000

Syntax outside Java's language reports syntax error codes rather than
`UNSUPPORTED_CONSTRUCT`: `\C` throws `BAD_ESCAPE`, and invalid or duplicate
group names throw `BAD_NAMED_CAPTURE`. Exceeding the memory budget throws
`RegexpCompileMemoryLimitException`. There is no fallback to `Re2`,
`TrinoRegexp`, or JDK `Pattern`. See
[Unsupported regular-expression features](UNSUPPORTED_FEATURES.md) for the
cross-language error matrix and policy.

## Differences from JDK 26

Results match JDK 26's `java.util.regex.Pattern` on valid UTF-8 input for
supported patterns, except in these cases:

1. **UTF-8 `Slice` byte offsets vs. UTF-16 `CharSequence`.** Offsets are UTF-8
   byte offsets. Matches that the JDK finds only between UTF-16 surrogates (such
   as `(?U)\B` on U+10400) do not occur. Malformed UTF-8 inputs have unspecified
   results, and invalid UTF-8 patterns fail with `BAD_UTF8`.
2. **Unicode 18.0 vs. the running JVM's Unicode version.** Regulator uses
   Unicode 18.0 on every JVM, while JDK 26 uses Unicode 17.0 and JDK 25 uses
   Unicode 16.0. New characters and case partners can change which text
   matches. Script names (such as `Seal`) and `\N{name}` names added after
   the JVM's Unicode version compile only in Regulator. On Java 25, two
   Unicode 17.0 changes also differ (U+0295 is `Lo`, not
   lowercase; 689 non-emoji code points such as U+2605 BLACK STAR are not
   `\p{IsExtended_Pictographic}`), and JDK 25's `Pattern` lacks JDK 26's `ß`/`ẞ`
   folding and range closing characters (`(?iu)[ς-ς]` matches `σ` on JDK 26 and
   in Regulator, not on JDK 25).
3. **Post-failure `find()` resume point and empty match at region end.** After a
   failed `find`, `matches`, or `lookingAt`, Regulator resumes at the end of the
   last match (or region start), whereas the JDK backtracker can move that
   resume point inside `?`, `{n,m}`, lazy quantifiers, and repeated groups (on
   `123 45 x`, after `find(4)` fails, the next `find()` finds `123` for both
   `\d{3}` and `\d\d\d` here, only `\d\d\d` in the JDK). After an empty match at
   the region end, later `find()` calls fail and `start()`/`end()` throw here,
   whereas JDK's `start()`/`end()` still report that empty match while `group()`
   returns `null`.
4. **Captures inside repeated groups.** Regulator reports the last iteration the
   match used. The JDK runs a repetition of a group with no alternation,
   optional part, or variable count as a loop that never restores captures from
   abandoned iterations, back-offs or failed attempts. On `aab`, `(?:(a))*ab`
   reports group 1 at `[1, 2)` in the JDK and `[0, 1)` here, while
   `(?:(a|a))*ab` reports `[0, 1)` in both. A greedy variable count
   inside another repetition can also overwrite a later iteration's capture
   as the JDK backs off. On `aaa`, `(?:(a){1,2})*` reports `[1, 2)` in the JDK
   and `[2, 3)` here.
5. **Memory budget and deeply nested nullable loops.** Compilation and caches
   are bounded by the [memory budget](../MEMORY_USAGE.md#the-memory-budget) (24
   MiB default). Deeply nested nullable loops such as
   `(?:a?b?(?:a?b?...)*)*` grow quadratically in depth and exceed the default
   budget around depth 280, whereas the JDK runs them.
6. **Unsupported constructs and no replacement API.** See
   [Unsupported features](#unsupported-features); `JavaRegexp` also provides no
   replacement methods.
