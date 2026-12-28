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

import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;

import java.util.Arrays;

/// Capture endpoints for one anchored, greedy run that accepts every valid UTF-8 code point, or
/// every byte.
final class WholeInputCapturePlan
{
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(WholeInputCapturePlan.class);

    private final boolean[] atEnd;
    private final boolean acceptsEveryByte;

    private WholeInputCapturePlan(boolean[] atEnd, boolean acceptsEveryByte)
    {
        this.atEnd = atEnd;
        this.acceptsEveryByte = acceptsEveryByte;
    }

    static WholeInputCapturePlan analyze(Regexp expression, int captureCount)
    {
        if (captureCount == 0 || captureCount > 1024) {
            return null;
        }
        Analyzer analyzer = new Analyzer(captureCount);
        if (!analyzer.append(expression, 0) || !analyzer.begin || !analyzer.consumed || !analyzer.end) {
            return null;
        }
        // A group that simplification removed, as from `(a){0}` or an alternative that cannot
        // match, never matches, but the plan would report it empty at the start.
        if (analyzer.survivingGroupCount != captureCount) {
            return null;
        }
        analyzer.atEnd[1] = true;
        return new WholeInputCapturePlan(analyzer.atEnd, analyzer.acceptsEveryByte);
    }

    /// Returns whether the plan matches all of `input`. An any-byte dot, as in Rust's byte mode,
    /// and a Latin-1 dot accept every byte, and a UTF-8 dot every valid character.
    boolean matches(Slice input)
    {
        return acceptsEveryByte || Utf8.firstInvalidOffset(input) < 0;
    }

    long estimatedRetainedSize()
    {
        return INSTANCE_SIZE + SizeOf.sizeOf(atEnd);
    }

    void materialize(int length, int[] groups)
    {
        if (groups == null) {
            return;
        }
        Arrays.fill(groups, -1);
        for (int index = 0; index < Math.min(groups.length, atEnd.length); index++) {
            groups[index] = atEnd[index] ? length : 0;
        }
    }

    private static final class Analyzer
    {
        private final boolean[] atEnd;
        private final boolean[] survivingGroups;
        private int survivingGroupCount;
        private boolean begin;
        private boolean consumed;
        private boolean end;
        private boolean acceptsEveryByte;

        private Analyzer(int captureCount)
        {
            atEnd = new boolean[2 * (captureCount + 1)];
            survivingGroups = new boolean[captureCount + 1];
        }

        private boolean append(Regexp expression, int depth)
        {
            if (depth > 256) {
                return false;
            }
            return switch (expression.op()) {
                case EMPTY_MATCH -> true;
                case CONCAT -> {
                    boolean valid = true;
                    for (Regexp child : expression.children()) {
                        if (!append(child, depth + 1)) {
                            valid = false;
                            break;
                        }
                    }
                    yield valid;
                }
                case CAPTURE -> {
                    int group = expression.captureIndex();
                    int index = group * 2;
                    if (index < 2 || index + 1 >= atEnd.length) {
                        yield false;
                    }
                    if (!survivingGroups[group]) {
                        survivingGroups[group] = true;
                        survivingGroupCount++;
                    }
                    atEnd[index] = consumed;
                    boolean valid = append(expression.child(0), depth + 1);
                    atEnd[index + 1] = consumed;
                    yield valid;
                }
                case BEGIN_TEXT -> {
                    if (consumed) {
                        yield false;
                    }
                    begin = true;
                    yield true;
                }
                case END_TEXT -> {
                    if (!consumed) {
                        yield false;
                    }
                    end = true;
                    yield true;
                }
                case STAR -> {
                    Regexp child = expression.child(0);
                    if (!begin || consumed || end || (expression.parseFlags() & Regexp.NON_GREEDY) != 0 || (child.op() != RegexpOp.ANY_CHAR && child.op() != RegexpOp.ANY_BYTE)) {
                        yield false;
                    }
                    // ANY_CHAR is already the parser's full code-point set, or every byte in
                    // Latin-1, and ANY_BYTE accepts every byte. Non-DOTALL dots are narrower
                    // classes. With only endpoint assertions after this run, greedy priority
                    // selects the real end, even for Java's final-newline $.
                    acceptsEveryByte = child.op() == RegexpOp.ANY_BYTE || (child.parseFlags() & Regexp.LATIN1) != 0;
                    consumed = true;
                    yield true;
                }
                default -> false;
            };
        }
    }
}
