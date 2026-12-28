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

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class TestBaselinePublicApiBenchmarks
{
    @Test
    void testPatternCollectionBenchmark()
    {
        BenchmarkPatternCollections benchmark = new BenchmarkPatternCollections();
        for (int patternCount : new int[] {16, 128}) {
            for (int sourceLength : new int[] {1024, 32_768}) {
                BenchmarkPatternCollections.BenchmarkData data = new BenchmarkPatternCollections.BenchmarkData();
                data.patternCount = patternCount;
                data.sourceLength = sourceLength;
                data.setup();

                assertThat(benchmark.compileRe2Set(data)).isNotNull();
                assertThat(benchmark.matchesAny(data)).isTrue();
                assertThat(benchmark.matchingSetPatternIds(data)).containsExactly(patternCount - 1);
                assertThat(benchmark.compileFilteredRe2(data)).isNotNull();
                assertThat(benchmark.potentialPatternIds(data)).containsExactly(IntStream.range(0, patternCount).toArray());
                assertThat(benchmark.firstMatchingPatternId(data)).isEqualTo(patternCount - 1);
                assertThat(benchmark.matchingFilteredPatternIds(data)).containsExactly(patternCount - 1);

                BenchmarkPatternCollections.MatchDenseData denseData = new BenchmarkPatternCollections.MatchDenseData();
                denseData.patternCount = patternCount;
                denseData.sourceLength = sourceLength;
                denseData.setup();

                // The text ends wherever the length cuts it, so a pattern matches only if its whole
                // prefix and a digit made it in.
                String denseText = denseData.source.toStringUtf8();
                int[] denseMatches = IntStream.range(0, patternCount)
                        .filter(patternId -> Pattern.compile("prefix" + patternId + "-[0-9]").matcher(denseText).find())
                        .toArray();
                assertThat(benchmark.matchingSetPatternIdsMatchDense(denseData)).containsExactly(denseMatches);
            }
        }
    }
}
