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

import java.util.Arrays;

import static io.airlift.regulator.RegexpOp.ALTERNATE;
import static io.airlift.regulator.RegexpOp.CAPTURE;
import static io.airlift.regulator.RegexpOp.CHAR_CLASS;
import static io.airlift.regulator.RegexpOp.REPEAT;

/// The captures of an alternation of runs of one class, each branch a group around a run of a
/// fixed length one less than the branch before it, as in
/// `(\p{L}{14})|(\p{L}{13})|...|(\p{L}{5})`, of a pattern that is one group around a run, as in
/// `(\p{L}+)`, and of a pattern that is a repeated group around a class, as in `(\p{L}){150}`.
///
/// Under leftmost-first priority the leftmost position where some branch matches is the leftmost
/// run of at least the last branch's length, and there the first branch that fits wins: the
/// longest one the run holds. So the alternation matches exactly what `C{a,b}` matches, with `a`
/// the last branch's length and `b` the first's, and the branch that matched a run of `m` members
/// is the one of length `m`, group `b - m + 1`. Every language's alternation is leftmost-first
/// unless the pattern compiles for longest match. Lengths that skip a value, or that do not fall
/// from branch to branch, make the alternation pick a shorter branch than the run holds, so they
/// keep the program. Leftmost-longest matching picks the same branch, but the class counter that
/// answers `C{a,b}` serves leftmost-first patterns only, so longest-match patterns keep the program
/// too.
///
/// A pattern that is one group around a run matches what the run matches, and the group is the
/// match, so it takes any run the class counter answers: a range of lengths, `+`, or a fixed
/// length.
///
/// A pattern that is a repeated group around a class matches what the run of the class matches,
/// since the group adds nothing to what an iteration matches. Each iteration matches exactly one
/// member, so the group, which every language sets to its last iteration, is the match's last
/// member. The class counter takes only runs with a minimum of at least one, so every match it
/// finds sets the group. Only a run whose program would write out the class at least 32 times
/// qualifies: a shorter run, or a `+` of the group, keeps its program, which is small and finds
/// sparse matches faster than the counter.
final class ClassRunAlternationCaptures
{
    private ClassRunAlternationCaptures() {}

    /// Returns the run expression that matches what `expression` matches, or `null` for any
    /// expression of no shape above. For a pattern that is one group around a run it is the
    /// group's child, and for a repeated group around a class it is the same run of the class,
    /// which the class counter then takes or refuses. For an alternation of
    /// `capturingGroupCount` branches it is `C{a,b}`, the run every branch repeats: with as many
    /// groups as branches, every one a group, branch `i` is group `i + 1`.
    static Regexp runExpression(Regexp expression, int capturingGroupCount)
    {
        if (capturingGroupCount == 1 && expression.op() == CAPTURE) {
            return expression.child(0);
        }
        if (capturesLastMember(expression, capturingGroupCount)) {
            return Regexp.repeat(expression.parseFlags(), expression.child(0).child(0), expression.min(), expression.max());
        }
        if (expression.op() != ALTERNATE || expression.childCount() < 2 || capturingGroupCount != expression.childCount()) {
            return null;
        }
        Regexp firstBranch = expression.child(0);
        if (firstBranch.op() != CAPTURE || firstBranch.child(0).op() != REPEAT) {
            return null;
        }
        Regexp firstRepeat = firstBranch.child(0);
        Regexp member = firstRepeat.child(0);
        int maximum = firstRepeat.max();
        for (int index = 0; index < expression.childCount(); index++) {
            Regexp branch = expression.child(index);
            if (branch.op() != CAPTURE || runLength(branch.child(0), member) != maximum - index) {
                return null;
            }
        }
        int minimum = maximum - expression.childCount() + 1;
        return minimum < 1 ? null : Regexp.repeat(firstRepeat.parseFlags(), member, minimum, maximum);
    }

    /// Whether `expression` is a repeated group around a class: a counted run of its only group,
    /// which holds one class, whose program would write out the class at least 32 times, as
    /// `(C){32}`, `(C){32,}` and `(C){2,40}` do. Its group is the last member of the match rather
    /// than the whole match. A shorter run, such as `(C){3,9}`, `(C){2,}` or `(C)+`, keeps its
    /// small program, which finds sparse matches faster, though the same run without the group
    /// takes the counter. The class counter later refuses a lazy run, a minimum of zero, or a
    /// class too small, as it does without the group.
    static boolean capturesLastMember(Regexp expression, int capturingGroupCount)
    {
        return capturingGroupCount == 1 &&
                expression.op() == REPEAT &&
                (expression.max() == -1 ? expression.min() : expression.max()) >= BoundedCharacterClassCounter.COMPACT_ROUTE_MINIMUM_REPETITIONS &&
                expression.child(0).op() == CAPTURE &&
                expression.child(0).child(0).op() == CHAR_CLASS;
    }

    // The fixed length of `run` as a run of `member`, or -1. The parser writes a run of one as
    // the member itself.
    private static int runLength(Regexp run, Regexp member)
    {
        if (run.equals(member)) {
            return 1;
        }
        if (run.op() != REPEAT || run.min() != run.max() || !run.child(0).equals(member)) {
            return -1;
        }
        return run.min();
    }

    /// Writes the groups of a class-run match into `groups`, which already holds group zero:
    /// `group` spans the match and every other group is unset. For a pattern that is one group
    /// around a run, `group` is 1. For an alternation it is the winning branch's group, `b - m + 1`
    /// for a run of `m` members and a first branch of length `b`.
    static void materialize(int group, int[] groups)
    {
        Arrays.fill(groups, 2, groups.length, -1);
        if (2 * group + 1 < groups.length) {
            groups[2 * group] = groups[0];
            groups[2 * group + 1] = groups[1];
        }
    }

    /// Writes the groups of a match of a repeated group around a class into `groups`, which
    /// already holds group zero: group 1 spans the match's last member, from `lastMemberStart`,
    /// and every other group is unset.
    static void materializeLastMember(int lastMemberStart, int[] groups)
    {
        Arrays.fill(groups, 2, groups.length, -1);
        if (3 < groups.length) {
            groups[2] = lastMemberStart;
            groups[3] = groups[1];
        }
    }
}
