# Test map

Use the [testing guide](../testing.md) for commands and the
[language authorities](../../REGULATOR_DECISIONS.md#language-authorities)
for the rules and exceptions. The table lists the available oracles.

| Language | Oracle | Fixtures | Tests |
|---|---|---|---|
| RE2 | Pinned C++ RE2 goldens from `tools/re2-golden` | `upstream_public_match.jsonl`, `upstream_nested_nullable_match.jsonl`, `upstream_public_options.jsonl`, `testing/native_longest_boundary.jsonl`, `testing/random_agreement_*.tsv.gzip` | `TestUpstreamPublicMatch`, `TestUpstreamPublicOptions`, `TestNativeLongestBoundaryAgreement`, `TestRandomAgreement`, `TestRe2Fuzz`, and the upstream tests below |
| Trino regexp | Trino's Joni, `io.airlift:joni:2.1.5.3`, as a live test dependency, and checked-in Trino function results | `trino-function-cases.tsv` | `TestTrinoRegexpLanguage`, `TestTrinoRegexpMatcher`, `TestTrinoRegexpFunctions`, `TestTrinoRegexpDifferential`, `TestTrinoRegexpFuzz` |
| Java | The running JDK's `java.util.regex`, `Character`, and `String` | None | `TestJavaRegexpDifferential`, `TestJdkUnicodeAgreement`, `TestJavaRegexpFuzz` |
| Rust | Pinned `regex` crate goldens from `tools/rust-regex-golden` | `rust-regex-*.jsonl` | `TestRustRegexpGolden`, `TestRustRegexpFuzz` |
| Trino LIKE | Pinned Trino `LikeMatcher` with optimization disabled (optimized results also recorded), subject to the [supplementary-literal and malformed-input rules](../reference/languages/TRINO_LIKE.md#utf-8-and-malformed-input) | `trino-like-corpus.tsv` | `TestTrinoLikeCorpus`, `TestTrinoLikeFuzz` |

Fixtures are under `src/test/resources/io/airlift/regulator`.
See [fuzz tests](../testing.md#fuzz-tests) to enable optional live oracles.
Java tests use the running JDK. The current JDK release defines the contract,
with Regulator's pinned Unicode data. `TestJdkUnicodeAgreement` excludes
inputs and case mappings newer than the running JDK's Unicode version.

`TestTrinoRegexpSyntax` and `TestJavaRegexpSyntax` check
`trino-syntax-cases.tsv` and `java-syntax-cases.tsv`. These fixtures
record what Regulator accepts and rejects. The language authorities can
differ. For example, Joni and the JDK accept lookahead, which Regulator
rejects. Where pinned and modern Joni disagree, the
[Trino reference](../reference/languages/TRINO_REGEXP.md) records which rule
Regulator follows.

## Differential Coverage

For [pinned RE2](../README.md#upstream-source), `Tester.Config.fullMatrix()`
compares each pattern and text across the following cases.

| Dimension | Cases |
|---|---|
| Parse mode | Single-line UTF-8 and Latin-1, multiline UTF-8 and Latin-1, and multiline non-greedy UTF-8 |
| Match kind | First, longest, and full |
| Anchor | Anchored and unanchored, with full matches always anchored |
| Window | Complete text and, for nonempty text, views omitting the first or last byte with the complete text as context |
| Engines | Testing Backtrack, NFA in one pass and in bounded passes, eligible BitState and OnePass |
| DFA | Match agreement, plus forward end and reverse start on success |
| Public `Re2` | Match and capture agreement for first and full |

### Native Fixtures

`Tester` skips public longest matching because it requires a compile option.
`TestUpstreamPublicMatch` sets that option from the native fixture and checks
`Re2.matchInto` results and requested capture spans.

| Input under `tools/re2-golden/` | Fixture | Test |
|---|---|---|
| `public-match-cases.tsv` | `upstream_public_match.jsonl` | `TestUpstreamPublicMatch` |
| `public-options-cases.tsv` | `upstream_public_options.jsonl` | `TestUpstreamPublicOptions` |
| `generate-longest-boundary-corpus.sh` | `testing/native_longest_boundary.jsonl` | `TestNativeLongestBoundaryAgreement` |
| `nested-nullable-cases.tsv` | `upstream_nested_nullable_match.jsonl` | `TestUpstreamPublicMatch` |

- **Public matching** covers first, longest, full, Latin-1, `\C`, NUL, Unicode,
  folding, empty and nonzero windows, anchors, unmatched groups, extra slots,
  and empty matches. Malformed UTF-8 cases check overlong, surrogate,
  out-of-range, stray, and truncated sequences under dot, delimiter runs,
  counted runs, trailing tails, and delimited captures. They include searches
  past rejected bytes and strict ends after a tail.
  `TestCrossLanguageScanPlan` lists the UTF-8 patterns that select a scan plan
  with longest matching off.
  `TestUpstreamPublicMatch` runs their golden cases on those plans.
- **Byte boundaries** pair first and longest results and cover nonzero
  windows, anchors, malformed and truncated UTF-8, split sequences, and Latin-1.
- **Nested nullable loops** check every capture span for one to four greedy
  or lazy quantified groups around alternatives that can match empty.

`TestPublicEngineAgreement` runs `Tester`'s full matrix on its own byte
and boundary patterns and texts, including malformed and truncated UTF-8.

## Upstream Tests

A ported corpus covers the upstream table or test body. Ported parameters
cover the active generator settings. Adapted tests exercise the behavior
through a different Java API. "Not applicable" marks upstream analyses
that Regulator does not use. Check the last column for exceptions.

| Upstream file | Coverage | Java evidence | Scope and exceptions |
|---|---|---|---|
| `string_generator_test.cc` | Ported corpus | `io.airlift.regulator.TestStringGenerator` | None identified. |
| `regexp_test.cc` | Ported corpus | `io.airlift.regulator.TestRegexpAst`, `TestRegexpWalker`, `TestRegexpDump` | Manual reference-count tests are not applicable to Java. |
| `parse_test.cc` | Ported corpus | `io.airlift.regulator.TestUpstreamParseDump`, `TestUpstreamBadRegexps`, `TestUpstreamParseErrorArguments`, `TestUpstreamParseEscape`, `TestUpstreamSyntaxModes`, `TestRegexpParser` | None identified. |
| `simplify_test.cc` | Ported corpus | `io.airlift.regulator.TestUpstreamSimplifyToString`, `TestSimplifier` | Verify future upstream additions when the pin changes. |
| `compile_test.cc` | Ported corpus | `io.airlift.regulator.TestUpstreamCompileDump`, `TestUpstreamCompileByteMap`, `TestUpstreamCompileMemoryBudget`, compiler bug regressions | None identified. |
| `possible_match_test.cc` | Not applicable | None | Matching does not use the `PossibleMatchRange` analysis. |
| `search_test.cc` | Ported corpus and engine matrix | `io.airlift.regulator.TestUpstreamSearch`, direct-engine tests, `Tester` | All 236 rows use the [full matrix](#differential-coverage), subject to engine eligibility. |
| `dfa_test.cc` | Ported corpus and parameters | `io.airlift.regulator.TestUpstreamDfa`, `TestDfaConcurrency`, reverse/context/full-match tests | Exact build, search, concurrency, memory, and reverse parameters are retained. Seven callback rows assert the exact graph dump. Three accepting-loop rows assert the upstream state count and longest boundary because Java represents the accepting loop with its full-match sentinel. Upstream malloc-counter assertions are disabled in the pinned source and are not applicable. |
| `exhaustive_test.cc` | Ported parameters | `io.airlift.regulator.TestExhaustiveAgreement` | All four active Egrep invocations are represented. |
| `exhaustive1_test.cc` | Ported parameters | `io.airlift.regulator.TestExhaustiveRepetition` | All four active repetition invocations are represented. |
| `exhaustive2_test.cc` | Ported parameters | `io.airlift.regulator.TestExhaustiveEdgeCase` | All three active invocations are represented. |
| `exhaustive3_test.cc` | Ported parameters | `io.airlift.regulator.TestExhaustiveCharClass` | Both character-class and both interesting-UTF-8 invocations are represented. |
| `random_test.cc` | Ported parameters with native oracle | `io.airlift.regulator.TestRandomAgreement` | Five groups preserve pattern seed 404, text seed 200, 100 constructions, four wrappers, and 100 texts per wrapped pattern. The 200,000 pinned native cases record exact match and capture results and run through the full Java engine/public matrix. Upstream's null-input probe is not applicable to the null-rejecting Slice API. |
| `charclass_test.cc` | Ported corpus | `io.airlift.regulator.TestUpstreamCharClassBuilder`, `TestCharClassBuilder`, exhaustive character-class tests | All 18 unique rows are covered. Upstream contains one duplicate row. |
| `required_prefix_test.cc` | Ported corpus | `io.airlift.regulator.TestUpstreamRequiredPrefix`, `io.airlift.regulator.TestUpstreamPrefixAccel` | All three upstream test bodies and both case tables are represented. |
| `set_test.cc` | Ported corpus | `io.airlift.regulator.TestRe2Set` | All matching, anchoring, empty-set, prefix, builder, and memory-limit cases are covered. C++ move semantics are not applicable to Java. |
| `filtered_re2_test.cc` | Ported corpus | `io.airlift.regulator.TestFilteredRe2` | All atom, index, Latin-1, empty-pattern, builder, and matching cases are covered. C++ move semantics are not applicable to Java. |
| `re2_test.cc` | Ported corpus and adapted APIs | `TestRe2Api`, `TestRe2Match`, `TestRegexpMatcher`, `TestRe2Rewrite`, `TestRe2NumericParsing`, `TestRe2FullMatchTypes`, `TestRe2BugRegression`, and other `TestRe2*` classes | Applicable matching, rewrite, quoting, UTF-8, options, capture, metrics, error, Unicode, anchor, recursion, and numeric-boundary cases are covered. Consume and find-and-consume use repeated anchored matching and `RegexpMatcher.find()`. C++ `Arg`, reference-wrapper, floating-point conversion, malloc-counter, and lazy-wrapper mechanics are not part of the Java API. |
| `re2_arg_test.cc` | Adapted | `TestRe2MatchResult`, `TestRe2MatchInto`, `TestRe2NumericParsing`, `TestRegexpMatcher` | Java uses capture buffers, `MatchResult`, and `RegexpMatcher` in place of C++ out-parameters. |
| `mimics_pcre_test.cc` | Not applicable | None | Matching does not use the `MimicsPCRE` diagnostic. |

## Fixture Provenance

`testing/upstream_search_test_cases.base64` is the ordered pattern/text table
from `re2/testing/search_test.cc` at the pinned upstream commit, with each byte
string encoded independently as Base64. `TestUpstreamSearch` freezes the
236-row count and the complete resource SHA-256. When the upstream pin changes,
regenerate the rows in source order, preserve C++ byte-string contents exactly,
update the count and checksum together, and review the fixture diff against the
upstream table.

Use the [native generator](../../tools/re2-golden/README.md) for RE2 fixtures.
The default fetch checks the pinned revisions. Verify any source checkouts
you supply yourself before regenerating expectations.

## Test Harnesses

| Upstream helper | Java evidence | Status |
|---|---|---|
| `regexp_generator.cc/.h` | `RegexpGenerator`, `TestRegexpGenerator`, pinned native random corpus generator | Ported for the active random-test groups. Java unit tests also cover the local generator directly. |
| `string_generator.cc/.h` | `StringGenerator`, `TestStringGenerator` | Ported for exhaustive and deterministic random generation. |
| `tester.cc/.h` | `Tester` | Compares the [engines and public calls above](#differential-coverage). Excludes PCRE. |
| `backtrack.cc` | testing-scope `Backtrack` and `TestUpstreamBacktrackSearch` | Testing reference only. |
| `exhaustive_tester.cc/.h` | `TestExhaustiveAgreement`, `TestExhaustiveRepetition`, `TestExhaustiveEdgeCase`, `TestExhaustiveCharClass` | Ported active parameters. |

## Open Correctness Gaps

No applicable pinned-suite case-table or active generated-parameter gap is
currently identified. A future upstream pin or supported-JDK change requires a
new audit rather than assuming this map remains complete.

The RE2 parser imposes no Java-specific capture limit. `TestRegexpParser`
checks stack safety with 10,000 captures. `TestUpstreamCompileMemoryBudget`
checks how much of the budget remains for the DFA after compilation and
the default DFA budget for an unbounded compile.
