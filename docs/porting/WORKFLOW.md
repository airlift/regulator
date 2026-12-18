# RE2 porting workflow

Pinned RE2 defines RE2 syntax and matching and is the default for the
shared engines. Do not infer RE2 behavior from Java's `Pattern`. Porting
RE2's C++ API to Java may change the shape of a call. Preserve which bytes
match, capture boundaries, parse behavior, and resource fallbacks.

For other frontends, check the [language authority](../../REGULATOR_DECISIONS.md#language-authorities)
and documented exceptions. For example, the current JDK's code defines the
supported Java subset.

## Before changing code

1. Find the corresponding file [below](#source-mapping) and read it at the
   [pinned revision](../README.md#upstream-source). Check the
   [decisions](../../REGULATOR_DECISIONS.md) for intentional differences.
2. Identify the public operation, engines, encodings, and other languages
   the change reaches. Follow the [correctness gate](../MAINTAINING_REGULATOR.md#correctness-gate)
   and write a failing test that exercises the affected path.
3. Keep production changes in `io.airlift.regulator` unless integration
   requires otherwise. Keep parser, compiler, and runtime details internal
   unless the API needs them. Follow the [coding standards](../coding-standards.md),
   do not retain C++ port artifacts merely to resemble upstream, and preserve
   stack safety and allocation behavior for non-capturing calls.

## Choosing a test

- For a known pattern and input, extend the cases run through `Tester`.
  The [test map](TEST_MAP.md#differential-coverage) lists the engines,
  match modes, and windows it compares. Also check many-match searches,
  malformed bytes, NUL, and unmatched or excess capture slots as applicable.
- For native expectations, use the [RE2 golden generator](../../tools/re2-golden/README.md).
  Encode arbitrary bytes as hex. Commit stable inputs and JSONL expectations.
  The native helper is optional and runs outside Maven and CI.
- For random patterns, use `TestingDifferentialFuzzer`. It compares compile
  variants, checks a live oracle when enabled, and shrinks disagreements
  for replay. See [fuzz tests](../testing.md#fuzz-tests).

Run focused tests first, then the [full suite](../testing.md) before
committing. Use deterministic assertions for results, state changes, and
routes. Apply the [performance gate](../MAINTAINING_REGULATOR.md#performance-gate)
separately. Keep build output, fetched sources, profiles, and exploratory
results out of the change. Follow the [documentation rules](../README.md#documentation-rules)
for decisions and evidence.

## Source mapping

| Java | Pinned upstream |
|---|---|
| `Regexp.java`, `CharClass.java` | `re2/regexp.cc`, `re2/regexp.h` |
| `RegexpParser.java` | `re2/parse.cc` |
| `Simplifier.java` | `re2/simplify.cc` |
| `Compiler.java` | `re2/compile.cc` |
| `Prog.java` | `re2/prog.cc`, `re2/prog.h` |
| `Dfa.java` | `re2/dfa.cc` |
| `Nfa.java` | `re2/nfa.cc` |
| `OnePass.java` | `re2/onepass.cc` |
| `BitState.java` | `re2/bitstate.cc` |
| `Re2.java`, `CompiledPattern.java` | `re2/re2.cc`, `re2/re2.h` |
| `Re2Set.java` | `re2/set.cc`, `re2/set.h` |
| `FilteredRe2.java`, `FilteredPatterns.java`, `Prefilter.java` | `re2/filtered_re2.cc`, `re2/prefilter.cc` |
| test-scope `Backtrack.java` | `re2/testing/backtrack.cc` |
