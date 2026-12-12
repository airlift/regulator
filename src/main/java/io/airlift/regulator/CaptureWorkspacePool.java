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

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.ToLongFunction;

/// A program keeps a pool of BitState and NFA workspaces for searches without a matcher, such as a
/// pattern's `find` and `findResult`, so that a pattern searched again reuses the visited bitmap,
/// job stack, queues and thread arena an earlier search built rather than allocating them for each
/// search; see [Prog#borrowBitStateWorkspace()] and [Prog#borrowNfaWorkspace()]. A search gives
/// its workspace back whether or not it matched; a search that throws drops it. The pool drops a
/// returned workspace when every slot for its engine is full or keeping it would pass the shared
/// byte limit.
///
/// A search takes a workspace by clearing its slot, so no workspace serves two searches at once,
/// and gives it back to an empty slot. Neither waits: a search that finds every slot empty builds
/// a workspace. The pool holds at most [#SLOTS] workspaces of each engine, of at most `maxBytes`
/// bytes together, the allowance the program's capture searches were planned with, so a pattern
/// no search is using keeps at most the working memory one capture search may hold.
///
/// The two engines share the byte limit, and the pool never evicts one workspace to make room for
/// another: a pooled workspace stays until a search takes it. So when one engine's workspaces
/// fill the limit, the other's are dropped at give-back, and its searches allocate their own,
/// until a search of the first engine takes one back. A pattern that once searched a short text
/// with BitState and then only long texts with the NFA can keep that BitState workspace for its
/// lifetime while every NFA search allocates. Evicting the idle engine's workspace would trade
/// this for reallocation on every search of a workload that alternates the two engines.
final class CaptureWorkspacePool
{
    // Each engine has eight slots, as the Rust regex crate's pool keeps eight stacks beside the
    // owning thread's cache, enough for a few searches at once to find a workspace.
    static final int SLOTS = 8;
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(CaptureWorkspacePool.class);
    private static final int SLOTS_INSTANCE_SIZE = SizeOf.instanceSize(AtomicReferenceArray.class);
    private static final int POOLED_BYTES_INSTANCE_SIZE = SizeOf.instanceSize(AtomicLong.class);

    private final long maxBytes;
    private final AtomicReferenceArray<BitState.PooledWorkspace> bitStateWorkspaces = new AtomicReferenceArray<>(SLOTS);
    private final AtomicReferenceArray<Nfa.Workspace> nfaWorkspaces = new AtomicReferenceArray<>(SLOTS);
    // The retained sizes of the pooled workspaces, reserved within the byte limit before a
    // workspace enters its slot and released after it leaves, so the count never exceeds the
    // limit and never falls below what the slots hold.
    private final AtomicLong pooledBytes = new AtomicLong();

    CaptureWorkspacePool(long maxBytes)
    {
        this.maxBytes = maxBytes;
    }

    /// Returns a pooled BitState workspace, which the caller then owns alone, or a new one.
    BitState.PooledWorkspace borrowBitStateWorkspace()
    {
        BitState.PooledWorkspace workspace = take(bitStateWorkspaces, BitState.PooledWorkspace::estimatedRetainedSize);
        return workspace != null ? workspace : new BitState.PooledWorkspace();
    }

    /// Gives back a BitState workspace a search borrowed and no longer uses, or drops it when
    /// every BitState slot is full or keeping it would pass the shared byte limit.
    void giveBackBitStateWorkspace(BitState.PooledWorkspace workspace)
    {
        put(bitStateWorkspaces, workspace, workspace.estimatedRetainedSize());
    }

    /// Returns a pooled NFA workspace, which the caller then owns alone, or a new one.
    Nfa.Workspace borrowNfaWorkspace()
    {
        Nfa.Workspace workspace = take(nfaWorkspaces, Nfa.Workspace::estimatedRetainedSize);
        return workspace != null ? workspace : new Nfa.Workspace();
    }

    /// Gives back an NFA workspace a search borrowed and no longer uses, or drops it when every NFA
    /// slot is full or keeping it would pass the shared byte limit.
    void giveBackNfaWorkspace(Nfa.Workspace workspace)
    {
        put(nfaWorkspaces, workspace, workspace.estimatedRetainedSize());
    }

    private <W> W take(AtomicReferenceArray<W> slots, ToLongFunction<W> retainedSize)
    {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (slots.get(slot) != null) {
                W workspace = slots.getAndSet(slot, null);
                if (workspace != null) {
                    // Unchanged since it was given back, which published it with the slot.
                    pooledBytes.addAndGet(-retainedSize.applyAsLong(workspace));
                    return workspace;
                }
            }
        }
        return null;
    }

    private <W> void put(AtomicReferenceArray<W> slots, W workspace, long bytes)
    {
        long pooled;
        do {
            pooled = pooledBytes.get();
            if (bytes > maxBytes - pooled) {
                return;
            }
        }
        while (!pooledBytes.compareAndSet(pooled, pooled + bytes));
        for (int slot = 0; slot < SLOTS; slot++) {
            if (slots.get(slot) == null && slots.compareAndSet(slot, null, workspace)) {
                return;
            }
        }
        pooledBytes.addAndGet(-bytes);
    }

    /// The pool and the workspaces it holds now, read without a lock while searches borrow and
    /// give back; a count that races them can include a workspace that was just taken, or one
    /// that finds every slot full, but never more than the byte limit of workspaces.
    long estimatedRetainedSize()
    {
        return INSTANCE_SIZE + 2 * (SLOTS_INSTANCE_SIZE + SizeOf.sizeOfObjectArray(SLOTS)) + POOLED_BYTES_INSTANCE_SIZE + pooledBytes.get();
    }

    int pooledBitStateWorkspaceCountForDiagnostics()
    {
        return pooledCount(bitStateWorkspaces);
    }

    int pooledNfaWorkspaceCountForDiagnostics()
    {
        return pooledCount(nfaWorkspaces);
    }

    private static int pooledCount(AtomicReferenceArray<?> slots)
    {
        int count = 0;
        for (int slot = 0; slot < SLOTS; slot++) {
            if (slots.get(slot) != null) {
                count++;
            }
        }
        return count;
    }
}
