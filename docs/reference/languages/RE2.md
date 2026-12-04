# RE2 pattern language

**Compiler:** `Re2.compile(pattern)`

Use `Re2` for patterns written in the RE2 language. A Java or Trino pattern may
also compile, but that does not guarantee the same matching behavior.

Patterns and inputs are `Slice` values. UTF-8 mode reports byte offsets relative
to the logical Slice. Latin-1 mode treats each input byte as one character.

```java
Slice input = Slices.utf8Slice("key=42");
RegexpMatcher matcher = Re2.compile(Slices.utf8Slice("(?<key>[a-z]+)=([0-9]+)"))
        .matcher(input);
while (matcher.find()) {
    Slice key = matcher.group("key");
    Slice value = matcher.group(2);
}
```

Use `pattern.find(input)` to check for a match, and `pattern.count(input)` to
count non-overlapping matches. Counting includes empty matches and
advances as `matcher.find()` does: one UTF-8 code point after an empty
match, or one byte in Latin-1 mode. Counting and `matcher.find()` both skip the
empty matches that `setUtf8EmptyMatchBoundaries(true)` and
`setEmptyMatchAfterMatch(false)` filter. These operations avoid retrieving
captures and can use more specialized paths than matcher iteration.
`pattern.forEachMatch(input, consumer)` passes each match's boundaries, the
ones `matcher.find()` finds, to a consumer; see
[Matching APIs](../REGULATOR_API.md#matching-apis).

Counting is not always allocation-free. The first call may initialize cached
tables, and patterns without a specialized counting path create a matcher and
workspace on each call. Iterating with a matcher can cost less for short inputs
or one-off counts; reusing that matcher can also avoid workspace allocations.
Compare the complete operation on your workload.

`FilteredRe2` prefilters a large collection of RE2 patterns by the literal
atoms each one requires; see
[Multi-pattern matching](../REGULATOR_API.md#multi-pattern-matching). Its atoms
can be longer than upstream `FilteredRE2`'s and are numbered differently, as
[Prefilter Atoms](../../../REGULATOR_DECISIONS.md#prefilter-atoms) records.

## Supported constructs

| Category | Constructs |
|---|---|
| Atoms | Literals, `.`, character classes, negated classes, and `\C` for one byte |
| Composition | Concatenation and ordered alternation with `|` |
| Repetition | `*`, `+`, `?`, `{n}`, `{n,}`, and `{n,m}`, including reluctant forms |
| Groups | Numbered captures, `(?P<name>...)`, `(?<name>...)`, and noncapturing `(?:...)` groups |
| Anchors | `^`, `$`, `\A`, `\z`, ASCII word boundary `\b`, and non-boundary `\B` |
| Character classes | Ranges, negation, ASCII POSIX classes, ASCII Perl classes, and Unicode properties from the pinned database |
| Escapes | C-style escapes, octal and hexadecimal escapes, Unicode escapes, and `\Q...\E` quoting |
| Inline flags | `i`, `m`, `s`, and `U`, including scoped forms and flag removal |

Counted repetitions reject minimum or maximum counts above 1,000. Unbounded
forms such as `x*` and `x{3,}` remain supported.

Unicode property groups default to upstream's: `\pL`, `\p{Name}`, `\p{^Name}`,
`\PL`, and `\P{Name}` name a General_Category value, the union of a major
class such as `L`, a script under its long name such as `Greek`, or `Any`, with
an exact, case-sensitive match. Unassigned code points are in no group except
`Any`, so `\p{C}` is `Cc`, `Cf`, `Co`, and `Cs`. The groups hold Unicode 18.0
data from Regulator's pinned database on every JVM, where upstream's tables are
Unicode 15.1 data, so scripts and characters added since then, such as Garay,
match only in Regulator, and code points Unicode has reclassified since then,
such as U+0295 from `Ll` to `Lo` and U+1171E from `Mn` to `Mc`, are in
different groups. Case-insensitive matching uses Unicode 18.0 simple case
folding, upstream RE2's rule, on every JVM:
`(?i)k` matches the Kelvin sign, but `(?i)i` matches neither dotted capital `İ`
nor dotless small `ı`. Upstream's tables are Unicode 15.1 data, so characters
added since then fold only in Regulator. See
[`UNICODE.md`](../../integrations/UNICODE.md).

With `Re2.Options.setExtendedUnicodeProperties(true)`, `\p` and `\P` resolve
names as the Rust language does, over the same pinned database: the
properties, loose name matching, and `name=value`, `name:value`, and
`name!=value` forms of [Unicode properties](RUST_REGEXP.md#unicode-properties).
RE2 keeps its `\p{Cs}` group, which the crate leaves out, and its `\p{^...}`
negation. Every name the default lookup accepts keeps its group under the
option except `C`, which gains the unassigned code points: `^\pC$` matches
U+0378 only with the option set.

An explicit letter pair such as `[Kk]` matches only its two letters, including
inside an alternation. Regulator's `[Kk]|x` does not match the Kelvin sign;
pinned upstream RE2's alternation factoring widens the pair to include it.

## Compilation options

`Re2.Options.defaults()` selects UTF-8, Perl-like RE2 syntax, case-sensitive
leftmost-first matching, and the default memory budget.

`Re2.Options.posix()` selects POSIX syntax and leftmost-longest matching.
`Re2.Options.latin1()` selects Perl-like syntax over Latin-1 bytes.

The chainable options can also control the memory budget, syntax mode, encoding,
literal parsing, newline behavior, captures, case sensitivity, Perl classes,
word boundaries, one-line mode, and leftmost-longest matching.

`setNeverCapture` makes every group non-capturing, named groups included,
where upstream RE2's parser keeps named groups capturing.

`setExtendedUnicodeProperties(true)` resolves `\p` and `\P` names as the Rust
language does; see [Supported constructs](#supported-constructs).

`setAnyByteEscape(false)` rejects RE2's `\C` any-byte escape in both UTF-8
and Latin-1 modes; in UTF-8 mode, that keeps non-empty matches from consuming
raw bytes inside multi-byte UTF-8 characters.

`setUtf8EmptyMatchBoundaries(true)` makes a UTF-8 search skip an empty match,
such as `\B`, that splits a valid multi-byte character, or fail it when the
search is anchored. The characters are those of the whole Slice for a one-shot
search and of the region for a matcher. The search filters the match it
selected, so a skipped empty alternative can shadow a `\C` alternative at the
same offset; pair the option with `setAnyByteEscape(false)` so no match on
valid UTF-8 input can split a character of the search context. A matcher's
region edges count as boundaries, so a caller who needs whole-Slice boundaries
must not start or end a region inside a character. A search that finds an
empty match splitting a character searches again one byte later, so one search
of a pattern that can match empty can take time quadratic in its input.
`FilteredRe2` honors the option when it verifies candidates. A UTF-8 `Re2Set`
in `FIND` mode reports no spans to filter, so with this option its `add`
rejects a pattern whose structure allows an empty match.

`setEmptyMatchAfterMatch(false)` makes `RegexpMatcher.find()` and the pattern's
`count()` and `forEachMatch()` skip an empty match at the end offset of the
previous match, as `replaceAll()` and upstream RE2's `GlobalReplace` do. On
malformed UTF-8, each still steps past an empty match as it does without the
option. By default they keep the JDK's rule and return that empty match.
`Re2Set` ignores this option.

`setByteFrequencies` chooses which literal byte an unanchored search scans for;
it affects speed, not results. It also ranks the folded byte pairs and folded
runs that case-insensitive prefix scans probe, and decides whether a find scans
for a folded run behind a leading assertion's literal in place of that literal,
using English text frequencies under the default. See
[Byte frequencies](../REGULATOR_API.md#byte-frequencies).

`setGenerateBytecode` compiles an eligible pattern's scan plan
into its own class; it also affects speed, not results. Latin-1 and
longest-match patterns have no scan plan, so the option leaves them unchanged.
See [Generated bytecode](../REGULATOR_API.md#generated-bytecode). Compilation
copies the pattern and snapshots the option values.

`Re2.parse(pattern, options)` applies the same syntax options to check a
pattern and read its capture metadata without compiling it; see
[pattern validation and capture metadata](../REGULATOR_API.md#pattern-validation-and-capture-metadata).

## Unsupported features

RE2 intentionally excludes constructs such as backreferences, lookaround,
atomic groups, possessive quantifiers, recursive patterns, conditionals, and
embedded code. `\G`, `\Z`, and `\R` are also not part of the RE2 language.

See the [RE2 syntax reference](https://github.com/google/re2/wiki/Syntax) for a
complete syntax table. See
[Unsupported Regular-Expression Features](UNSUPPORTED_FEATURES.md) for why
these features are absent today and how future support would be evaluated.
