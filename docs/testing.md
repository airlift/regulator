# Testing

Run the checked-in Maven wrapper from the repository root with JDK 25 or
26. The project has one module and targets Java 25. Maven Daemon is optional
for local iteration. The wrapper pins the Maven version CI uses.

```bash
# One method, one class, or all Regulator test classes
./mvnw test '-Dtest=TestRegexpMatcher#testMatchModesAndReset'
./mvnw test -Dtest=TestRegexpMatcher
./mvnw test '-Dtest=**/regulator/**/Test*'

# Package without running tests, or build, test, and install
./mvnw clean package -DskipTests
./mvnw clean install
```

For IDE runs, match the [Surefire settings](../pom.xml). In particular,
enable the Vector API with `--add-modules jdk.incubator.vector` and set
`-Dio.airlift.regulator.dfa.route-counts=true` for tests that read DFA
route counts. Maven sets both.

The [test map](porting/TEST_MAP.md) lists language oracles and RE2 coverage.
The suite checks semantics, engine agreement, malformed input, resource limits,
resets, and concurrency. The
[maintenance guide](MAINTAINING_REGULATOR.md#change-classification) lists
the checks and performance evidence your change needs.

## Writing tests

Use JUnit Jupiter and AssertJ. Cover ordinary use and relevant boundaries
and failures for every feature or repair. Name test classes `Test*.java`,
abstract tests `Abstract*Test.java`, and helpers `Testing*.java`. Use descriptive
camelCase method names without underscores, such as `testMatchModesAndReset`.
See the [coding standards](coding-standards.md) and [commit conventions](git.md).

## CI configurations

[CI](../.github/workflows/ci.yml) runs `clean install` with the `ci` profile on
JDK 25 and 26, each with native access disabled and enabled. The commands
above omit the native-access grant. This command enables it.

```bash
./mvnw clean install -P ci \
    -Dregulator.nativeAccessJvmArgument=--enable-native-access=ALL-UNNAMED
```

JDK 26 also runs with native access enabled and vector sizes capped at 8
and 16 bytes. To reproduce the 8-byte job, run the following command.
Replace `8` with `16` for the other job.

```bash
./mvnw clean install -P ci \
    -Dregulator.nativeAccessJvmArgument=--enable-native-access=ALL-UNNAMED \
    -Dregulator.vectorJvmArgument=-XX:MaxVectorSize=8
```

The caps apply even on wider hardware. At 8 bytes, searches use scalar or
SWAR code. The narrowest width the vector scanners support is 16 bytes,
as on the Graviton benchmark hosts. The JDK 26 arm64 job enables native
access and sets `-Dregulator.expectSve128=true` to check that `VectorSupport`
selects [XOR candidate masks for 128-bit SVE](../REGULATOR_DECISIONS.md#candidate-masks-on-sve).

## Stress test

`TestDfaCopyOnResetStress` runs for five seconds by default. Set
`-Dregulator.stress.seconds=N` to change the duration.

## Fuzz tests

The five language fuzz tests compare compile variants with one another
and with the language's oracle when available. By default each test runs
600 patterns from a fixed seed and stops at the first disagreement.

With `-Dregulator.fuzz.seconds=N`, a test runs for N seconds from
`-Dregulator.fuzz.seed=S` or a random seed it prints. It continues after
disagreements and fails at the end if it found any. It writes a summary
and replayable examples under `target/fuzz` (override with
`-Dregulator.fuzz.output=DIR`). The reports sample the disagreements.
A run shrinks at most eight cases per signature and writes at most 100
reports, one per distinct shrunk case.

`TestJavaRegexpFuzz` uses the JDK and `TestTrinoRegexpFuzz` uses Joni.
Both oracles are on the test classpath. The other three tests compare
only compile variants unless you supply a live oracle. Build the tools
separately, then pass the relevant property to `./mvnw test`. Omit `clean`
to preserve the tools in `target/`.

- For `TestRe2Fuzz`, run `tools/re2-golden/build.sh` and pass
  `-Dregulator.fuzz.re2Oracle=target/re2-golden-build/re2_golden`.
- For `TestRustRegexpFuzz`, set `-Dregulator.fuzz.rustOracle=PATH` to the
  `rust-regex-golden` binary. `tools/rust-regex-golden/generate.sh` builds it
  at `target/rust-regex-golden-build/release/rust-regex-golden`, or, without
  regenerating the fixtures, run
  `cargo build --release --locked --target-dir ../../target/rust-regex-golden-build`
  in `tools/rust-regex-golden`.
- For `TestTrinoLikeFuzz`, run the LIKE check below. Set
  `-Dregulator.fuzz.likeMatcherClasspath=PATHS` to the directory
  `target/trino-like-golden-build/classes` and the individual Guava and
  fastutil JARs under `target/trino-like-golden-dependencies/lib`, joined
  with the platform path separator.

See the [RE2](../tools/re2-golden/README.md),
[Rust](../tools/rust-regex-golden/README.md), and
[LIKE](../tools/trino-like-golden/README.md) guides for location overrides.

## Fixture and parser checks

Before changing the Unicode generator, manifest, or database, run the
[Unicode workflow](../.github/workflows/unicode-database.yml) check.
It downloads pinned UCD files from unicode.org.

```bash
python3 -I tools/unicode-database/generate.py --check
```

Before changing the LIKE corpus or after changing the comparator's Trino
pin, check the corpus against Trino's `LikeMatcher`. The
[generator](../tools/trino-like-golden/README.md) fetches pinned sources
from GitHub and resolves Guava and fastutil through Maven.

```bash
tools/trino-like-golden/generate.sh --check
```

After `./mvnw install`, run `tools/teavm/verify.sh`. CI uses JDK 25 without
native access and Node 24. The [TeaVM check](../tools/teavm/README.md)
runs all four regex parsers in JavaScript and Wasm GC. Matching stays on
the JVM.

## Benchmark tooling tests

For collector, orchestration, manifest, or reducer changes, run CI's
offline checks in a Python 3.14 or newer environment with Git, Bash, zstd,
and standard Unix tools.

```bash
python3 -m pip install -r tools/re2-benchmark/requirements.txt
python3 tools/re2-benchmark/validate-tooling.py
```

The [validator](../tools/re2-benchmark/validate-tooling.py) generates row
protocols and work units, runs the Python suites, and checks the manifests
and protocol representatives. It clears native runner settings and needs
no Java build, comparator checkout, or AWS credentials. Before running a
suite alone, run `python3 tools/re2-benchmark/baseline/generate-units.py`.
The [collector guide](../tools/re2-benchmark/language/README.md#local-verification)
covers opt-in native checks.

## Benchmark setup

Compile the test classes and resolve their classpath before running a
benchmark. Matching benchmarks require the Vector API module. These commands
list JMH methods without timing them:

```bash
./mvnw test-compile -q
./mvnw -q dependency:build-classpath -DincludeScope=test -Dmdep.outputFile=target/test-classpath.txt
benchmark_classpath="target/test-classes:target/classes:$(< target/test-classpath.txt)"
java --add-modules jdk.incubator.vector -cp "$benchmark_classpath" \
  org.openjdk.jmh.Main -l 'io.airlift.regulator.BenchmarkRe2Search.*'
```

[Java benchmarks](benchmarks/METHODOLOGY.md#java-benchmarks) lists the
benchmark classes. Collect timings only on the
[designated AWS hosts](benchmarks/METHODOLOGY.md#aws-execution).
