# Java regular-expression language

**Compiler:** `JavaRegexp.compile(pattern)`

`JavaRegexp` supports the regular subset of the current JDK release's
`java.util.regex.Pattern` language. It is not a drop-in replacement for
`Pattern`. Patterns and inputs are UTF-8 `Slice` values, and positions are byte
offsets rather than UTF-16 indexes.

Inputs are not validated as UTF-8. The JDK assigns no meaning to malformed
UTF-8, so malformed input is garbage in, garbage out: Regulator makes no promise
about how a Java pattern matches it. A pattern must be valid UTF-8: one that is
not throws `RegexpParseException` with error code `BAD_UTF8` at its first
invalid byte.

```java
JavaRegexp regexp = JavaRegexp.compile(
        Slices.utf8Slice("error: ([a-z]+)"),
        JavaRegexp.Options.defaults().setCaseInsensitive(true));
RegexpMatcher matcher = regexp.matcher(Slices.utf8Slice("ERROR: timeout"));
if (matcher.find()) {
    Slice reason = matcher.group(1);
}
```

Use `regexp.find(input)` to check for a match, and `regexp.count(input)` to
count non-overlapping matches. Counting includes empty matches and
uses the same UTF-8 code-point advancement as this library's `matcher.find()`.
These operations do not retrieve capture values. Use a matcher when captures
are required, or `regexp.forEachMatch(input, consumer)`, which passes each
match's boundaries to a consumer, when only boundaries are; see
[Matching APIs](../REGULATOR_API.md#matching-apis).

Counting is not always allocation-free. The first call may initialize cached
tables, and patterns without a specialized counting path create a matcher and
workspace on each call. Iterating with a matcher can cost less for short inputs
or one-off counts; reusing that matcher can also avoid workspace allocations.
Compare the complete operation on your workload.

`FilteredJavaRegexp` prefilters a large collection of Java patterns by the
literal atoms each one requires; see
[Multi-pattern matching](../REGULATOR_API.md#multi-pattern-matching). Its atoms
for a pattern can differ from those `FilteredRe2` gives the same pattern: it
canonicalizes atoms and text with Java's case classes, and Java's `\s` also
matches the line tabulation, as
[Language-Specific Filtered Collections](../../../REGULATOR_DECISIONS.md#language-specific-filtered-collections)
records.

## Matching

A matcher region set with `matcher.reset(input, start, end)` behaves like a JDK
`Matcher.region` with default bounds: anchors and boundary assertions see only
the region. As in the JDK, `$` and `\Z` still read the CR before the region,
so outside Unix-lines mode (`(?d)`) they do not match at the start of a
nonempty region that starts on the LF of a CR LF.

A range overload such as `regexp.find(input, start, end)` searches
`[start, end)` but keeps the whole Slice as assertion context, so it behaves
like a JDK region with transparent, non-anchoring bounds. `^` does not match at
the range start unless it is the input start, and `\bb` does not match `b` in
the range `[1, 2)` of `ab`.

As in the JDK, `matcher.find(start)` resets the region to the whole input
before it searches from `start`. After a failed `find`, `matches`, or
`lookingAt`, the next `find()` searches again from the end of the last match,
or from the region start when nothing has matched since the last reset. The
JDK's backtracker can move that resume point inside `?`, `{n,m}`, lazy
quantifiers, and repeated groups; Regulator does not, so on `123 45 x`, after
`find(4)` fails, the next `find()` finds `123` for both `\d{3}` and `\d\d\d`,
while the JDK finds it only for `\d\d\d`. After an empty match at the region
end, `find()` and every later `find()` fail without searching, as in the JDK.
The JDK's `start()` and `end()` then still report that empty match while
`group()` returns null; Regulator throws, as after any failed `find()`.

A capture inside a repeated group reports the last iteration the match used.
The JDK runs a repetition of a group whose body has no alternation, optional
part, or variable count as a group loop that never restores the captures
inside it, so they can keep values from abandoned iterations, back-offs, or
failed attempts: on `aab`, `(?:(a))*ab` reports group 1 at `[1, 2)` in the
JDK and `[0, 1)` here. A greedy variable count of a capturing group inside
another repetition writes the group again as it backs off, over a later
iteration: on `aaa`, `(?:(a){1,2})*` reports `[1, 2)` in the JDK and `[2, 3)`
here. A linear-time engine keeps no record of abandoned iterations, so
Regulator does not reproduce these values, and the JDK's own answer changes
under equivalent rewrites: `(?:(a|a))*ab` reports `[0, 1)` there too.

Positions are UTF-8 byte offsets, so a match the JDK finds only between the
surrogates of a supplementary character, such as `(?U)\B` on U+10400, is not
found.

## Supported constructs

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, quoted literals, and character classes |
| Composition | Concatenation and ordered alternation with `|` |
| Repetition | Greedy and reluctant `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}` |
| Groups | Numbered captures, `(?<name>...)`, and noncapturing groups |
| Anchors | `^`, `$`, `\A`, `\Z`, and `\z`, including Java final-terminator and multiline behavior |
| Boundaries | Combining-aware `\b` and `\B` in ASCII and Unicode-character-class modes |
| Character classes | Union, nested intersection, subtraction, negation, quoted atoms, ranges, and Java's empty intersection operands |
| Predefined classes | ASCII and Unicode forms of digit, whitespace, word, horizontal-whitespace, vertical-whitespace, and POSIX classes |
| Unicode properties | Categories, scripts, blocks, binary properties, and `java...` properties from the pinned Unicode 18.0 database |
| Escapes | Quoting, hexadecimal, Unicode, octal, control, named-code-point, horizontal-whitespace, and vertical-whitespace escapes; a backslash also escapes any character other than an ASCII letter or digit |
| Inline flags | `d`, `i`, `m`, `s`, `u`, `U`, and `x`, including scoped forms; the canonical-equivalence flag `c` may be cleared, as in `(?-c)` and `(?c-c)`, but `(?c)` raises `UNSUPPORTED_CONSTRUCT` |

As in the JDK, `\Q...\E` quotes are rewritten into escapes before the pattern
is parsed, without regard to character classes or comments. An unfinished
escape before an empty quote therefore reads on past it, so `\x4\Q\E1` matches
`A`, and a quote opened inside a comment escapes the text after the comment
ends. Error offsets refer to the pattern as written.

In comments mode, whitespace and comments are skipped exactly where the JDK
skips them, which is not everywhere. `(?x)a{1 2}` is `a{12}`, but `(?x)a{ 1}`
is an error; `(?x)( ?<n>a)` is a named group, but `(?x)(? <n>a)` is an error.
In a character class, an `&` that whitespace or a comment separates from a
character other than `&` is dropped, so `(?x)[& ]x]` matches `]` and `x`. As
in the JDK, the class resumes one character before that next character. When a
comment after the `&` ends at a line terminator other than LF or CR, such as
U+2028, the terminator is a class member; if the comment has text after `#`,
its last character is one too.

As in the JDK, a class collects its single characters below U+0100 separately
from its other members, and an intersection reads them when the class closes.
An empty operand after `&&` keeps those characters when they are all the class
has so far, keeps only the last member when that member was stored separately,
and is otherwise an error, so `[ab&&]` matches `a` and `b`, `[bā&&]` matches
only `ā`, and `[\db&&]` is an error. Under Unicode case folding, a few of those
characters, such as `k` and `s`, count as other members.

As in the JDK, a count with no atom before it repeats the empty match, so
`{2}x` matches `x`. A count in atom position does so even right after another
repetition, so `x{2}{3}` matches `xx`. Leading `*`, `+`, and `?` are errors.

As in the JDK, a repetition whose body can match the empty string ends on an
iteration that consumes nothing, even before its minimum count is reached. So
`(?:^a?){2}b` does not match `ab`: the greedy first iteration takes the `a`,
but then the second iteration's `^` fails. The first iteration then matches
empty at `^`, which ends the repetition, and `b` does not match the `a`.
Each iteration, greedy or lazy, also runs the body from its start, so a
repetition nested in it starts its count over: `(?:a*?|ab)*?b` matches `aab`
in `aabb`.

Repetition counts are limited to 1,000. The implementation preserves Java's
final-terminator behavior, multiline CRLF handling, Unix-lines mode, Unicode
case folding, and Unicode character classes.

Unicode property membership is the JDK's computation over Regulator's pinned
Unicode 18.0 database, so it is the same on every JVM. Unicode case folding
uses Java's rule, which puts code points whose upper case has the same lower
case in one class, applied to the database's simple case mappings. Word
boundaries read the database's word characters, nonspacing marks, letters, and
digits by the same computations. Named code points `\N{name}` accept the names
of `Character.codePointOf`, built from the database's character names and
blocks.

On a JVM with an older Unicode version, characters that Unicode added since
then, and the case partners they joined, have properties, folds, and word
boundaries in Regulator but not in `Pattern`, and names that Unicode added
since then, such as the script `Seal` and the names of new characters in
`\N{name}`, are accepted only by Regulator. On Java 25 more results differ
from `Pattern`. Unicode 17.0 changed two for older characters: U+0295 is `Lo`
rather than lowercase, and 689 code points that are not emoji, such as U+2605
BLACK STAR, are not `\p{IsExtended_Pictographic}`. And JDK 25's `Pattern`
lacks case-insensitive matches that JDK 26 added: it does not match `(?iu)ß`
or `(?iu)[ß]` against `ẞ`, and its ranges lack the closing characters
described below, so `(?iu)[ς-ς]` matches `σ` only on JDK 26.

Property names are resolved by `Pattern`'s rules. A name may take one of the
prefixes `In`, `Is`, `gc=`, `general_category=`, `sc=`, `script=`, `blk=`, or
`block=`. A name without a prefix is a General_Category short name, `LD`, `L1`,
`all`, a POSIX class, or a `java...` property, so a script needs `Is`, `sc=`,
or `script=`, as in `\p{IsLatin}`, and `\p{Latn}` and `\p{Uppercase_Letter}`
are errors. Under Unicode character classes, a POSIX name without a prefix may
be written in any case, such as `\p{lower}`.

Case-insensitive matching folds each construct as JDK 26's `Pattern` does.
Under Unicode case folding, a literal character, alone or in a class, matches
its whole case class, so `(?iu)[K]` matches the Kelvin sign. A range matches a
character when the character, its upper case, or the lower case of its upper
case is in the range, so `(?iu)[A-Z]` matches neither the Kelvin sign nor `İ`.
A range also matches a character when its upper case, or the lower case of its
upper case, is one of the range's closing characters. A closing character is
Unicode's simple case fold of a character in the range that lies outside the
range and does not map back to that character by upper or lower case, such as
`σ` for final sigma `ς`, so `(?iu)[ς-ς]` matches `σ` and `Σ`. `Pattern` also
takes `i` as the fold of `İ`, and `I` as that of `ı`, so `(?iu)[ı-ı]` matches
`I` and `i` but not `İ`. Case-insensitive matching never folds a predefined
class, such as `\w`, or a property, so `(?iu)\w` does not match the Kelvin
sign; `Pattern` itself defines a few properties, such as `\p{Lower}`, to match
more case-insensitively.

`find`, `lookingAt`, and `matches` have the same high-level meaning as their JDK
counterparts. Captures are returned as zero-copy Slice views.

## Compilation options

`JavaRegexp.Options.defaults()` creates chainable options corresponding to the
supported Java compile flags:

- Unix lines
- case-insensitive matching
- comments
- multiline matching
- literal patterns
- dot-all
- Unicode case
- Unicode character classes

`setByteFrequencies` chooses which literal byte an unanchored search scans for;
it affects speed, not results. It also ranks the folded byte pairs and folded
runs that case-insensitive prefix scans probe, and decides whether a find scans
for a folded run behind a leading assertion's literal in place of that literal,
using English text frequencies under the default. See
[Byte frequencies](../REGULATOR_API.md#byte-frequencies).
`setGenerateBytecode` compiles an eligible pattern's scan plan
into its own class; it also affects speed, not results. See
[Generated bytecode](../REGULATOR_API.md#generated-bytecode). Compilation copies
the pattern and snapshots the option values.

`JavaRegexp.parse(pattern, options)` applies the same compile flags to check a
pattern and read its capture metadata without compiling it; see
[pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata).

## Unsupported features

The following valid Java constructs are currently rejected or have no compile
option:

- lookahead and lookbehind
- numeric and named backreferences
- atomic groups and possessive quantifiers
- the previous-match boundary `\G`
- the linebreak escape `\R`
- the grapheme cluster `\X` and the grapheme cluster boundary `\b{g}`
- lone surrogate escapes such as `\uD800`, `\x{DC00}`, or `\N{HIGH SURROGATES D800}`
- canonical equivalence
- repeated captures whose body can match the empty string
- repetitions above 1,000

`\C` is not Java syntax and is reported as an invalid escape rather than an
unsupported Java feature. Invalid or duplicate group names are also syntax
errors.

Compilation throws `RegexpParseException` with an error code, a feature-specific
message when the construct is recognized, and a byte offset when known. There is
no fallback to `Re2.compile`, `TrinoRegexp`, or the JDK engine.

See [Unsupported Regular-Expression Features](UNSUPPORTED_FEATURES.md) for the
design reasons and future-support policy.
