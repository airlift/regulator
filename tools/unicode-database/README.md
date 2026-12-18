# Unicode database generator

`generate.py` builds the pinned Unicode data that Regulator reads at runtime
from Unicode Character Database (UCD) files. It is a maintenance tool, separate
from the Maven build and the published JAR. For the user-facing per-language
Unicode policy and JDK differences, see
[`docs/integrations/UNICODE.md`](../../docs/integrations/UNICODE.md).

The JAR carries two binary resources in
`src/main/resources/io/airlift/regulator/unicode/`:

- `unicode-18.0.0.bin` — properties, aliases, case mappings/folding, and
  control names.
- `unicode-names-18.0.0.bin` — character names, loaded only for Java's
  `\N{name}`. Consumers that do not need character-name lookups can omit this
  resource.

No UCD text file is committed. [`manifest.txt`](manifest.txt) pins the
unicode.org URL and SHA-256 of each input file; the version in those URLs is
the database version. The header comment of [`generate.py`](generate.py)
documents the binary format.

## Database contents

| UCD source file(s) | Stored data | Consumers |
|---|---|---|
| `CaseFolding.txt` | Simple case-folding orbits (statuses C and S) and multi-character full folds (status F) | `CaseFolding` (RE2, Rust, Trino simple/full folding; Java range closing folds), `AtomCanonicalization` |
| `UnicodeData.txt`, `SpecialCasing.txt` | Simple upper/lower mappings, unconditional multi-character upper/lower mappings, `General_Category`, `Bidi_Mirrored`, `Name`, control `Unicode_1_Name` | `CaseFolding.JAVA`, `UnicodeCase` (Java name normalization), `UnicodeGroups`, `JavaCharacterNames` |
| `Scripts.txt`, `Blocks.txt`, `DerivedAge.txt` | `Script`, `Block`, and `Age` ranges | `UnicodeGroups`, `RegexpParser`, `JavaUnicodeProperties`, `TrinoUnicodeProperties`, `RustUnicodeProperties`, `TestJdkUnicodeAgreement` |
| `PropList.txt`, `DerivedCoreProperties.txt`, `emoji/emoji-data.txt` | Every binary property (excluding enumerated `Indic_Conjunct_Break`) | `UnicodeGroups`, `JavaUnicodeProperties`, `TrinoUnicodeProperties`, `RustUnicodeProperties` |
| `ScriptExtensions.txt`, `auxiliary/{Grapheme,Word,Sentence}BreakProperty.txt` | `Script_Extensions` and break properties | `RustUnicodeProperties`, `Re2` extended properties |
| `PropertyAliases.txt`, `PropertyValueAliases.txt` | Property names/aliases and value aliases (`gc`, `sc`, `age`, break properties; script short names) | `JavaUnicodeProperties`, `TrinoUnicodeProperties`, `RustUnicodePropertyTables` |

## Runtime design and caching

`UnicodeDatabase` reads each binary resource once on first use and decodes each
section lazily on its own first use. No production table is generated at Maven
build time, and nothing reads Unicode data from the build or runtime JDK.

- **Property resolution and caching.** `UnicodeGroups` builds immutable
  `CharClass` values from stored ranges and caches them by canonical identity
  for concurrent compilation. Each frontend layers its own names on top:
  `RegexpParser.Parser.lookupUnicodeGroup` (RE2 default),
  `RustUnicodeProperties` / `RustUnicodePropertyTables` (Rust and RE2 extended
  properties),
  `JavaUnicodeProperties` (Java and Trino's `java...` properties),
  `TrinoUnicodeProperties` (Trino non-POSIX properties), and
  `TrinoRegexpParser` (Trino POSIX names). Compiled character classes and
  case-fold expansions become engine instructions; matching them performs no
  property lookup.
- **JDK formula fidelity.** `JavaUnicodeProperties` computes each JDK property
  by the JDK's own formula over the database even when the database stores a
  corresponding property such as `White_Space` or `Alphabetic`. The class
  documents the JDK-specific code points and three earlier block names.
  `IsWhite_Space` combines separators with U+0009–000D and U+0085.
  `javaWhitespace` excludes the no-break spaces U+00A0, U+2007, and U+202F
  from the separators and adds U+0009–000D and U+001C–001F. `IsAlphabetic`
  combines letters, letter numbers, and `Other_Alphabetic`.
- **Name resolution.** `JavaCharacterNames` trims characters up to U+0020 and
  uppercases the name as `Character.codePointOf` does. It accepts UnicodeData
  names, controls' `Unicode_1_Name` (with `BEL` for U+0007 and figment names for
  U+0080, U+0081, and U+0099), and the JDK's block and hex form for other
  assigned characters (`CJK UNIFIED IDEOGRAPHS 4E00`). It rejects other
  aliases and derived range names such as `CJK UNIFIED IDEOGRAPH-4E00`.
  `UnicodeCase` applies simple mappings and unconditional `SpecialCasing.txt`
  mappings to Java names. Non-ASCII input can map to ASCII (`ß` to `SS`).
  Lowercasing omits `Final_Sigma`, the one locale-independent condition,
  because it chooses between two sigmas that never occur in ASCII names.
  Trino property names are ASCII-only and Trino capture names forbid leading
  `Nd`.
- **Character-names encoding.** `unicode-names-18.0.0.bin` stores a word
  dictionary (the 127 most frequent words take one-byte indexes) plus
  prefix-shared token sequences with a single token for trailing code-point
  suffixes, compressing the 41,232 Unicode 18.0 names from 1.1 MB of text to
  247 KB (vs. 437 KB for plain front coding). Decoding on first `\N{name}`
  builds word/index arrays and a lookup table (~1 MB heap).
- **Case-folding tables.** Each `CaseFolding` rule builds its simple-fold and
  orbit-successor two-stage tables once on first use (first case-folded compile
  or filtered-collection canonicalization/atom build). RE2, Rust, and Trino
  share the simple-folding tables. Java derives its own by applying simple
  uppercase then simple lowercase. Each set of tables takes about 100 KB,
  so a process that folds case in Java and any of the other three languages
  holds two sets. Each table stores deltas only for 256-code-point blocks
  with mappings, plus a shared zero block. Trino's `UnicodeFullCaseFold`
  covers pinned Joni's 103 multi-character folds plus `U+1E9E` and `U+1DF95`.
  It initializes separately on first use, including when folding a filtered atom
  or non-ASCII text.
  Full-fold literals compile to a shared-suffix program graph. Java's range
  closing folds initialize separately for Unicode case-insensitive ranges.
  They use simple folds whose targets do not map back to the source by either
  case mapping, plus the JDK's `İ` to `i` and `ı` to `I`.
- **Word-boundary flags.** A single two-stage `CodePointFlags` table is
  built when a pattern first compiles a Java or Trino word boundary or a
  Unicode word boundary in Rust. It has 4,352 blocks of 256 code points
  deduplicated into 135 stored blocks (~52 KB total), with Latin-1 at offset 0
  for direct lookup. Each byte stores Java/Rust word (`\p{IsWord}`), Trino word
  (Java word without `Join_Control` plus Latin-1 `²³¹¼½¾`), `Mn`, and
  `Character.isLetterOrDigit` flags. Java uses the latter two flags to find
  the base of a nonspacing mark. RE2's ASCII `\b`/`\B` reads no table.
- **Consumers.** `RegexpParser`, `TrinoRegexpParser`, `JavaRegexpParser`,
  `RustRegexpParser`, `CharClassBuilder`, required-match analysis, single-byte
  matcher optimizations, `EmptyOp`, `JavaCharacterNames`, `UnicodeCase`,
  `AtomCanonicalization`, and `Prefilter`.

## Usage

Requires Python 3.9+ and network access to unicode.org. From the repository
root:

```bash
python3 -I tools/unicode-database/generate.py
```

The script downloads each file into `target/unicode-database/<version>/`
(gitignored) and rejects any file whose SHA-256 differs from `manifest.txt`
before parsing it. The script only parses the inputs. The output depends
only on `generate.py`, `manifest.txt`, and the files the manifest pins.
Rerunning with the same inputs produces byte-identical files.

`generate.py` also writes [`generated.txt`](generated.txt) with the generation
key (SHA-256 of `generate.py` and `manifest.txt`, also embedded in both
resources) and the SHA-256 of each resource. The offline test
`TestUnicodeDatabase` fails if `generate.py`, `manifest.txt`, or either resource
drifts from `generated.txt`. Rerun the generator after changing either input.

This command downloads fresh inputs and compares both resources and
`generated.txt` byte-for-byte without changing the source tree.

```bash
python3 -I tools/unicode-database/generate.py --check
```

The [Unicode database workflow](../../.github/workflows/unicode-database.yml)
runs `--check` when the generator, manifest, or resources change. Ordinary
builds never contact unicode.org.

## Correctness contract

The Unicode test suites verify the database and every language layer:

1. `TestUnicodeDatabase` checks the offline generation key, resource digests,
   and section decoding.
2. `TestJdkUnicodeAgreement` checks Java categories, scripts, JDK blocks,
   binary properties, `java...` properties (shared with Trino), Java and Trino
   word-boundary classes, Java character names, name-normalization case
   conversions, and Java case classes against the running JDK at every code
   point assigned in the JDK's Unicode version, allowing only explicitly
   listed changes in later Unicode versions. Case comparisons exclude mappings
   to newer characters. The tests check aliases separately and require a new script
   or block unknown to the JDK to contain no character the JDK assigns.
3. `TestRe2UnicodeClasses` checks default RE2 names against upstream rules.
   `TestRustRegexpGolden` checks Rust property lookup and errors against
   pinned crate fixtures. `TestRe2Options` checks extended RE2 properties
   against those fixtures and `RustRegexp`. Explicit expectations cover
   version differences, including newer names that must keep compiling.
4. `TestCaseFolding` checks closed simple-fold orbits and case mappings
   exhaustively, allowing for dotted and dotless I in RE2 and Trino. It checks
   word membership across each orbit for Java's Unicode `\w` and `\b` and
   Trino's `\b`. `TestUnicodeFullCaseFold` checks Trino's full folds against
   pinned Joni's 103 multi-character folds (plus `U+1E9E` and `U+1DF95`) and,
   on Java 26+, against `String.UNICODE_CASEFOLD_ORDER` for every scalar the
   JDK assigns. The test appends the same non-Latin-1 suffix to both strings
   because JDK 26 compares two Latin-1 strings without folding the micro sign
   to Greek small mu.
5. Test failures name the property or case-equivalence class that changed so
   JDK or Unicode upgrades can be diagnosed directly.

## Moving to a new Unicode version

A version change can affect any result that depends on the database.

1. Download each file in `manifest.txt` from the new version's `ucd/` directory
   into a fresh empty directory under `target/` (never into the source tree):

   ```bash
   version=19.0.0
   mkdir -p target && mkdir "target/ucd-${version}" \
           "target/ucd-${version}/auxiliary" "target/ucd-${version}/emoji"
   for file in Blocks.txt CaseFolding.txt DerivedAge.txt \
           DerivedCoreProperties.txt PropList.txt PropertyAliases.txt \
           PropertyValueAliases.txt ScriptExtensions.txt Scripts.txt \
           SpecialCasing.txt UnicodeData.txt \
           auxiliary/GraphemeBreakProperty.txt \
           auxiliary/SentenceBreakProperty.txt \
           auxiliary/WordBreakProperty.txt emoji/emoji-data.txt; do
       curl -sSfL -o "target/ucd-${version}/${file}" \
           "https://www.unicode.org/Public/${version}/ucd/${file}"
   done
   shasum -a 256 "target/ucd-${version}"/*.txt \
           "target/ucd-${version}"/auxiliary/* "target/ucd-${version}"/emoji/*
   ```

2. Replace each URL and SHA-256 in `manifest.txt`.
3. Run `python3 -I tools/unicode-database/generate.py`. Unparseable rows, new
   statuses, broken assumptions documented in `generate.py`, or added/dropped
   binary properties fail the generator; review any new property before adding
   it to the generator's list, and change the parser only for a documented UCD
   format change.
4. Delete the previous `unicode-<version>.bin` and
   `unicode-names-<version>.bin`, and update `UnicodeDatabase.UNICODE_VERSION`.
5. Update the version stated in both copies of `LICENSE-unicode.txt`.
6. Update the version named in docs, filtered-collection Javadoc, and this
   README (`git grep -n '18\.0'` lists them).
7. Run the complete test suite. Verify that `UnicodeGroups.alphabetic()` still
   equals the database's `Alphabetic`, explain every changed result, record
   accepted differences in `REGULATOR_DECISIONS.md` and the language
   references, and list in `TestJdkUnicodeAgreement` every change to a
   character already assigned in the JDK's Unicode version.
8. Check the Rust golden fixtures: add expected differences for new property or
   value names in `TestRustRegexpGolden`, and replace any hand-written case
   whose characters changed, as described in
   [Unicode versions](../rust-regex-golden/README.md#unicode-versions).

## License

The UCD files and the data derived from them are covered by the Unicode License
v3 in [`LICENSE-unicode.txt`](../../LICENSE-unicode.txt).
