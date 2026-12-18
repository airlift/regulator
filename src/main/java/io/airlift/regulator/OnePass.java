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

import static java.util.Objects.requireNonNull;

final class OnePass
{
    private OnePass() {}

    enum CaptureFinalization
    {
        DIRECT_ZERO_ORIGIN,
        DIRECT_REBASE,
        SCRATCH_COPY,
    }

    // PERFORMANCE-SENSITIVE HOT LOOP: state layout, capture handling, and branch placement
    // directly affect generated code. Do not apply readability-only changes without direct path
    // tests and focused Intel and Graviton benchmarks.

    // Constants ported from upstream re2/onepass.cc.
    private static final int INDEX_SHIFT = 16;
    private static final int EMPTY_SHIFT = 6;
    private static final int REAL_CAP_SHIFT = EMPTY_SHIFT + 1;
    private static final int REAL_MAX_CAP = ((INDEX_SHIFT - REAL_CAP_SHIFT) / 2) * 2;

    private static final int CAP_SHIFT = REAL_CAP_SHIFT - 2;
    private static final int MAX_CAP = REAL_MAX_CAP + 2;

    private static final int MATCH_WINS = 1 << EMPTY_SHIFT;
    private static final int CAP_MASK = ((1 << REAL_MAX_CAP) - 1) << REAL_CAP_SHIFT;
    private static final int EMPTY_ALL_FLAGS = (1 << EMPTY_SHIFT) - 1;
    private static final int IMPOSSIBLE = EmptyOp.EMPTY_WORD_BOUNDARY | EmptyOp.EMPTY_NO_WORD_BOUNDARY;
    // The marks Prog puts on a condition, and on a full EmptyOp mask in a parallel assertion
    // array, that needs one of EmptyOp.CHARACTER_BOUNDARY_ASSERTIONS in a program whose empty
    // assertions stay on character boundaries; Prog.ONEPASS_CHARACTER_BOUNDARY_CONDITION explains
    // why neither collides with another bit. Only satisfy and satisfyAssertions test them, so the
    // search loops carry nothing for the rule.
    private static final int CHARACTER_BOUNDARY_CONDITION = 1 << (CAP_SHIFT + MAX_CAP);
    private static final int CHARACTER_BOUNDARY_NEED = EmptyOp.EMPTY_TRINO_END_LINE;

    @SuppressWarnings("LabelledBreakTarget")
    public static boolean search(Prog prog, Slice context, int start, int end, boolean anchored, Prog.MatchKind matchKind, int[] submatch)
    {
        return search(prog, context, start, end, anchored, matchKind, submatch, null);
    }

    @SuppressWarnings("LabelledBreakTarget")
    static boolean search(
            Prog prog,
            Slice context,
            int start,
            int end,
            boolean anchored,
            Prog.MatchKind matchKind,
            int[] submatch,
            Workspace workspace)
    {
        requireNonNull(prog, "prog is null");
        requireNonNull(context, "context is null");
        requireNonNull(matchKind, "matchKind is null");

        if (submatch != null && (submatch.length % 2) != 0) {
            throw new IllegalArgumentException("submatch length must be even: " + submatch.length);
        }

        // Upstream SearchOnePass only supports anchored matches.
        if (!anchored && matchKind != Prog.MatchKind.FULL_MATCH) {
            return false;
        }

        if (!prog.isOnePass()) {
            return false;
        }

        int ctxBegin = context.byteArrayOffset();
        int ctxEnd = ctxBegin + context.length();
        if (start < 0 || end < start || end > context.length()) {
            return false;
        }
        int textBegin = ctxBegin + start;
        int textEnd = ctxBegin + end;

        if (prog.anchorStart() && ctxBegin != textBegin) {
            return false;
        }
        if (prog.anchorEnd() && ctxEnd != textEnd) {
            return false;
        }

        if (prog.anchorEnd()) {
            matchKind = Prog.MatchKind.FULL_MATCH;
        }

        int matchCount = (submatch == null) ? 0 : (submatch.length / 2);
        int captureSlotCount = 2 * matchCount;
        if (captureSlotCount < 2) {
            captureSlotCount = 2;
        }
        if (captureSlotCount > MAX_CAP) {
            if (!prog.supportsOnePassCaptureSlots(captureSlotCount)) {
                return false;
            }
            return searchExtendedCaptures(prog, context, textBegin, textEnd, matchKind, submatch, matchCount, captureSlotCount, workspace);
        }
        // Boolean-only fast path for patterns that match every input (for example, \C*).
        // SearchOnePass is anchored-only, and anchor/context constraints are validated above.
        if (matchCount == 0 && prog.matchesAnyByteString()) {
            return true;
        }
        if (matchCount == 0) {
            return searchBoolean(prog, context, textBegin, textEnd, matchKind);
        }
        if (matchCount == 1) {
            return searchGroupZero(prog, context, start, end, matchKind, submatch);
        }

        CaptureFinalization captureFinalization = captureFinalization(submatch, matchKind, textBegin);
        boolean useCallerCaptures = captureFinalization != CaptureFinalization.SCRATCH_COPY;
        int[] captures;
        int[] matchCaptures;
        if (useCallerCaptures) {
            captures = submatch;
            matchCaptures = submatch;
        }
        else if (workspace != null) {
            workspace.prepare(captureSlotCount);
            captures = workspace.captures;
            matchCaptures = workspace.matchCaptures;
        }
        else {
            captures = new int[captureSlotCount];
            matchCaptures = new int[captureSlotCount];
        }
        Arrays.fill(captures, 0, captureSlotCount, -1);
        if (captures != matchCaptures) {
            Arrays.fill(matchCaptures, 0, captureSlotCount, -1);
        }

        byte[] bytes = context.byteArray();
        byte[] bytemap = prog.onePassBytemapArray();
        int[] stateMatchCond = prog.onePassMatchCond();
        long[] stateStep = prog.onePassStep();
        int[] actionAssertions = prog.onePassActionAssertions();
        int[] matchAssertions = prog.onePassMatchAssertions();

        int state = 0; // start() is always mapped to the zeroth OneState.
        int position = textBegin;
        boolean matched = false;

        matchCaptures[0] = textBegin;
        captures[0] = textBegin;

        int nextMatchCond = stateMatchCond[state];
        int stateOffset = 0; // the start state's row offset

        matchSearch:
        {
            for (position = textBegin; position < textEnd; position++) {
                int cls = bytemap[bytes[position] & 0xFF] & 0xFF;

                int matchCond = nextMatchCond;
                int actionIndex = stateOffset + cls;
                long step = stateStep[actionIndex];
                int cond = (int) step;

                // Determine whether we can reach the next state.
                if ((cond & EMPTY_ALL_FLAGS) == 0 || satisfyAction(actionAssertions, cond, stateOffset + cls, context, position)) {
                    state = cond >>> INDEX_SHIFT;
                    stateOffset = (int) (step >>> 32);
                    nextMatchCond = stateMatchCond[state];
                }
                else {
                    state = -1;
                    nextMatchCond = IMPOSSIBLE;
                }

                // Not if we want a full match.
                if (matchKind == Prog.MatchKind.FULL_MATCH) {
                    // skip
                }
                else if (matchCond != IMPOSSIBLE) {
                    // Not if the possible match is beaten by the certain match at the next byte.
                    if ((cond & MATCH_WINS) != 0 || (nextMatchCond & EMPTY_ALL_FLAGS) != 0) {
                        if ((matchCond & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCond, context, position)) {
                            // Copy captures so far, then apply captures for this match boundary.
                            for (int i = 2; i < captureSlotCount; i++) {
                                matchCaptures[i] = captures[i];
                            }
                            if (matchCount > 1 && (matchCond & CAP_MASK) != 0) {
                                applyCaptures(matchCond, position, matchCaptures, captureSlotCount);
                            }
                            matchCaptures[1] = position;
                            matched = true;

                            // In first-match mode, we can stop if the match takes priority.
                            if (matchKind == Prog.MatchKind.FIRST_MATCH && (cond & MATCH_WINS) != 0) {
                                break matchSearch;
                            }
                        }
                    }
                }

                if (state < 0) {
                    break;
                }
                if ((cond & CAP_MASK) != 0 && matchCount > 1) {
                    applyCaptures(cond, position, captures, captureSlotCount);
                }
            }

            // Look for match at end of input.
            if (state >= 0) {
                int matchCond = stateMatchCond[state];
                if (matchCond != IMPOSSIBLE &&
                        ((matchCond & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCond, context, position))) {
                    if (matchCount > 1 && (matchCond & CAP_MASK) != 0) {
                        applyCaptures(matchCond, position, captures, captureSlotCount);
                    }
                    if (captures != matchCaptures || captureFinalization == CaptureFinalization.DIRECT_REBASE) {
                        for (int i = 2; i < captureSlotCount; i++) {
                            matchCaptures[i] = captures[i];
                        }
                    }
                    matchCaptures[1] = position;
                    matched = true;
                }
            }
        }

        if (!matched) {
            if (useCallerCaptures) {
                Arrays.fill(submatch, -1);
            }
            return false;
        }

        if (submatch != null && captureFinalization != CaptureFinalization.DIRECT_ZERO_ORIGIN) {
            for (int i = 0; i < matchCount; i++) {
                int a = matchCaptures[2 * i];
                int b = matchCaptures[2 * i + 1];
                int o = 2 * i;
                if (a < 0 || b < 0) {
                    submatch[o] = -1;
                    submatch[o + 1] = -1;
                }
                else {
                    submatch[o] = a - textBegin;
                    submatch[o + 1] = b - textBegin;
                }
            }
        }
        return true;
    }

    // PERFORMANCE-SENSITIVE HOT LOOP: boolean matching does not need capture state. Keep this
    // separate from the capture loop so performance does not depend on scalar replacement of
    // scratch arrays after the shared matcher has seen both capture and non-capture workloads.
    private static boolean searchBoolean(Prog prog, Slice context, int textBegin, int textEnd, Prog.MatchKind matchKind)
    {
        byte[] bytes = context.byteArray();
        byte[] bytemap = prog.onePassBytemapArray();
        int[] stateMatchCondition = prog.onePassMatchCond();
        long[] stateStep = prog.onePassStep();
        int[] actionAssertions = prog.onePassActionAssertions();
        int[] matchAssertions = prog.onePassMatchAssertions();

        int state = 0;
        int position = textBegin;
        int nextMatchCondition = stateMatchCondition[state];
        int stateOffset = 0;
        boolean matched = false;

        for (; position < textEnd; position++) {
            int byteClass = bytemap[bytes[position] & 0xFF] & 0xFF;
            int matchCondition = nextMatchCondition;
            int actionIndex = stateOffset + byteClass;
            long step = stateStep[actionIndex];
            int condition = (int) step;

            if ((condition & EMPTY_ALL_FLAGS) == 0 || satisfyAction(actionAssertions, condition, stateOffset + byteClass, context, position)) {
                state = condition >>> INDEX_SHIFT;
                stateOffset = (int) (step >>> 32);
                nextMatchCondition = stateMatchCondition[state];
            }
            else {
                state = -1;
                nextMatchCondition = IMPOSSIBLE;
            }

            if (matchKind != Prog.MatchKind.FULL_MATCH &&
                    matchCondition != IMPOSSIBLE &&
                    ((condition & MATCH_WINS) != 0 || (nextMatchCondition & EMPTY_ALL_FLAGS) != 0) &&
                    ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position))) {
                matched = true;
                if (matchKind == Prog.MatchKind.FIRST_MATCH && (condition & MATCH_WINS) != 0) {
                    return true;
                }
            }

            if (state < 0) {
                break;
            }
        }

        if (state < 0) {
            return matched;
        }
        int matchCondition = stateMatchCondition[state];
        return matched ||
                (matchCondition != IMPOSSIBLE &&
                        ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position)));
    }

    static boolean searchGroupZero(Prog prog, Slice context, int start, int end, Prog.MatchKind matchKind, int[] submatch)
    {
        int matchEnd = searchGroupZeroEnd(prog, context, start, end, matchKind);
        if (matchEnd < 0) {
            submatch[0] = -1;
            submatch[1] = -1;
            return false;
        }
        submatch[0] = 0;
        submatch[1] = matchEnd - context.byteArrayOffset() - start;
        return true;
    }

    // PERFORMANCE-SENSITIVE HOT LOOP: keep group-zero result materialization outside this method
    // so the generated loop carries only the scalar match end.
    static int searchGroupZeroEnd(Prog prog, Slice context, int start, int end, Prog.MatchKind matchKind)
    {
        byte[] bytes = context.byteArray();
        byte[] bytemap = prog.onePassBytemapArray();
        int[] stateMatchCondition = prog.onePassMatchCond();
        long[] stateStep = prog.onePassStep();
        int[] actionAssertions = prog.onePassActionAssertions();
        int[] matchAssertions = prog.onePassMatchAssertions();

        int position = context.byteArrayOffset() + start;
        int textEnd = context.byteArrayOffset() + end;
        int state = 0;
        int nextMatchCondition = stateMatchCondition[state];
        int stateOffset = 0;
        int matchEnd = -1;

        if (prog.anchorEnd()) {
            matchKind = Prog.MatchKind.FULL_MATCH;
        }

        for (; position < textEnd; position++) {
            int byteClass = bytemap[bytes[position] & 0xFF] & 0xFF;
            int matchCondition = nextMatchCondition;
            int actionIndex = stateOffset + byteClass;
            long step = stateStep[actionIndex];
            int condition = (int) step;

            if ((condition & EMPTY_ALL_FLAGS) == 0 || satisfyAction(actionAssertions, condition, stateOffset + byteClass, context, position)) {
                state = condition >>> INDEX_SHIFT;
                stateOffset = (int) (step >>> 32);
                nextMatchCondition = stateMatchCondition[state];
            }
            else {
                state = -1;
                nextMatchCondition = IMPOSSIBLE;
            }

            if (matchKind != Prog.MatchKind.FULL_MATCH &&
                    matchCondition != IMPOSSIBLE &&
                    ((condition & MATCH_WINS) != 0 || (nextMatchCondition & EMPTY_ALL_FLAGS) != 0) &&
                    ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position))) {
                matchEnd = position;
                if (matchKind == Prog.MatchKind.FIRST_MATCH && (condition & MATCH_WINS) != 0) {
                    return matchEnd;
                }
            }

            if (state < 0) {
                return matchEnd;
            }
        }

        int matchCondition = stateMatchCondition[state];
        if (matchCondition != IMPOSSIBLE &&
                ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position))) {
            return position;
        }
        return matchEnd;
    }

    @SuppressWarnings("LabelledBreakTarget")
    private static boolean searchExtendedCaptures(
            Prog prog,
            Slice context,
            int textBegin,
            int textEnd,
            Prog.MatchKind matchKind,
            int[] submatch,
            int matchCount,
            int captureSlotCount,
            Workspace workspace)
    {
        CaptureFinalization captureFinalization = captureFinalization(submatch, matchKind, textBegin);
        boolean useCallerCaptures = captureFinalization != CaptureFinalization.SCRATCH_COPY;
        int[] captures;
        int[] matchCaptures;
        if (useCallerCaptures) {
            captures = submatch;
            matchCaptures = submatch;
        }
        else if (workspace != null) {
            workspace.prepare(captureSlotCount);
            captures = workspace.captures;
            matchCaptures = workspace.matchCaptures;
        }
        else {
            captures = new int[captureSlotCount];
            matchCaptures = new int[captureSlotCount];
        }
        Arrays.fill(captures, 0, captureSlotCount, -1);
        if (captures != matchCaptures) {
            Arrays.fill(matchCaptures, 0, captureSlotCount, -1);
        }

        byte[] bytes = context.byteArray();
        byte[] bytemap = prog.onePassBytemapArray();
        long[] stateStep = prog.onePassStep();
        int[] actionAssertions = prog.onePassActionAssertions();
        long[] stateActionCapture = prog.onePassActionCapture();

        int state = 0;
        int position = textBegin;
        boolean matched = false;

        matchCaptures[0] = textBegin;
        captures[0] = textBegin;

        if (matchKind == Prog.MatchKind.FULL_MATCH) {
            // Only an end-of-input match can satisfy a full match, so the loop carries no match
            // bookkeeping: it loads no match condition or match capture per byte, and reads the
            // match tables only after the loop, so they do not compete for its registers.
            // The inner byte loop makes no out-of-line calls (the capture helper inlines): a call
            // would make C2 keep the loop's tables on the stack and reload them on every byte. An
            // action with assertions leaves the inner loop, is checked in the outer loop, and the
            // inner loop resumes after it.
            int stateOffset = 0;
            while (position < textEnd) {
                do {
                    int actionIndex = stateOffset + (bytemap[bytes[position] & 0xFF] & 0xFF);
                    long step = stateStep[actionIndex];
                    if (((int) step & EMPTY_ALL_FLAGS) != 0) {
                        break;
                    }
                    state = (int) step >>> INDEX_SHIFT;
                    stateOffset = (int) (step >>> 32);
                    long captureMask = stateActionCapture[actionIndex];
                    if (captureMask != 0) {
                        applyExtendedCaptures(captureMask, position, captures);
                    }
                    position++;
                }
                while (position < textEnd);
                if (position == textEnd) {
                    break;
                }
                // Reload the action rather than carry it out of the loop: a value live after the
                // loop is one more register the loop cannot use, and x86 has too few to spare.
                int actionIndex = stateOffset + (bytemap[bytes[position] & 0xFF] & 0xFF);
                long step = stateStep[actionIndex];
                int condition = (int) step;
                if (!satisfyAction(actionAssertions, condition, actionIndex, context, position)) {
                    state = -1;
                    break;
                }
                state = condition >>> INDEX_SHIFT;
                stateOffset = (int) (step >>> 32);
                long captureMask = stateActionCapture[actionIndex];
                if (captureMask != 0) {
                    applyExtendedCaptures(captureMask, position, captures);
                }
                position++;
            }
            if (state >= 0) {
                int matchCondition = prog.onePassMatchCond()[state];
                if (matchCondition != IMPOSSIBLE &&
                        ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(prog.onePassMatchAssertions(), matchCondition, context, position))) {
                    applyExtendedCaptures(prog.onePassMatchCapture()[state], position, captures);
                    if (captures != matchCaptures || captureFinalization == CaptureFinalization.DIRECT_REBASE) {
                        for (int captureSlot = 2; captureSlot < captureSlotCount; captureSlot++) {
                            matchCaptures[captureSlot] = captures[captureSlot];
                        }
                    }
                    matchCaptures[1] = position;
                    matched = true;
                }
            }
            return finishExtendedCaptures(matched, useCallerCaptures, submatch, captureFinalization, matchCaptures, matchCount, textBegin);
        }

        int[] stateMatchCondition = prog.onePassMatchCond();
        int[] matchAssertions = prog.onePassMatchAssertions();
        long[] stateMatchCapture = prog.onePassMatchCapture();
        int nextMatchCondition = stateMatchCondition[state];
        int stateOffset = 0;

        matchSearch:
        {
            for (position = textBegin; position < textEnd; position++) {
                int byteClass = bytemap[bytes[position] & 0xFF] & 0xFF;
                int actionIndex = stateOffset + byteClass;
                int matchCondition = nextMatchCondition;
                long matchCaptureMask = stateMatchCapture[state];
                long step = stateStep[actionIndex];
                int condition = (int) step;
                long captureMask = stateActionCapture[actionIndex];

                if ((condition & EMPTY_ALL_FLAGS) == 0 || satisfyAction(actionAssertions, condition, actionIndex, context, position)) {
                    state = condition >>> INDEX_SHIFT;
                    stateOffset = (int) (step >>> 32);
                    nextMatchCondition = stateMatchCondition[state];
                }
                else {
                    state = -1;
                    nextMatchCondition = IMPOSSIBLE;
                }

                if (matchKind == Prog.MatchKind.FULL_MATCH) {
                    // Only an end-of-input match can satisfy a full match.
                }
                else if (matchCondition != IMPOSSIBLE &&
                        ((condition & MATCH_WINS) != 0 || (nextMatchCondition & EMPTY_ALL_FLAGS) != 0) &&
                        ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position))) {
                    for (int captureSlot = 2; captureSlot < captureSlotCount; captureSlot++) {
                        matchCaptures[captureSlot] = captures[captureSlot];
                    }
                    applyExtendedCaptures(matchCaptureMask, position, matchCaptures);
                    matchCaptures[1] = position;
                    matched = true;
                    if (matchKind == Prog.MatchKind.FIRST_MATCH && (condition & MATCH_WINS) != 0) {
                        break matchSearch;
                    }
                }

                if (state < 0) {
                    break;
                }
                applyExtendedCaptures(captureMask, position, captures);
            }

            if (state >= 0) {
                int matchCondition = stateMatchCondition[state];
                if (matchCondition != IMPOSSIBLE &&
                        ((matchCondition & EMPTY_ALL_FLAGS) == 0 || satisfyMatch(matchAssertions, matchCondition, context, position))) {
                    applyExtendedCaptures(stateMatchCapture[state], position, captures);
                    if (captures != matchCaptures || captureFinalization == CaptureFinalization.DIRECT_REBASE) {
                        for (int captureSlot = 2; captureSlot < captureSlotCount; captureSlot++) {
                            matchCaptures[captureSlot] = captures[captureSlot];
                        }
                    }
                    matchCaptures[1] = position;
                    matched = true;
                }
            }
        }

        return finishExtendedCaptures(matched, useCallerCaptures, submatch, captureFinalization, matchCaptures, matchCount, textBegin);
    }

    private static boolean finishExtendedCaptures(
            boolean matched,
            boolean useCallerCaptures,
            int[] submatch,
            CaptureFinalization captureFinalization,
            int[] matchCaptures,
            int matchCount,
            int textBegin)
    {
        if (!matched) {
            if (useCallerCaptures) {
                Arrays.fill(submatch, -1);
            }
            return false;
        }

        if (submatch != null && captureFinalization != CaptureFinalization.DIRECT_ZERO_ORIGIN) {
            for (int group = 0; group < matchCount; group++) {
                int start = matchCaptures[2 * group];
                int end = matchCaptures[2 * group + 1];
                int groupOffset = 2 * group;
                if (start < 0 || end < 0) {
                    submatch[groupOffset] = -1;
                    submatch[groupOffset + 1] = -1;
                }
                else {
                    submatch[groupOffset] = start - textBegin;
                    submatch[groupOffset + 1] = end - textBegin;
                }
            }
        }
        return true;
    }

    private static void applyExtendedCaptures(long captureMask, int position, int[] captures)
    {
        captureMask &= ~0b11L;
        if (captures.length < Long.SIZE) {
            captureMask &= (1L << captures.length) - 1;
        }
        while (captureMask != 0) {
            int captureSlot = Long.numberOfTrailingZeros(captureMask);
            captures[captureSlot] = position;
            captureMask &= captureMask - 1;
        }
    }

    static CaptureFinalization captureFinalization(int[] submatch, Prog.MatchKind matchKind, int textBegin)
    {
        if (submatch == null || matchKind != Prog.MatchKind.FULL_MATCH) {
            return CaptureFinalization.SCRATCH_COPY;
        }
        // The direct zero-origin shape regresses the common single-group split case.
        if (textBegin == 0 && submatch.length > 4) {
            return CaptureFinalization.DIRECT_ZERO_ORIGIN;
        }
        return CaptureFinalization.DIRECT_REBASE;
    }

    static final class Workspace
    {
        private static final int INSTANCE_SIZE = SizeOf.instanceSize(Workspace.class);

        private int[] captures;
        private int[] matchCaptures;

        long estimatedRetainedSize()
        {
            return INSTANCE_SIZE + SizeOf.sizeOf(captures) + SizeOf.sizeOf(matchCaptures);
        }

        private void prepare(int captureSlotCount)
        {
            if (captures == null || captures.length < captureSlotCount) {
                int[] newCaptures = new int[captureSlotCount];
                int[] newMatchCaptures = new int[captureSlotCount];
                captures = newCaptures;
                matchCaptures = newMatchCaptures;
            }
        }
    }

    public static boolean search(Prog prog, Slice text, boolean anchored, Prog.MatchKind matchKind, int[] submatch)
    {
        return search(prog, text, 0, text.length(), anchored, matchKind, submatch);
    }

    // A program with Rust assertions, Java or Trino word boundaries, Java's $ or \Z, or Trino's $
    // keeps each condition's full EmptyOp mask in a parallel array: an action's at its action
    // index, and a match condition's at its node index, which every match condition in such a
    // program carries above INDEX_SHIFT. These methods evaluate that mask; a condition that needs
    // one of those assertions carries Prog.ONEPASS_EXTENDED_ASSERTIONS among its empty-width bits,
    // so the loops always call them for it. Each search reads the arrays once, so another program
    // pays only a null check per empty-width check.
    private static boolean satisfyAction(int[] assertions, int condition, int actionIndex, Slice context, int position)
    {
        if (assertions == null) {
            return satisfy(condition, context, position);
        }
        return satisfyAssertions(assertions[actionIndex], context, position);
    }

    private static boolean satisfyMatch(int[] assertions, int condition, Slice context, int position)
    {
        if (assertions == null) {
            return satisfy(condition, context, position);
        }
        return satisfyAssertions(assertions[condition >>> INDEX_SHIFT], context, position);
    }

    private static boolean satisfyAssertions(int need, Slice context, int position)
    {
        if ((need & CHARACTER_BOUNDARY_NEED) != 0) {
            int satisfied = EmptyOp.contextFlags(context, position, need & ~CHARACTER_BOUNDARY_NEED);
            satisfied = (satisfied & ~EmptyOp.assertionsFailingInsideCharacter(context, position)) | CHARACTER_BOUNDARY_NEED;
            return (need & ~satisfied) == 0;
        }
        return (need & ~EmptyOp.contextFlags(context, position, need)) == 0;
    }

    private static boolean satisfy(int cond, Slice context, int p)
    {
        int satisfied = Prog.emptyFlags(context, p);
        if ((cond & CHARACTER_BOUNDARY_CONDITION) != 0) {
            satisfied &= ~EmptyOp.assertionsFailingInsideCharacter(context, p);
        }
        int need = cond & EMPTY_ALL_FLAGS;
        return (need & ~satisfied) == 0;
    }

    static void applyCaptures(int condition, int position, int[] captures, int captureSlotCount)
    {
        for (int captureSlot = 2; captureSlot < captureSlotCount; captureSlot++) {
            if ((condition & (1 << (CAP_SHIFT + captureSlot))) != 0) {
                captures[captureSlot] = position;
            }
        }
    }
}
