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

import io.airlift.regulator.Prefilter.PrefilterOp;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Compiled prefilter DAG that determines which regular expressions may match from the matched
/// atom IDs. It visits only the entries reachable from those atoms; the patterns whose prefilter is
/// absent or was dropped are always candidates.
final class PrefilterTree
{
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(PrefilterTree.class);
    private static final int[] EMPTY_INT_ARRAY = new int[0];
    // Cap initial scratch sizing before seeing distinct valid atom IDs, so duplicate-heavy inputs
    // stay O(distinct visited) instead of sizing scratch tables to the whole collection.
    private static final int MAX_INITIAL_EXPECTED_ENTRIES = 16;

    // Entries are numbered in three contiguous ranges:
    //   [0, atomCount)              - ATOM entries, where entry index == atom ID
    //   [atomCount, firstAndEntry)  - OR entries (each with >= 2 distinct children)
    //   [firstAndEntry, entryCount) - AND entries (each with >= 2 distinct children)
    private final int atomCount;
    private final int firstAndEntry;
    private final int entryCount;
    // Ascending pattern IDs whose prefilters were not kept, so they are always candidates.
    private final int[] unfilteredRegexpIds;
    // Entry e's distinct parents are parentEntries[parentOffsets[e] .. parentOffsets[e + 1]); both
    // arrays are empty when entryCount == atomCount.
    private final int[] parentOffsets;
    private final int[] parentEntries;
    // Required distinct child count (>= 2) for each AND entry, indexed by (entryIndex - firstAndEntry).
    private final int[] andChildCounts;
    // Whether every AND has at most 255 children, so a walk can count each AND's children in a byte.
    private final boolean byteAndCounters;
    // The ascending pattern IDs rooted at each entry, held the same way by these offsets.
    private final int[] entryRegexpOffsets;
    private final int[] entryRegexpIds;

    private PrefilterTree(
            int atomCount,
            int firstAndEntry,
            int entryCount,
            int[] unfilteredRegexpIds,
            int[] parentOffsets,
            int[] parentEntries,
            int[] andChildCounts,
            boolean byteAndCounters,
            int[] entryRegexpOffsets,
            int[] entryRegexpIds)
    {
        this.atomCount = atomCount;
        this.firstAndEntry = firstAndEntry;
        this.entryCount = entryCount;
        this.unfilteredRegexpIds = unfilteredRegexpIds;
        this.parentOffsets = parentOffsets;
        this.parentEntries = parentEntries;
        this.andChildCounts = andChildCounts;
        this.byteAndCounters = byteAndCounters;
        this.entryRegexpOffsets = entryRegexpOffsets;
        this.entryRegexpIds = entryRegexpIds;
    }

    /// The bytes this compiled tree retains. Shared empty arrays count as zero.
    long estimatedRetainedSize()
    {
        return INSTANCE_SIZE
                + sizeOfArray(unfilteredRegexpIds)
                + sizeOfArray(parentOffsets)
                + sizeOfArray(parentEntries)
                + sizeOfArray(andChildCounts)
                + sizeOfArray(entryRegexpOffsets)
                + sizeOfArray(entryRegexpIds);
    }

    private static long sizeOfArray(int[] array)
    {
        return array.length == 0 ? 0 : SizeOf.sizeOf(array);
    }

    /// Finds every regular expression whose prefilter accepts the matched atoms, in ascending ID order.
    /// Atom IDs outside the tree's atoms are ignored, and a repeated ID counts once. The caller owns
    /// the returned array: it is a new array, or the shared empty array.
    int[] regexpMatches(int[] matchedAtomIds)
    {
        if (matchedAtomIds.length == 0 || atomCount == 0) {
            return copyUnfiltered();
        }
        if (entryCount == atomCount) {
            return atomOnlyMatches(matchedAtomIds);
        }
        return dagMatches(matchedAtomIds);
    }

    private int[] copyUnfiltered()
    {
        return unfilteredRegexpIds.length == 0 ? EMPTY_INT_ARRAY : unfilteredRegexpIds.clone();
    }

    private int[] atomOnlyMatches(int[] matchedAtomIds)
    {
        EntrySet seen = new EntrySet(atomCount, Math.min(matchedAtomIds.length, MAX_INITIAL_EXPECTED_ENTRIES));
        int matchedRegexpCount = 0;
        for (int atomId : matchedAtomIds) {
            if (atomId >= 0 && atomId < atomCount && seen.add(atomId)) {
                matchedRegexpCount += entryRegexpOffsets[atomId + 1] - entryRegexpOffsets[atomId];
            }
        }
        if (matchedRegexpCount == 0) {
            return copyUnfiltered();
        }

        int unfilteredCount = unfilteredRegexpIds.length;
        int[] result = new int[unfilteredCount + matchedRegexpCount];
        int out = unfilteredCount;
        int previous = -1;
        boolean sorted = true;
        if (seen.bits != null) {
            for (int wordIndex = 0; wordIndex < seen.bits.length; wordIndex++) {
                long word = seen.bits[wordIndex];
                int base = wordIndex << 6;
                while (word != 0) {
                    int atomId = base + Long.numberOfTrailingZeros(word);
                    word &= word - 1;
                    int start = entryRegexpOffsets[atomId];
                    int end = entryRegexpOffsets[atomId + 1];
                    for (int i = start; i < end; i++) {
                        int regexpId = entryRegexpIds[i];
                        if (regexpId < previous) {
                            sorted = false;
                        }
                        previous = regexpId;
                        result[out++] = regexpId;
                    }
                }
            }
        }
        else {
            for (int slot : seen.table) {
                if (slot == 0) {
                    continue;
                }
                int atomId = slot - 1;
                int start = entryRegexpOffsets[atomId];
                int end = entryRegexpOffsets[atomId + 1];
                for (int i = start; i < end; i++) {
                    int regexpId = entryRegexpIds[i];
                    if (regexpId < previous) {
                        sorted = false;
                    }
                    previous = regexpId;
                    result[out++] = regexpId;
                }
            }
        }
        return finishResult(result, sorted);
    }

    // Marks every ancestor whose match the matched atom entries complete: an OR when any child
    // matches, an AND when all of its distinct children have. Each entry is enqueued at most once:
    // ATOM and OR entries are guarded by matchedEntries, and each AND entry's count reaches its
    // distinct child count at most once because every child notifies it at most once.
    private int[] dagMatches(int[] matchedAtomIds)
    {
        // Half again as many entries as atoms leaves room for the OR entries the atoms reach.
        EntrySet matchedEntries = new EntrySet(firstAndEntry, (int) Math.min(matchedAtomIds.length * 3L / 2, MAX_INITIAL_EXPECTED_ENTRIES));
        int initialQueueCapacity = Math.min(entryCount, Math.max(16, Math.min(matchedAtomIds.length, MAX_INITIAL_EXPECTED_ENTRIES) * 2));
        int[] queue = new int[initialQueueCapacity];
        int queueSize = 0;

        for (int atomId : matchedAtomIds) {
            if (atomId >= 0 && atomId < atomCount && matchedEntries.add(atomId)) {
                if (queueSize == queue.length) {
                    queue = growQueue(queue, entryCount);
                }
                queue[queueSize++] = atomId;
            }
        }
        if (queueSize == 0) {
            return copyUnfiltered();
        }

        AndCounts andCounts = null;
        int matchedRegexpCount = 0;
        for (int position = 0; position < queueSize; position++) {
            int entry = queue[position];
            matchedRegexpCount += entryRegexpOffsets[entry + 1] - entryRegexpOffsets[entry];
            int parentStart = parentOffsets[entry];
            int parentEnd = parentOffsets[entry + 1];
            for (int parentPosition = parentStart; parentPosition < parentEnd; parentPosition++) {
                int parent = parentEntries[parentPosition];
                if (parent < firstAndEntry) {
                    if (matchedEntries.add(parent)) {
                        if (queueSize == queue.length) {
                            queue = growQueue(queue, entryCount);
                        }
                        queue[queueSize++] = parent;
                    }
                }
                else {
                    int andIndex = parent - firstAndEntry;
                    if (andCounts == null) {
                        // This entry's remaining parents bound the ANDs it can touch next, but OR parents
                        // count too, so cap the guess; the counters grow with the ANDs actually touched.
                        andCounts = new AndCounts(andChildCounts.length, byteAndCounters, Math.min(parentEnd - parentPosition, MAX_INITIAL_EXPECTED_ENTRIES));
                    }
                    if (andCounts.increment(andIndex) == andChildCounts[andIndex]) {
                        if (queueSize == queue.length) {
                            queue = growQueue(queue, entryCount);
                        }
                        queue[queueSize++] = parent;
                    }
                }
            }
        }

        if (matchedRegexpCount == 0) {
            return copyUnfiltered();
        }

        int unfilteredCount = unfilteredRegexpIds.length;
        int[] result = new int[unfilteredCount + matchedRegexpCount];
        int out = unfilteredCount;
        int previous = -1;
        boolean sorted = true;
        for (int position = 0; position < queueSize; position++) {
            int entry = queue[position];
            int start = entryRegexpOffsets[entry];
            int end = entryRegexpOffsets[entry + 1];
            for (int i = start; i < end; i++) {
                int regexpId = entryRegexpIds[i];
                if (regexpId < previous) {
                    sorted = false;
                }
                previous = regexpId;
                result[out++] = regexpId;
            }
        }
        return finishResult(result, sorted);
    }

    // Sorts the filtered IDs that fill `result` after its first `unfilteredRegexpIds.length` slots,
    // when they were not appended in order, then merges the unfiltered IDs into those slots.
    private int[] finishResult(int[] result, boolean sorted)
    {
        if (!sorted) {
            Arrays.sort(result, unfilteredRegexpIds.length, result.length);
        }
        // With no unfiltered patterns the merge changes nothing; skipping it keeps it out of the compiled walk.
        if (unfilteredRegexpIds.length > 0) {
            mergeInPlace(unfilteredRegexpIds, result);
        }
        return result;
    }

    // Merges sorted `unfiltered` with sorted filtered IDs occupying `result[unfilteredCount .. result.length)`,
    // where `unfilteredCount` is `unfiltered.length`, into `result[0 .. result.length)` in place.
    // While `unfilteredIndex < unfilteredCount`, `out = unfilteredIndex + (filteredIndex - unfilteredCount) < filteredIndex`,
    // so writes never overwrite unread filtered IDs; once `unfilteredIndex == unfilteredCount`, the
    // remaining filtered IDs already sit at their final indices.
    private static void mergeInPlace(int[] unfiltered, int[] result)
    {
        int unfilteredCount = unfiltered.length;
        int unfilteredIndex = 0;
        int filteredIndex = unfilteredCount;
        int out = 0;
        while (unfilteredIndex < unfilteredCount && filteredIndex < result.length) {
            int unfilteredId = unfiltered[unfilteredIndex];
            int filteredId = result[filteredIndex];
            if (unfilteredId < filteredId) {
                result[out++] = unfilteredId;
                unfilteredIndex++;
            }
            else {
                result[out++] = filteredId;
                filteredIndex++;
            }
        }
        if (unfilteredIndex < unfilteredCount) {
            System.arraycopy(unfiltered, unfilteredIndex, result, out, unfilteredCount - unfilteredIndex);
        }
    }

    private static int[] growQueue(int[] queue, int maxSize)
    {
        int doubled = queue.length << 1;
        int newLength = (doubled <= 0 || doubled > maxSize) ? maxSize : doubled;
        return Arrays.copyOf(queue, newLength);
    }

    private static int tableCapacity(int expectedElements)
    {
        return Integer.highestOneBit(Math.max(8, expectedElements * 2) - 1) << 1;
    }

    private static int mix(int value)
    {
        int mixed = value * 0x9E3779B9;
        return mixed ^ (mixed >>> 16);
    }

    // Sparse open-addressed set of entry indices in [0, maxEntries) that switches to a bitset once
    // the table would use as many bytes as the bitset, keeping memory O(min(visited, maxEntries / 64)).
    private static final class EntrySet
    {
        private final int bitsetWords;
        private long[] bits;
        private int[] table;
        private int size;

        private EntrySet(int maxEntries, int expectedEntries)
        {
            this.bitsetWords = (maxEntries + 63) >>> 6;
            // The sizing below would choose the bitset for two words or fewer too; deciding first keeps it out of the compiled walk.
            if (bitsetWords <= 2) {
                this.bits = new long[bitsetWords];
                return;
            }
            int capacity = tableCapacity(Math.min(maxEntries, expectedEntries));
            if (capacity >= bitsetWords * 2) {
                this.bits = new long[bitsetWords];
            }
            else {
                this.table = new int[capacity];
            }
        }

        private boolean add(int entryIndex)
        {
            if (bits != null) {
                int wordIndex = entryIndex >>> 6;
                long mask = 1L << entryIndex;
                if ((bits[wordIndex] & mask) != 0) {
                    return false;
                }
                bits[wordIndex] |= mask;
                return true;
            }
            if (!addToFixedTable(table, table.length - 1, entryIndex)) {
                return false;
            }
            size++;
            if (size * 2 >= table.length) {
                grow();
            }
            return true;
        }

        private void grow()
        {
            if (table.length >= bitsetWords) {
                long[] newBits = new long[bitsetWords];
                for (int slot : table) {
                    if (slot != 0) {
                        int entryIndex = slot - 1;
                        newBits[entryIndex >>> 6] |= 1L << entryIndex;
                    }
                }
                bits = newBits;
                table = null;
                return;
            }
            int[] newTable = new int[table.length << 1];
            int newMask = newTable.length - 1;
            for (int slot : table) {
                if (slot != 0) {
                    insertUnique(newTable, newMask, slot);
                }
            }
            table = newTable;
        }

        private static boolean addToFixedTable(int[] table, int mask, int value)
        {
            int key = value + 1;
            int slot = mix(value) & mask;
            while (true) {
                int existing = table[slot];
                if (existing == key) {
                    return false;
                }
                if (existing == 0) {
                    table[slot] = key;
                    return true;
                }
                slot = (slot + 1) & mask;
            }
        }

        private static void insertUnique(int[] table, int mask, int key)
        {
            int slot = mix(key - 1) & mask;
            while (table[slot] != 0) {
                slot = (slot + 1) & mask;
            }
            table[slot] = key;
        }
    }

    // Sparse interleaved open-addressed counter map for touched AND entries that switches to a flat
    // array (byte[] when every AND has at most 255 children, else int[]) once growing the table
    // would use at least as many bytes as the flat array.
    private static final class AndCounts
    {
        private final int andCount;
        private final boolean byteCounters;
        private byte[] byteCounts;
        private int[] intCounts;
        // table[slot] = andIndex + 1 (0 = empty), table[slot + 1] = seenChildCount.
        private int[] table;
        private int size;

        private AndCounts(int andCount, boolean byteCounters, int expectedEntries)
        {
            this.andCount = andCount;
            this.byteCounters = byteCounters;
            int initialSlots = tableCapacity(Math.min(andCount, expectedEntries));
            if ((long) initialSlots * 8 >= flatCountsBytes()) {
                allocateFlat();
            }
            else {
                this.table = new int[initialSlots * 2];
            }
        }

        private long flatCountsBytes()
        {
            return byteCounters ? andCount : (long) andCount * 4;
        }

        private void allocateFlat()
        {
            if (byteCounters) {
                byteCounts = new byte[andCount];
            }
            else {
                intCounts = new int[andCount];
            }
        }

        private int increment(int andIndex)
        {
            if (byteCounts != null) {
                int updated = (byteCounts[andIndex] & 0xFF) + 1;
                byteCounts[andIndex] = (byte) updated;
                return updated;
            }
            if (intCounts != null) {
                return ++intCounts[andIndex];
            }
            int key = andIndex + 1;
            int mask = table.length - 2;
            int slot = (mix(andIndex) << 1) & mask;
            while (true) {
                int existing = table[slot];
                if (existing == key) {
                    return ++table[slot + 1];
                }
                if (existing == 0) {
                    table[slot] = key;
                    table[slot + 1] = 1;
                    size++;
                    if (size * 4 >= table.length) {
                        grow();
                    }
                    return 1;
                }
                slot = (slot + 2) & mask;
            }
        }

        private void grow()
        {
            // The doubled table would hold table.length * 2 ints.
            if ((long) table.length * 8 >= flatCountsBytes()) {
                allocateFlat();
                for (int slot = 0; slot < table.length; slot += 2) {
                    int key = table[slot];
                    if (key != 0) {
                        if (byteCounters) {
                            byteCounts[key - 1] = (byte) table[slot + 1];
                        }
                        else {
                            intCounts[key - 1] = table[slot + 1];
                        }
                    }
                }
                table = null;
                return;
            }
            int[] newTable = new int[table.length << 1];
            int newMask = newTable.length - 2;
            for (int slot = 0; slot < table.length; slot += 2) {
                int key = table[slot];
                if (key != 0) {
                    int newSlot = (mix(key - 1) << 1) & newMask;
                    while (newTable[newSlot] != 0) {
                        newSlot = (newSlot + 2) & newMask;
                    }
                    newTable[newSlot] = key;
                    newTable[newSlot + 1] = table[slot + 1];
                }
            }
            table = newTable;
        }
    }

    static final class Builder
    {
        private static final class OperatorKey
        {
            private final PrefilterOp operation;
            private final int[] childIndexes;
            private final int hash;

            private OperatorKey(PrefilterOp operation, int[] childIndexes)
            {
                this.operation = operation;
                this.childIndexes = childIndexes;
                this.hash = 31 * operation.hashCode() + Arrays.hashCode(childIndexes);
            }

            @Override
            public boolean equals(Object other)
            {
                if (this == other) {
                    return true;
                }
                if (!(other instanceof OperatorKey that)) {
                    return false;
                }
                return hash == that.hash && operation == that.operation && Arrays.equals(childIndexes, that.childIndexes);
            }

            @Override
            public int hashCode()
            {
                return hash;
            }
        }

        private record BuildEntry(PrefilterOp operation, int atomId, int[] childIndexes) {}

        private final int minimumAtomLength;
        private final List<BuildEntry> entries = new ArrayList<>();
        private final Map<OperatorKey, Integer> operatorEntries = new HashMap<>();
        private final List<Integer> regexpRootIndexes = new ArrayList<>();
        private final List<Slice> atoms = new ArrayList<>();
        private final Map<Slice, Integer> atomEntryIndexes = new HashMap<>();

        Builder(int minimumAtomLength)
        {
            this.minimumAtomLength = minimumAtomLength;
        }

        /// Adds the prefilter of the next regular expression, whose ID is the number added before it.
        void add(Prefilter prefilter)
        {
            if (!keepNode(prefilter)) {
                regexpRootIndexes.add(-1);
            }
            else {
                int entryIndex = addInternal(prefilter);
                regexpRootIndexes.add(entryIndex);
            }
        }

        /// Returns the distinct atoms of the kept prefilters, in atom-ID order: an atom's list index
        /// is the atom ID [PrefilterTree#regexpMatches(int\[\])] takes. The slices are the builder's
        /// own, so a caller that keeps them copies them.
        List<Slice> atoms()
        {
            return Collections.unmodifiableList(atoms);
        }

        /// Compiles the immutable prefilter tree.
        PrefilterTree build()
        {
            int atomCount = atoms.size();
            int orCount = 0;
            int andCount = 0;
            for (BuildEntry entry : entries) {
                switch (entry.operation) {
                    case ATOM -> {}
                    case OR -> orCount++;
                    case AND -> andCount++;
                    case ALL, NONE -> throw new IllegalStateException("unexpected prefilter entry op: " + entry.operation);
                }
            }
            int firstAndEntry = atomCount + orCount;
            int entryCount = firstAndEntry + andCount;

            int[] remap = entries.isEmpty() ? EMPTY_INT_ARRAY : new int[entries.size()];
            int nextOr = atomCount;
            int nextAnd = firstAndEntry;
            for (int i = 0; i < entries.size(); i++) {
                BuildEntry entry = entries.get(i);
                switch (entry.operation) {
                    case ATOM -> remap[i] = entry.atomId;
                    case OR -> remap[i] = nextOr++;
                    case AND -> remap[i] = nextAnd++;
                    case ALL, NONE -> throw new IllegalStateException("unexpected prefilter entry op: " + entry.operation);
                }
            }

            int[] parentOffsets = EMPTY_INT_ARRAY;
            int[] parentEntries = EMPTY_INT_ARRAY;
            int[] andChildCounts = andCount == 0 ? EMPTY_INT_ARRAY : new int[andCount];
            int maxAndChildCount = 0;
            if (entryCount > atomCount) {
                int[] parentCounts = new int[entryCount];
                for (int i = 0; i < entries.size(); i++) {
                    BuildEntry entry = entries.get(i);
                    if (entry.operation == PrefilterOp.ATOM) {
                        continue;
                    }
                    int parentNew = remap[i];
                    if (entry.operation == PrefilterOp.AND) {
                        int childCount = entry.childIndexes.length;
                        andChildCounts[parentNew - firstAndEntry] = childCount;
                        maxAndChildCount = Math.max(maxAndChildCount, childCount);
                    }
                    for (int childOld : entry.childIndexes) {
                        parentCounts[remap[childOld]]++;
                    }
                }
                parentOffsets = new int[entryCount + 1];
                int totalParentEdges = 0;
                for (int entry = 0; entry < entryCount; entry++) {
                    parentOffsets[entry] = totalParentEdges;
                    totalParentEdges += parentCounts[entry];
                }
                parentOffsets[entryCount] = totalParentEdges;
                parentEntries = new int[totalParentEdges];
                int[] parentCursor = Arrays.copyOf(parentOffsets, entryCount);
                for (int i = 0; i < entries.size(); i++) {
                    BuildEntry entry = entries.get(i);
                    if (entry.operation == PrefilterOp.ATOM) {
                        continue;
                    }
                    int parentNew = remap[i];
                    for (int childOld : entry.childIndexes) {
                        int childNew = remap[childOld];
                        parentEntries[parentCursor[childNew]++] = parentNew;
                    }
                }
            }

            int patternCount = regexpRootIndexes.size();
            int unfilteredCount = 0;
            int[] entryRegexpCounts = entryCount == 0 ? EMPTY_INT_ARRAY : new int[entryCount];
            for (int regexpId = 0; regexpId < patternCount; regexpId++) {
                int oldRoot = regexpRootIndexes.get(regexpId);
                if (oldRoot == -1) {
                    unfilteredCount++;
                }
                else {
                    entryRegexpCounts[remap[oldRoot]]++;
                }
            }

            int[] unfilteredRegexpIds = unfilteredCount == 0 ? EMPTY_INT_ARRAY : new int[unfilteredCount];
            int[] entryRegexpOffsets = entryCount == 0 ? EMPTY_INT_ARRAY : new int[entryCount + 1];
            int totalFiltered = 0;
            for (int entry = 0; entry < entryCount; entry++) {
                entryRegexpOffsets[entry] = totalFiltered;
                totalFiltered += entryRegexpCounts[entry];
            }
            if (entryCount > 0) {
                entryRegexpOffsets[entryCount] = totalFiltered;
            }
            int[] entryRegexpIds = totalFiltered == 0 ? EMPTY_INT_ARRAY : new int[totalFiltered];
            int[] regexpCursor = entryCount == 0 ? EMPTY_INT_ARRAY : Arrays.copyOf(entryRegexpOffsets, entryCount);
            int unfilteredIndex = 0;
            for (int regexpId = 0; regexpId < patternCount; regexpId++) {
                int oldRoot = regexpRootIndexes.get(regexpId);
                if (oldRoot == -1) {
                    unfilteredRegexpIds[unfilteredIndex++] = regexpId;
                }
                else {
                    int newRoot = remap[oldRoot];
                    entryRegexpIds[regexpCursor[newRoot]++] = regexpId;
                }
            }

            return new PrefilterTree(
                    atomCount,
                    firstAndEntry,
                    entryCount,
                    unfilteredRegexpIds,
                    parentOffsets,
                    parentEntries,
                    andChildCounts,
                    maxAndChildCount <= 0xFF,
                    entryRegexpOffsets,
                    entryRegexpIds);
        }

        // Decides whether a prefilter can guard its regexp, removing from each AND the children that
        // cannot. An AND is kept when any child is; an OR only when every child is, so its walk stops
        // at the first child that is not. Nested alternations build prefilters tens of thousands of
        // levels deep, so this walk and the others over prefilters keep their nesting on the heap.
        private boolean keepNode(Prefilter prefilter)
        {
            if (prefilter == null) {
                return false;
            }
            if (prefilter.op() != PrefilterOp.AND && prefilter.op() != PrefilterOp.OR) {
                return keepLeaf(prefilter);
            }

            Deque<KeepFrame> frames = new ArrayDeque<>();
            frames.addLast(new KeepFrame(prefilter));
            while (true) {
                KeepFrame frame = frames.getLast();
                boolean isAnd = frame.prefilter.op() == PrefilterOp.AND;
                if (frame.nextChildIndex < frame.children.size() && (isAnd || !frame.anyChildDropped)) {
                    Prefilter child = frame.children.get(frame.nextChildIndex++);
                    if (child.op() == PrefilterOp.AND || child.op() == PrefilterOp.OR) {
                        frames.addLast(new KeepFrame(child));
                    }
                    else {
                        frame.childVisited(child, keepLeaf(child));
                    }
                    continue;
                }

                boolean kept = isAnd ? frame.prefilter.retainChildren(frame.keptChildren::contains) : !frame.anyChildDropped;
                frames.removeLast();
                if (frames.isEmpty()) {
                    return kept;
                }
                frames.getLast().childVisited(frame.prefilter, kept);
            }
        }

        private boolean keepLeaf(Prefilter prefilter)
        {
            return switch (prefilter.op()) {
                case ALL, NONE -> false;
                case ATOM -> prefilter.atom().length() >= minimumAtomLength;
                case AND, OR -> throw new IllegalArgumentException("not a leaf: " + prefilter.op());
            };
        }

        private static final class KeepFrame
        {
            private final Prefilter prefilter;
            private final List<Prefilter> children;
            // Only an AND removes children, so only its frame holds the kept child objects, which
            // Prefilter compares by identity.
            private final Set<Prefilter> keptChildren;
            private int nextChildIndex;
            private boolean anyChildDropped;

            private KeepFrame(Prefilter prefilter)
            {
                this.prefilter = prefilter;
                this.children = prefilter.children();
                this.keptChildren = prefilter.op() == PrefilterOp.AND ? new HashSet<>() : null;
            }

            private void childVisited(Prefilter child, boolean kept)
            {
                if (!kept) {
                    anyChildDropped = true;
                }
                else if (keptChildren != null) {
                    keptChildren.add(child);
                }
            }
        }

        // Adds the entries of a kept prefilter, each after its children's, and returns the root's index.
        private int addInternal(Prefilter prefilter)
        {
            if (prefilter.op() == PrefilterOp.ATOM) {
                return addAtomEntry(prefilter.atom());
            }

            Deque<AddFrame> frames = new ArrayDeque<>();
            frames.addLast(new AddFrame(prefilter));
            while (true) {
                AddFrame frame = frames.getLast();
                if (frame.nextChildIndex < frame.children.size()) {
                    Prefilter child = frame.children.get(frame.nextChildIndex);
                    if (child.op() == PrefilterOp.ATOM) {
                        frame.childIndexes[frame.nextChildIndex++] = addAtomEntry(child.atom());
                    }
                    else {
                        frames.addLast(new AddFrame(child));
                    }
                    continue;
                }

                int entryIndex = addOperatorEntry(frame.prefilter.op(), frame.childIndexes);
                frames.removeLast();
                if (frames.isEmpty()) {
                    return entryIndex;
                }
                AddFrame parent = frames.getLast();
                parent.childIndexes[parent.nextChildIndex++] = entryIndex;
            }
        }

        private static final class AddFrame
        {
            private final Prefilter prefilter;
            private final List<Prefilter> children;
            private final int[] childIndexes;
            private int nextChildIndex;

            private AddFrame(Prefilter prefilter)
            {
                this.prefilter = prefilter;
                this.children = prefilter.children();
                this.childIndexes = new int[this.children.size()];
            }
        }

        private int addOperatorEntry(PrefilterOp operation, int[] childIndexes)
        {
            Arrays.sort(childIndexes);
            int uniqueCount = 1;
            for (int i = 1; i < childIndexes.length; i++) {
                if (childIndexes[i] != childIndexes[uniqueCount - 1]) {
                    childIndexes[uniqueCount++] = childIndexes[i];
                }
            }
            if (uniqueCount == 1) {
                return childIndexes[0];
            }
            int[] uniqueChildren = uniqueCount == childIndexes.length ? childIndexes : Arrays.copyOf(childIndexes, uniqueCount);
            OperatorKey key = new OperatorKey(operation, uniqueChildren);
            Integer existingEntryIndex = operatorEntries.get(key);
            if (existingEntryIndex != null) {
                return existingEntryIndex;
            }

            int entryIndex = entries.size();
            entries.add(new BuildEntry(operation, -1, uniqueChildren));
            operatorEntries.put(key, entryIndex);
            return entryIndex;
        }

        private int addAtomEntry(Slice atom)
        {
            Integer existingEntryIndex = atomEntryIndexes.get(atom);
            if (existingEntryIndex != null) {
                return existingEntryIndex;
            }

            int atomId = atoms.size();
            atoms.add(atom);
            int entryIndex = entries.size();
            entries.add(new BuildEntry(PrefilterOp.ATOM, atomId, EMPTY_INT_ARRAY));
            atomEntryIndexes.put(atom, entryIndex);
            return entryIndex;
        }
    }
}
