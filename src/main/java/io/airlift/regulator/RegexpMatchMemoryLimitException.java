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

/// Thrown when an [Re2Set] search finds that its many-match DFA cache cannot hold the states the
/// search needs, which reports an internal invariant failure, not a budget outcome a caller should
/// plan for: [Re2Set] says why a set that built never runs out of memory in a search. Ordinary
/// matching never throws it either: a full DFA cache resets, and repeated resets fall back to
/// engines that need no DFA cache.
public final class RegexpMatchMemoryLimitException
        extends RuntimeException
{
    private final long maxMemoryBytes;

    RegexpMatchMemoryLimitException(long maxMemoryBytes)
    {
        super("Re2Set search exceeded the " + maxMemoryBytes + " byte memory limit, an internal invariant failure");
        this.maxMemoryBytes = maxMemoryBytes;
    }

    public long maxMemoryBytes()
    {
        return maxMemoryBytes;
    }
}
