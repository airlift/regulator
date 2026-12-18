# Unicode data policy

Regulator uses one pinned **Unicode 18.0.0** database for Unicode properties
and case folding in all four regex languages, word boundaries in Java, Rust
and Trino, and Java's `\N{name}`. RE2 word boundaries always use ASCII.
Upgrading the JVM leaves those results unchanged.
SQL `LIKE` compares literal bytes and counts UTF-8 characters without property
or case-folding tables.

For the binary database format, runtime caching, and the procedure for moving
to a new Unicode version, see
[`tools/unicode-database/README.md`](../../tools/unicode-database/README.md).
For how this pinned version compares with each language's authority, see
[Language Authorities](../../REGULATOR_DECISIONS.md#language-authorities).

## Policy by language

The pinned database holds Unicode data only; each language applies its own
syntax, property naming rules, and case-folding semantics on top of it:

| Language | `\d`, `\s`, `\w` and `\b`/`\B` | Unicode properties (`\p`/`\P`) | Case folding (`(?i)`) | Filtered-collection canonicalization |
|---|---|---|---|---|
| [`RustRegexp`](../reference/languages/RUST_REGEXP.md#unicode) | Unicode by default (`\w` UTS #18, `\d` `Nd`, `\s` `White_Space`); ASCII with `(?-u)` | Rust crate names and loose matching: categories, scripts, `Script_Extensions`, cumulative `Age`, break properties, binary properties + `Bidi_Mirrored` | Simple case folding (`CaseFolding.txt` C and S); ASCII with `(?-u)` | Simple case folding |
| [`Re2`](../reference/languages/RE2.md#unicode) | ASCII by default; in UTF-8 mode `(?i)` adds the Kelvin sign `K` and long s `ſ` to `\w`, and boundaries stay ASCII | Outside POSIX mode only. Default: exact short category names (except `Cn`), major classes (`C` excludes `Cn`), long script names, `Any`. With `setExtendedUnicodeProperties(true)`: Rust names plus `\p{Cs}` and `\p{^...}` (`C` includes `Cn`) | Simple case folding (C and S) in UTF-8 mode; ASCII in Latin-1 mode | Simple case folding (UTF-8); ASCII lowercasing (Latin-1) |
| [`JavaRegexp`](../reference/languages/JAVA_REGEXP.md#unicode) | ASCII by default (combining-aware `\b`/`\B`); Unicode with `(?U)` | JDK 26 `Pattern`/`Character` categories, scripts, blocks, binary properties, POSIX classes, `java...` properties, and `\N{name}` (`Character.codePointOf`) | ASCII by default; JDK 26 simple case mappings and range closing characters with `(?u)` or `(?U)` | Java case classes |
| [`TrinoRegexp`](../reference/languages/TRINO_REGEXP.md#unicode-data-and-case-folding) | ASCII shorthand sets. Boundaries use the UTS #18 word set without `Join_Control`, plus `²³¹¼½¾` | Pinned jcodings naming rules (ASCII case-insensitive, no spaces/`-`/`_`) for categories, scripts, blocks (`In...`), binary properties (except `Bidi_Mirrored`), cumulative `age=`, Trino's 18 `java...` names, and pinned Joni's Unicode POSIX names | Full case folding (`CaseFolding.txt` C and F, including multi-code-point folds such as `ß` and `ss`) | Full case folding (`ß` and `ẞ` canonicalize to `ss`) |

The pinned authorities use older data. [Upstream RE2](../reference/languages/RE2.md#differences-from-upstream-re2)
uses Unicode 15.1 and the [Rust crate](../reference/languages/RUST_REGEXP.md#unicode-properties)
uses 16.0. New simple folds involve newly assigned characters, so they do
not change which older characters fold together.
[Trino's Joni](../reference/languages/TRINO_REGEXP.md#unicode-version-and-property-table-differences)
uses Unicode 6.1 property tables and 4.1 folding tables.

## Differences from the JDK

Java property membership (and Trino's `java...` properties), Java's `\N{name}`
character names, and the case conversions that normalize Java property and
character names use JDK 26's rules over Regulator's pinned Unicode 18.0
database. They agree with `Character`, `String`, and `Pattern` on the running
JDK's Unicode version (Unicode 16.0 on Java 25, Unicode 17.0 on Java 26) except
for:

- characters, scripts, blocks, and character names added after the JDK's
  Unicode version, such as the Unicode 18.0 scripts `Jurchen` and `Seal` and
  their blocks;
- `U+0295` (`LATIN LETTER PHARYNGEAL VOICED FRICATIVE`), which Unicode 17.0
  reclassified from `Ll` to `Lo` (so Regulator does not treat it as lowercase,
  even when running on Java 25);
- 689 non-emoji code points (such as `U+2388` `HELM SYMBOL` and `U+2605`
  `BLACK STAR`) removed from `Extended_Pictographic` in Unicode 17.0;
- case mappings added from older characters to newer ones, such as `U+0277`
  uppercasing to `U+A7DD`. Neither character is ASCII, so this mapping leaves
  property and character name lookup unchanged.

Java case-insensitive matching also follows JDK 26's `Pattern` rules, so on
Java 25 it differs where JDK 26 changed `Pattern` (such as `ß`/`ẞ` folding and
range closing characters); see
[Differences from JDK 26](../reference/languages/JAVA_REGEXP.md#differences-from-jdk-26).

## Unicode data versus language semantics

The pinned database provides facts about code points: general category, script,
script extensions, block, age, break properties, binary properties, simple and
full case mappings and case folding, and character names.

Each regex compiler decides how its syntax uses those facts — for example,
whether `\d`, `\s`, and `\w` are ASCII or Unicode, which property spellings and
aliases are accepted, how `(?U)` behaves, how malformed UTF-8 is handled, and
which constructs are unsupported. Keeping RE2's ASCII `\w` or Trino's pinned
jcodings property spellings is a language rule, not a separate Unicode database.
