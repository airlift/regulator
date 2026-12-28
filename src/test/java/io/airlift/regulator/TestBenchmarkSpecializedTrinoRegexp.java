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

import io.airlift.regulator.TestingEverydayTrinoRegexpBenchmarkInputs.Source;
import io.airlift.regulator.TestingSpecializedPatternBenchmarkInputs.Operation;
import io.airlift.regulator.TestingSpecializedPatternBenchmarkInputs.Workload;
import io.airlift.regulator.TestingSpecializedPatternBenchmarks.Variant;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;

import static io.airlift.regulator.TestingSpecializedPatternBenchmarks.expectedResults;
import static io.airlift.regulator.TestingSpecializedPatternBenchmarks.verifyCatalog;
import static io.airlift.regulator.TestingSpecializedPatternBenchmarks.verifyVariantsRepeatResults;
import static io.airlift.regulator.TestingSpecializedPatternBenchmarks.workloadParameters;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

public class TestBenchmarkSpecializedTrinoRegexp
{
    private static final String EXPECTED_MANIFEST_SHA256 = "2245cd0891103d086a72162d344fac0b342a73d75c10ef090aafceb63da11047";

    @Test
    public void testWorkloads()
            throws ReflectiveOperationException
    {
        assertThat(workloadParameters(BenchmarkSpecializedTrinoRegexp.ReplaceData.class))
                .containsExactlyElementsOf(TestingSpecializedPatternBenchmarkInputs.workloadIds(Operation.REPLACE));
        assertThat(workloadParameters(BenchmarkSpecializedTrinoRegexp.ExtractData.class))
                .containsExactlyElementsOf(TestingSpecializedPatternBenchmarkInputs.workloadIds(Operation.EXTRACT));
        assertThat(workloadParameters(BenchmarkSpecializedTrinoRegexp.ExtractAllData.class))
                .containsExactlyElementsOf(TestingSpecializedPatternBenchmarkInputs.workloadIds(Operation.EXTRACT_ALL));
        // Every language's null engine runs on every workload.
        assertThat(workloadParameters(TestingSpecializedPatternBenchmarks.NullData.class))
                .containsExactlyElementsOf(TestingSpecializedPatternBenchmarkInputs.workloadIds());

        // The URL workloads share one list of distinct URLs, in one order; the everyday test checks the others.
        List<String> urlWorkloadIds = TestingSpecializedPatternBenchmarkInputs.urlWorkloadIds();
        List<Source> urls = TestingSpecializedPatternBenchmarkInputs.create(urlWorkloadIds.getFirst()).sources();
        assertThat(urls).hasSize(8);
        assertThat(urls).extracting(Source::sourceId).doesNotHaveDuplicates();
        assertThat(urls).extracting(Source::value).doesNotHaveDuplicates();
        assertThat(urls).extracting(Source::sliceOffset).contains(0, 3);
        assertThat(urls).anyMatch(url -> url.value().length() > url.value().toStringUtf8().length());
        List<Tuple> urlSources = urls.stream()
                .map(url -> tuple(url.sourceId(), url.value(), url.sliceOffset()))
                .toList();
        for (String workloadId : urlWorkloadIds) {
            Workload workload = TestingSpecializedPatternBenchmarkInputs.create(workloadId);
            assertThat(workload.sources()).extracting(Source::sourceId, Source::value, Source::sliceOffset).as(workloadId).containsExactlyElementsOf(urlSources);
            assertThat(workload.input().origin()).as(workloadId).isEqualTo(workloadId.equals("clickbenchHost") ? "clickbench-q29" : "designed-control");
            assertThat(workload.sources()).extracting(Source::expectedMatchCount)
                    .contains(0L)
                    .anyMatch(count -> count > 0);
            TrinoRegexp regexp = TrinoRegexp.compile(workload.pattern());
            for (Source source : workload.sources()) {
                assertThat(regexp.count(source.value())).as("%s/%s", workloadId, source.sourceId()).isEqualTo(source.expectedMatchCount());
            }
        }
    }

    @Test
    public void testCatalogDescribesTheWorkloads()
            throws Exception
    {
        verifyCatalog("trino", Workload::operation);
    }

    @Test
    public void testEveryPassHandsEachInputToItsOperation()
            throws Exception
    {
        TestingSpecializedPatternBenchmarks.verifyPasses(new BenchmarkSpecializedTrinoRegexp(), BenchmarkSpecializedTrinoRegexp::variantsForTesting);
    }

    @Test
    public void testEveryVariantProducesTheSameResult()
            throws ReflectiveOperationException
    {
        for (String workloadId : TestingSpecializedPatternBenchmarkInputs.workloadIds()) {
            Workload workload = TestingSpecializedPatternBenchmarkInputs.create(workloadId);
            List<Variant> variants = BenchmarkSpecializedTrinoRegexp.variantsForTesting(workloadId);
            List<Object> expected = expectedResults(workload, variants.getFirst(), Function.identity(), (source, result, description) ->
                    assertThat(result.equals(source.value())).as(description).isEqualTo(source.expectedMatchCount() == 0));
            verifyVariantsRepeatResults(workload, variants, expected, Function.identity());
        }
    }

    @Test
    public void testManifestChecksum()
            throws Exception
    {
        byte[] manifest;
        try (InputStream input = requireNonNull(TestingSpecializedPatternBenchmarkInputs.class.getResourceAsStream("/io/airlift/regulator/specialized-trino-workloads.tsv"))) {
            manifest = input.readAllBytes();
        }

        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest))).isEqualTo(EXPECTED_MANIFEST_SHA256);
    }
}
