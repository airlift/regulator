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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static java.util.Objects.requireNonNull;

/// Lowers the final-line ends of an expression whose every match ends at one, Trino's `$` and
/// Java's `$` and `\Z` under UNIX_LINES, to an optional line feed and the end of text, for the
/// reverse program of [CompiledPattern]'s final-line reverse route.
final class FinalLineEndLowering
{
    private FinalLineEndLowering() {}

    /// Returns `regexp` with each terminal final-line end lowered to an optional LF and the end of
    /// text, or `null` unless every alternative ends at such an end, through captures and the last
    /// element of each concatenation, and none is left anywhere else. The lowered expression
    /// matches a span ending at the end of the text exactly where `regexp` matches the same span,
    /// or that span less a final LF it leaves to the end. It may consume a final LF that `regexp`
    /// leaves out, so its match end and captures are not those of `regexp`; a caller recovers
    /// group zero only where it can prove that `regexp` cannot consume LF.
    static Regexp lowerTerminalFinalLineEnds(Regexp regexp)
    {
        requireNonNull(regexp, "regexp is null");

        Deque<Frame> stack = new ArrayDeque<>();
        stack.addLast(new Frame(regexp));
        while (true) {
            Frame frame = stack.getLast();
            Regexp child = frame.nextChild();
            if (child != null) {
                stack.addLast(new Frame(child));
                continue;
            }

            Regexp built = frame.build();
            if (built == null) {
                return null;
            }
            stack.removeLast();
            if (stack.isEmpty()) {
                return holdsFinalLineEnd(built) ? null : built;
            }
            stack.getLast().acceptChild(built);
        }
    }

    private static Regexp lowerFinalLineEnd(Regexp regexp)
    {
        // The optional LF is greedy whatever the pattern's flags, since the reverse DFA that runs
        // it takes the longest match.
        int parseFlags = regexp.parseFlags() & ~(Regexp.FINAL_LINE_END | Regexp.NON_GREEDY);
        Regexp optionalFinalLineFeed = Regexp.quest(parseFlags, Regexp.literal(parseFlags, '\n'));
        return Regexp.concat(parseFlags, List.of(optionalFinalLineFeed, Regexp.endText(parseFlags)));
    }

    private static boolean isFinalLineEnd(Regexp regexp)
    {
        return regexp.op() == RegexpOp.END_TEXT && (regexp.parseFlags() & Regexp.FINAL_LINE_END) != 0;
    }

    // Whether a final-line end is left anywhere in `regexp`, such as one inside a repetition or
    // before the last element of a concatenation.
    private static boolean holdsFinalLineEnd(Regexp regexp)
    {
        Deque<Regexp> stack = new ArrayDeque<>();
        stack.addLast(regexp);
        while (!stack.isEmpty()) {
            Regexp node = stack.removeLast();
            if (isFinalLineEnd(node)) {
                return true;
            }
            stack.addAll(node.children());
        }
        return false;
    }

    private static final class Frame
    {
        private final Regexp regexp;
        private int nextChildIndex;
        private int activeChildIndex = -1;
        private List<Regexp> loweredChildren;

        private Frame(Regexp regexp)
        {
            this.regexp = regexp;
            // Only the last element of a concatenation ends a match.
            nextChildIndex = regexp.op() == RegexpOp.CONCAT ? regexp.childCount() - 1 : 0;
        }

        private Regexp nextChild()
        {
            int childLimit = switch (regexp.op()) {
                case CAPTURE -> 1;
                case CONCAT, ALTERNATE -> regexp.childCount();
                default -> 0;
            };
            if (nextChildIndex >= childLimit) {
                return null;
            }
            activeChildIndex = nextChildIndex++;
            return regexp.child(activeChildIndex);
        }

        private void acceptChild(Regexp child)
        {
            if (loweredChildren == null) {
                loweredChildren = new ArrayList<>(regexp.children());
            }
            loweredChildren.set(activeChildIndex, child);
        }

        // Returns the lowered node, or null where a match can end other than at a final-line end.
        // Once no child has aborted the walk, every alternative of a node on the path to a match
        // end holds a final-line end, so a capture, concatenation, or alternation there always has
        // a lowered child.
        private Regexp build()
        {
            if (isFinalLineEnd(regexp)) {
                return lowerFinalLineEnd(regexp);
            }
            if (loweredChildren == null) {
                return null;
            }
            return switch (regexp.op()) {
                case CAPTURE -> Regexp.capture(regexp.parseFlags(), loweredChildren.getFirst(), regexp.captureIndex(), regexp.name());
                case CONCAT -> Regexp.concat(regexp.parseFlags(), loweredChildren);
                case ALTERNATE -> Regexp.alternate(regexp.parseFlags(), loweredChildren);
                default -> throw new IllegalStateException("unexpected lowered regexp: " + regexp.op());
            };
        }
    }
}
