<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo/regulator-dark.svg">
  <img src="docs/logo/regulator-light.svg" alt="Regulator logo" width="120">
</picture>

# Regulator

Regulator is a high-performance regular-expression engine for UTF-8
[Slice](https://github.com/airlift/slice) data. It supports five pattern
languages: compilers for the Rust `regex` crate, RE2, the regular subset of Java
`Pattern`, and Trino regular expressions target shared matching engines, while
Trino SQL `LIKE` has its own matcher. For a fixed regex, each engine run takes
linear time and uses bounded memory. A single call can run the engine more
than once. See the [execution contract](docs/reference/languages/UNSUPPORTED_FEATURES.md#current-execution-contract)
for when iterating over matches can take quadratic time, and when a single
search can, which needs an opt-in RE2 empty-match option and a pattern with
`\C`.

## Installation

Regulator is published as `io.airlift:regulator` and requires Java 25 or newer.
Releases are tested on Java 25 and the current feature release used by Trino,
including short-term-support releases.

```xml
<dependency>
    <groupId>io.airlift</groupId>
    <artifactId>regulator</artifactId>
    <version>2.3</version>
</dependency>
```

See the [2.3 release](https://github.com/airlift/regulator/releases/tag/2.3) and
[API documentation](https://javadoc.io/doc/io.airlift/regulator/2.3). Runtime
dependencies are `io.airlift:slice` and `io.airlift:classfile`; the classfile
library is loaded only when bytecode generation is requested.

## Quick start

```java
import io.airlift.regulator.Re2;
import io.airlift.regulator.RegexpMatcher;
import io.airlift.slice.Slice;

import static io.airlift.slice.Slices.utf8Slice;

Re2 pattern = Re2.compile(utf8Slice("(?<key>[a-z]+)=(?<value>[0-9]+)"));
Slice input = utf8Slice("user=alice count=42");

RegexpMatcher matcher = pattern.matcher(input);
while (matcher.find()) {
    Slice key = matcher.group("key");
    Slice value = matcher.group("value");
}
```

Compile patterns once and share them across threads; give each thread its own
matcher. See [Getting started](docs/GETTING_STARTED.md) for a walkthrough of
`Slice` inputs, matching operations, captures, error handling, and JVM flags.

## Performance

Regulator's speedup over each library for everyday expressions and larger
text-processing workloads:

<!-- benchmark-summary:start -->
| Compared with | Everyday expressions | Text processing |
|---|---:|---:|
| Rust regex crate | 2.5× faster | 1.8× faster |
| Native RE2 | 5.5× faster | 6.9× faster |
| Java regex | 6.7× faster | 38.0× faster |
| Trino regex (Joni) | 5.7× faster | 33.3× faster |
| Trino LIKE | 6.0× faster | — |

_Source: Regulator 2.4 preliminary results. Development builds with targeted updates; per-row sources are in the report. R9g with native access enabled and patterns reused. Geometric mean of per-workload time ratios; input conversion excluded._
<!-- benchmark-summary:end -->

See the [interactive benchmark report](https://airlift.github.io/regulator/benchmarks/)
for individual workloads, Intel and Graviton results, absolute time differences,
and pure-Java comparisons. [How we measure](docs/benchmarks/HOW_WE_MEASURE.md)
explains which rows enter the summary and how to read the results.

Results depend on the pattern, input, pattern reuse, CPU architecture, and native
memory access. Comparisons measure corresponding public operations using each
library's own input and output types. Input conversion is outside the timings.

### Speed across languages

<!-- language-comparison:start -->
Regulator's four regex languages compile onto the same matching engines, so the
language barely changes matching speed. On everyday expressions they run within
about 2% of each other:

| Time relative to Rust | R9g | R8i |
|---|---:|---:|
| Rust regex | 1.00× | 1.00× |
| RE2 | 1.00× (1.00–1.01) | 1.00× (1.00–1.01) |
| Java regex | 1.00× (1.00–1.01) | 1.00× (1.00–1.01) |
| Trino regex | 1.01× (0.95–1.07) | 1.02× (0.97–1.07) |

_Regulator's own time for each language, relative to its Rust language: geometric mean of per-workload ratios, with the 10th–90th percentile range, over reused contains and count. Native access enabled. Source: Regulator 2.4 preliminary results. Development builds with targeted updates; per-row sources are in the report._

Text processing shows larger differences: Java takes about 1.03× and Trino about
1.04× Rust's time (geometric mean), though the median workload takes the same
time in every language. Rust's byte mode and RE2's Latin-1 mode match bytes,
while Java and Trino match characters, and a few workloads take slower routes in
Java and Trino today, mainly Unicode word boundaries and Trino's full case
folding.
<!-- language-comparison:end -->

## Which language?

Choose the compiler that matches the language your patterns were written in; the
same pattern text can compile in two languages and mean different things.

| Compiler | When to use it | Language reference |
|---|---|---|
| `RustRegexp` | Patterns written for the Rust `regex` crate (Unicode-aware by default) | [Rust regexp](docs/reference/languages/RUST_REGEXP.md) |
| `Re2` | Patterns written for RE2 | [RE2](docs/reference/languages/RE2.md) |
| `JavaRegexp` | Patterns written for `java.util.regex.Pattern` (regular subset) | [Java regexp](docs/reference/languages/JAVA_REGEXP.md) |
| `TrinoRegexp` | Trino SQL regular-expression functions (`regexp_like`, `regexp_extract`, etc.) | [Trino regexp](docs/reference/languages/TRINO_REGEXP.md) |
| `TrinoLikePattern` | Trino SQL `LIKE` patterns (`%` and `_` wildcards) | [Trino LIKE](docs/reference/languages/TRINO_LIKE.md) |

See [Pattern languages](docs/integrations/REGEXP_LANGUAGES.md) for the language
overview and error contract.

## Runtime flags

Regulator works without special JVM flags. Two optional flags,
`--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED`,
enable vectorized candidate scanning and an off-heap DFA pointer table without
changing matching results. Enable both in production. Regulator is pure Java
(no JNI or native code) and never exposes native pointers; see
[Runtime flags](docs/GETTING_STARTED.md#runtime-flags) for full details and
fallback behavior.

## Generated bytecode

For eligible patterns, `setGenerateBytecode(true)` in a compiler's options
generates a dedicated hidden JVM class at compile time. The option is off by
default and never changes results. `usesGeneratedBytecode()` reports whether a
class was generated. When a caller binds the compiled pattern as a constant so
the JIT can inline it, generated patterns typically run about 1.5–2× faster than
the [default interpreted form](docs/reference/REGULATOR_API.md#generated-bytecode).
See
[Binding a compiled pattern](docs/reference/REGULATOR_API.md#binding-a-compiled-pattern).

## Documentation

- [Documentation index](docs/README.md)
- [Getting started](docs/GETTING_STARTED.md)
- [Pattern languages](docs/integrations/REGEXP_LANGUAGES.md)
- [API guide](docs/reference/REGULATOR_API.md)
- [Memory usage](docs/reference/MEMORY_USAGE.md)
- [Unsupported features](docs/reference/languages/UNSUPPORTED_FEATURES.md)
- [FAQ](docs/FAQ.md)
- [Why Regulator is fast](docs/WHY_FAST.md)

## Building

```bash
./mvnw clean install
```

## License

Regulator is licensed under the [Apache License 2.0](LICENSE). It includes a
Java port of RE2, whose copyright and BSD license notice are in
[LICENSE-re2.txt](LICENSE-re2.txt). The notice for Rust `regex` test data, which
also covers the port of the `aho-corasick` crate's automaton, is in
[LICENSE-rust-regex.txt](LICENSE-rust-regex.txt). The notice for Unicode data,
including Rust property names, is in [LICENSE-unicode.txt](LICENSE-unicode.txt).
The jar carries these notices under `META-INF/`. Third-party test and benchmark
data carries its notices beside it in `src/test/resources`; start with
[THIRD-PARTY-NOTICES.md](src/test/resources/io/airlift/regulator/THIRD-PARTY-NOTICES.md).
