/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.regulator;

import io.airlift.slice.Slice;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static io.airlift.slice.Slices.utf8Slice;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// The public contract the RE2, Java, and Rust languages share through `CompiledPattern`: options
/// copied at compilation, the memory budget, equality, pattern ownership, ranges, caller-owned
/// capture buffers, and null inputs.
public class TestCompiledPatternContract
{
    @ParameterizedTest
    @EnumSource
    public void testOptionDefaultsAndValidation(Language language)
    {
        assertThat(language.options().maxMemory()).isEqualTo(24L << 20);
        for (long maxMemory : new long[] {0, -1}) {
            assertThatThrownBy(() -> language.options().maxMemory(maxMemory))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("greater than zero");
        }
        // A small budget does not become unlimited.
        assertThatThrownBy(() -> language.options().maxMemory(1).compile("abc"))
                .isInstanceOf(RegexpCompileMemoryLimitException.class)
                .hasMessage("regular expression compilation exceeded the 1 byte memory limit; the pattern needs a larger memory budget, at least 5 KiB");

        assertThat(language.options().byteFrequencies()).isSameAs(ByteFrequencies.uniform());
        assertThatThrownBy(() -> language.options().byteFrequencies(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("byteFrequencies is null");
    }

    @ParameterizedTest
    @EnumSource
    public void testEqualsComparesPatternAndOptions(Language language)
    {
        // Each compile that generates bytecode defines its own class, and two compiles of one
        // pattern and options compare equal whichever class each built.
        LanguageOptions generate = language.options().generateBytecode(true);
        CompiledPattern compiled = generate.compile("x([^/]+)");
        CompiledPattern recompiled = generate.compile("x([^/]+)");
        assertThat(recompiled.getClass()).isNotEqualTo(compiled.getClass());
        assertThat(recompiled).isEqualTo(compiled).hasSameHashCodeAs(compiled);

        // A different pattern, or any option that changes the compile, including options that
        // change only performance, makes the patterns unequal.
        assertThat(generate.compile("x([^/]+)/")).isNotEqualTo(compiled);
        assertThat(language.compile("x([^/]+)")).isNotEqualTo(compiled);
        assertThat(language.options().generateBytecode(true).caseInsensitive(true).compile("x([^/]+)")).isNotEqualTo(compiled);
        assertThat(language.options().generateBytecode(true).maxMemory(16 << 20).compile("x([^/]+)")).isNotEqualTo(compiled);
        assertThat(language.options().generateBytecode(true).byteFrequencies(ByteFrequencies.englishText()).compile("x([^/]+)")).isNotEqualTo(compiled);
    }

    @ParameterizedTest
    @EnumSource
    public void testCompilationSnapshotsOptions(Language language)
    {
        LanguageOptions options = language.options().caseInsensitive(true);
        CompiledPattern regexp = options.compile("abc");
        options.caseInsensitive(false);
        assertThat(regexp.matches(utf8Slice("ABC"))).isTrue();

        // The compiled scan plan's leading-literal probe, chosen by the distribution at
        // compilation, is retained; the prefix scan of the same pattern keeps the first byte.
        options = language.options().byteFrequencies(TestingByteFrequencies.learnedJsonRecords());
        regexp = options.compile("été=([a-z]+)");
        options.byteFrequencies(ByteFrequencies.uniform());
        assertThat(regexp.scanPlan().leadingLiteralProbeOffsetForDiagnostics()).isEqualTo(5);
        assertThat(regexp.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isZero();
        CompiledPattern uniform = options.compile("été=([a-z]+)");
        assertThat(uniform.scanPlan().leadingLiteralProbeOffsetForDiagnostics()).isZero();
        assertThat(uniform.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isZero();

        // The compiled probe offset, chosen by the distribution at compilation, is retained.
        options = language.options().byteFrequencies(TestingByteFrequencies.rareNonLetters());
        regexp = options.compile("https://(\\S+)");
        options.byteFrequencies(ByteFrequencies.uniform());
        assertThat(regexp.forwardProgramForDiagnostics().prefixAccelProbeOffset()).isEqualTo(5);
        assertThat(options.compile("https://(\\S+)").forwardProgramForDiagnostics().prefixAccelProbeOffset()).isZero();

        // Generated bytecode is decided at compilation and is off by default.
        options = language.options().generateBytecode(true);
        regexp = options.compile("^https?://([^/]+)/");
        options.generateBytecode(false);
        assertThat(regexp.usesGeneratedBytecode()).isTrue();
        assertThat(options.compile("^https?://([^/]+)/").usesGeneratedBytecode()).isFalse();
        assertThat(language.compile("^https?://([^/]+)/").usesGeneratedBytecode()).isFalse();
    }

    @ParameterizedTest
    @EnumSource
    public void testCompiledPatternOwnsPatternBytes(Language language)
    {
        // Ported from upstream RE2's re2_test.cc accessor test.
        assertThat(language.compile("http://([^/]+)/.*").pattern().toStringUtf8()).isEqualTo("http://([^/]+)/.*");

        Slice plain = utf8Slice("abc");
        CompiledPattern plainPattern = language.compile(plain);
        plain.setByte(0, 'x');
        assertThat(plainPattern.pattern().toStringUtf8()).isEqualTo("abc");
        plainPattern.pattern().setByte(0, 'y');
        assertThat(plainPattern.pattern().toStringUtf8()).isEqualTo("abc");
        assertThat(plainPattern.matches(utf8Slice("abc"))).isTrue();
        assertThat(plainPattern.matches(utf8Slice("xbc"))).isFalse();

        Slice source = utf8Slice("(?<name>abc)");
        CompiledPattern pattern = language.compile(source);
        source.setByte(3, 'X');
        source.setByte(8, 'x');
        assertThat(pattern.pattern()).isEqualTo(utf8Slice("(?<name>abc)"));
        pattern.pattern().setByte(8, 'y');
        assertThat(pattern.pattern()).isEqualTo(utf8Slice("(?<name>abc)"));
        assertThat(pattern.namedCapturingGroups()).containsOnlyKeys("name");
        assertThat(pattern.matches(utf8Slice("abc"))).isTrue();
        assertThat(pattern.matches(utf8Slice("xbc"))).isFalse();
    }

    @ParameterizedTest
    @EnumSource
    public void testRangesAndCallerOwnedCaptureBuffers(Language language)
    {
        CompiledPattern regexp = language.compile("(?<value>a)(b)?");
        Slice input = utf8Slice("xxa");
        assertThat(regexp.find(input, 2, 3)).isTrue();
        assertThat(regexp.lookingAt(input, 2, 3)).isTrue();
        assertThat(regexp.matches(input, 2, 3)).isTrue();
        int[] groups = new int[6];
        assertThat(regexp.findInto(input, 2, 3, groups)).isTrue();
        assertThat(groups).containsExactly(2, 3, 2, 3, -1, -1);
        assertThat(regexp.findResult(input, 2, 3).groupUtf8("value")).isEqualTo("a");
        assertThat(regexp.lookingAtResult(input, 2, 3)).isNotNull();
        assertThat(regexp.matchesResult(input, 2, 3)).isNotNull();
        RegexpMatcher matcher = regexp.matcher(input);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group("value").toStringUtf8()).isEqualTo("a");

        CompiledPattern abc = language.compile("a(b)c");
        Slice text = utf8Slice("zzabczz");
        assertThat(abc.find(text, 2, 5)).isTrue();
        assertThat(abc.lookingAt(text, 2, 5)).isTrue();
        assertThat(abc.matches(text, 2, 5)).isTrue();
        assertThat(abc.matches(text, 1, 5)).isFalse();
        MatchResult findResult = abc.findResult(text, 2, 5);
        assertThat(findResult.start()).isEqualTo(2);
        assertThat(findResult.end()).isEqualTo(5);
        assertThat(findResult.groupUtf8(1)).isEqualTo("b");
        assertThat(abc.lookingAtResult(text, 2, 5)).isNotNull();
        assertThat(abc.matchesResult(text, 2, 5)).isNotNull();
        assertThat(abc.matchesResult(text, 1, 5)).isNull();

        int[] submatch = new int[4];
        assertThat(abc.findInto(text, submatch)).isTrue();
        assertThat(submatch).containsExactly(2, 5, 3, 4);
        assertThat(abc.matchesInto(text, 2, 5, submatch)).isTrue();
        assertThat(submatch[0]).isEqualTo(2);
        assertThat(submatch[1]).isEqualTo(5);
        assertThat(abc.lookingAtInto(text, 2, 5, submatch)).isTrue();
        assertThat(submatch[0]).isEqualTo(2);
        assertThat(submatch[1]).isEqualTo(5);

        CompiledPattern literal = language.compile("abc");
        Slice literalText = utf8Slice("abc");
        assertThatThrownBy(() -> regexp.find(input, -1, input.length())).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> literal.find(literalText, -1, 1)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> literal.lookingAtResult(literalText, 2, 1)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> literal.matchesInto(literalText, 0, 4, new int[2])).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @ParameterizedTest
    @EnumSource
    public void testNullInputFailures(Language language)
    {
        CompiledPattern generated = language.options().generateBytecode(true).compile("x([^/]+)/");
        assertThat(generated.usesGeneratedBytecode()).isTrue();
        if (language != Language.RE2) {
            // Every operation but count names a null input `input`, and checks it first, as do the
            // entries of a generated class.
            for (CompiledPattern pattern : List.of(language.compile("a*"), language.compile("(a)(b)?"), language.compile("abc"), generated)) {
                assertNullInputFailures(pattern, operation ->
                        operation.equals("count") ? "NullPointerException: text is null" : "NullPointerException: input is null");
            }
            return;
        }
        // An RE2 pattern names a null input `text`, except in full-input find and matcher, and so
        // do the entries of a generated class.
        for (CompiledPattern pattern : List.of(language.compile("(a)(b)?"), generated)) {
            assertNullInputFailures(pattern, operation -> switch (operation) {
                case "find", "matcher", "matcher retaining groups" -> "NullPointerException: input is null";
                case "matcher retaining -1 groups" -> "IllegalArgumentException: capturingGroupCount out of range: -1";
                default -> "NullPointerException: text is null";
            });
        }
        // An exact literal's boolean plan names it `input` in full-input lookingAt and matches.
        assertNullInputFailures(language.compile("abc"), operation -> switch (operation) {
            case "find", "lookingAt", "matches", "matcher", "matcher retaining groups" -> "NullPointerException: input is null";
            case "matcher retaining -1 groups" -> "IllegalArgumentException: capturingGroupCount out of range: -1";
            default -> "NullPointerException: text is null";
        });
    }

    /// Requires each operation of `pattern` that takes an input to fail on a null input with the
    /// exception type and message `expectedFailure` gives for the operation's name.
    private static void assertNullInputFailures(CompiledPattern pattern, Function<String, String> expectedFailure)
    {
        int[] groups = new int[2];
        Map<String, ThrowingCallable> operations = new LinkedHashMap<>();
        operations.put("find", () -> pattern.find(null));
        operations.put("find range", () -> pattern.find(null, 0, 0));
        operations.put("count", () -> pattern.count(null));
        operations.put("lookingAt", () -> pattern.lookingAt(null));
        operations.put("lookingAt range", () -> pattern.lookingAt(null, 0, 0));
        operations.put("matches", () -> pattern.matches(null));
        operations.put("matches range", () -> pattern.matches(null, 0, 0));
        operations.put("matcher", () -> pattern.matcher(null));
        operations.put("matcher retaining groups", () -> pattern.matcher(null, 0));
        operations.put("matcher retaining -1 groups", () -> pattern.matcher(null, -1));
        operations.put("findInto", () -> pattern.findInto(null, groups));
        operations.put("findInto range", () -> pattern.findInto(null, 0, 0, groups));
        operations.put("lookingAtInto", () -> pattern.lookingAtInto(null, groups));
        operations.put("lookingAtInto range", () -> pattern.lookingAtInto(null, 0, 0, groups));
        operations.put("matchesInto", () -> pattern.matchesInto(null, groups));
        operations.put("matchesInto range", () -> pattern.matchesInto(null, 0, 0, groups));
        operations.put("findResult", () -> pattern.findResult(null));
        operations.put("findResult range", () -> pattern.findResult(null, 0, 0));
        operations.put("lookingAtResult", () -> pattern.lookingAtResult(null));
        operations.put("lookingAtResult range", () -> pattern.lookingAtResult(null, 0, 0));
        operations.put("matchesResult", () -> pattern.matchesResult(null));
        operations.put("matchesResult range", () -> pattern.matchesResult(null, 0, 0));
        String expression = pattern.pattern().toStringUtf8();
        for (Map.Entry<String, ThrowingCallable> entry : operations.entrySet()) {
            String operation = entry.getKey();
            Throwable failure = catchThrowable(entry.getValue());
            assertThat(failure).as("%s %s", expression, operation).isNotNull();
            assertThat(failure.getClass().getSimpleName() + ": " + failure.getMessage()).as("%s %s", expression, operation).isEqualTo(expectedFailure.apply(operation));
        }
    }

    enum Language
    {
        RE2, JAVA, RUST;

        LanguageOptions options()
        {
            return switch (this) {
                case RE2 -> new Re2Options(Re2.Options.defaults());
                case JAVA -> new JavaOptions(JavaRegexp.Options.defaults());
                case RUST -> new RustOptions(RustRegexp.Options.defaults());
            };
        }

        CompiledPattern compile(String pattern)
        {
            return compile(utf8Slice(pattern));
        }

        CompiledPattern compile(Slice pattern)
        {
            return switch (this) {
                case RE2 -> Re2.compile(pattern);
                case JAVA -> JavaRegexp.compile(pattern);
                case RUST -> RustRegexp.compile(pattern);
            };
        }
    }

    /// The options every language has, over the language's own mutable options.
    private interface LanguageOptions
    {
        long maxMemory();

        LanguageOptions maxMemory(long maxMemory);

        ByteFrequencies byteFrequencies();

        LanguageOptions byteFrequencies(ByteFrequencies byteFrequencies);

        LanguageOptions caseInsensitive(boolean caseInsensitive);

        LanguageOptions generateBytecode(boolean generateBytecode);

        CompiledPattern compile(String pattern);
    }

    private record Re2Options(Re2.Options options)
            implements LanguageOptions
    {
        @Override
        public long maxMemory()
        {
            return options.maxMemory();
        }

        @Override
        public LanguageOptions maxMemory(long maxMemory)
        {
            options.setMaxMemory(maxMemory);
            return this;
        }

        @Override
        public ByteFrequencies byteFrequencies()
        {
            return options.byteFrequencies();
        }

        @Override
        public LanguageOptions byteFrequencies(ByteFrequencies byteFrequencies)
        {
            options.setByteFrequencies(byteFrequencies);
            return this;
        }

        @Override
        public LanguageOptions caseInsensitive(boolean caseInsensitive)
        {
            options.setCaseSensitive(!caseInsensitive);
            return this;
        }

        @Override
        public LanguageOptions generateBytecode(boolean generateBytecode)
        {
            options.setGenerateBytecode(generateBytecode);
            return this;
        }

        @Override
        public CompiledPattern compile(String pattern)
        {
            return Re2.compile(utf8Slice(pattern), options);
        }
    }

    private record JavaOptions(JavaRegexp.Options options)
            implements LanguageOptions
    {
        @Override
        public long maxMemory()
        {
            return options.maxMemory();
        }

        @Override
        public LanguageOptions maxMemory(long maxMemory)
        {
            options.setMaxMemory(maxMemory);
            return this;
        }

        @Override
        public ByteFrequencies byteFrequencies()
        {
            return options.byteFrequencies();
        }

        @Override
        public LanguageOptions byteFrequencies(ByteFrequencies byteFrequencies)
        {
            options.setByteFrequencies(byteFrequencies);
            return this;
        }

        @Override
        public LanguageOptions caseInsensitive(boolean caseInsensitive)
        {
            options.setCaseInsensitive(caseInsensitive);
            return this;
        }

        @Override
        public LanguageOptions generateBytecode(boolean generateBytecode)
        {
            options.setGenerateBytecode(generateBytecode);
            return this;
        }

        @Override
        public CompiledPattern compile(String pattern)
        {
            return JavaRegexp.compile(utf8Slice(pattern), options);
        }
    }

    private record RustOptions(RustRegexp.Options options)
            implements LanguageOptions
    {
        @Override
        public long maxMemory()
        {
            return options.maxMemory();
        }

        @Override
        public LanguageOptions maxMemory(long maxMemory)
        {
            options.setMaxMemory(maxMemory);
            return this;
        }

        @Override
        public ByteFrequencies byteFrequencies()
        {
            return options.byteFrequencies();
        }

        @Override
        public LanguageOptions byteFrequencies(ByteFrequencies byteFrequencies)
        {
            options.setByteFrequencies(byteFrequencies);
            return this;
        }

        @Override
        public LanguageOptions caseInsensitive(boolean caseInsensitive)
        {
            options.setCaseInsensitive(caseInsensitive);
            return this;
        }

        @Override
        public LanguageOptions generateBytecode(boolean generateBytecode)
        {
            options.setGenerateBytecode(generateBytecode);
            return this;
        }

        @Override
        public CompiledPattern compile(String pattern)
        {
            return RustRegexp.compile(utf8Slice(pattern), options);
        }
    }
}
