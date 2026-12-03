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

import com.sun.management.HotSpotDiagnosticMXBean;
import io.airlift.slice.SizeOf;

import java.lang.management.ManagementFactory;
import java.lang.ref.ReferenceQueue;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.ReentrantLock;

/// The sizes of the JDK objects that retained-size estimates count: unmodifiable lists and maps,
/// boxes, strings, and the internal layouts of JDK locks, reference queues, and native-memory
/// cleanups. Each owner keeps the sizes of its own classes.
// Loaded only when a size is estimated: parsing never sizes objects, and TeaVM cannot.
final class RetainedSizeSupport
{
    // Each class's instance size, computed once per class, for classes known only at run time,
    // such as the shape classes of every language. A generated class adds no field to the shape
    // class it extends.
    private static final ClassValue<Long> INSTANCE_SIZES = new ClassValue<>()
    {
        @Override
        protected Long computeValue(Class<?> type)
        {
            return (long) SizeOf.instanceSize(type);
        }
    };
    // The two classes of an unmodifiable list from List.of or List.copyOf: one of one or two
    // fields, and one of an array, whose empty instance every empty list shares.
    private static final int SMALL_LIST_INSTANCE_SIZE = SizeOf.instanceSize(List.of(1).getClass());
    private static final int LIST_INSTANCE_SIZE = SizeOf.instanceSize(List.of(1, 2, 3).getClass());
    private static final int STRING_INSTANCE_SIZE = SizeOf.instanceSize(String.class);
    private static final int INTEGER_INSTANCE_SIZE = SizeOf.instanceSize(Integer.class);
    // The key set and value collection an unmodifiable map makes once each is asked for.
    static final long MAP_VIEWS_SIZE = mapViewsSize(Map.of(0, 0));
    static final int ATOMIC_REFERENCE_INSTANCE_SIZE = SizeOf.instanceSize(AtomicReference.class);
    static final int ATOMIC_LONG_ARRAY_INSTANCE_SIZE = SizeOf.instanceSize(AtomicLongArray.class);
    // A ReentrantLock and its synchronizer, which adds no field to the queued synchronizer's.
    // Once two threads have contended for the lock, the synchronizer keeps one queue node as its
    // head for good; a waiter that acquires the lock replaces the head and unlinks the old one, so
    // no more than one stays once contention ends. It is counted whether or not the lock was ever
    // contended.
    static final long LOCK_BYTES = (long) SizeOf.instanceSize(ReentrantLock.class) + SizeOf.instanceSize(AbstractQueuedSynchronizer.class) + SizeOf.instanceSize(LockQueueNodeLayout.class);
    // A ReferenceQueue and its empty lock object.
    static final long REFERENCE_QUEUE_BYTES = (long) SizeOf.instanceSize(ReferenceQueue.class) + SizeOf.instanceSize(Object.class);
    // What an automatic arena keeps to free one native allocation: its resource list and the
    // cleanup that frees the allocation.
    static final long NATIVE_CLEANUP_BYTES = (long) SizeOf.instanceSize(NativeResourceListLayout.class) + SizeOf.instanceSize(NativeCleanupLayout.class);
    // Whether a string of Latin-1 characters stores one byte each, as it does unless the JVM
    // runs with -XX:-CompactStrings. A JVM that cannot say is taken to store two.
    private static final boolean COMPACT_STRINGS = compactStrings();

    private RetainedSizeSupport() {}

    static long instanceSize(Class<?> type)
    {
        return INSTANCE_SIZES.get(type);
    }

    /// The bytes of `list`, an unmodifiable list from `List.of` or `List.copyOf`, without its
    /// elements.
    static long unmodifiableListSize(List<?> list)
    {
        int size = list.size();
        if (size == 0) {
            return 0;
        }
        return size <= 2 ? SMALL_LIST_INSTANCE_SIZE : LIST_INSTANCE_SIZE + SizeOf.sizeOfObjectArray(size);
    }

    /// The bytes of `map`, an unmodifiable map from `Map.of` or `Map.copyOf`, without its keys
    /// and values. A map of one entry holds it in two fields; a larger one probes a table of
    /// twice as many slots as it has keys and values. Every empty map is one shared instance.
    static long unmodifiableMapSize(Map<?, ?> map)
    {
        int size = map.size();
        if (size == 0) {
            return 0;
        }
        long instanceSize = instanceSize(map.getClass());
        return size == 1 ? instanceSize : instanceSize + SizeOf.sizeOfObjectArray(4 * size);
    }

    /// The bytes of `value`'s box, or zero for a value whose box the JDK caches.
    static long boxSize(int value)
    {
        return value >= -128 && value <= 127 ? 0 : INTEGER_INSTANCE_SIZE;
    }

    /// The bytes of `string` and its value array, which holds one byte per character when
    /// every character is Latin-1 and the JVM compacts strings, and two otherwise.
    static long stringSize(String string)
    {
        int length = string.length();
        boolean latin1 = COMPACT_STRINGS;
        for (int index = 0; latin1 && index < length; index++) {
            latin1 = string.charAt(index) <= 0xFF;
        }
        return STRING_INSTANCE_SIZE + SizeOf.sizeOfByteArray(latin1 ? length : 2 * length);
    }

    private static long mapViewsSize(Map<Integer, Integer> map)
    {
        return (long) SizeOf.instanceSize(map.keySet().getClass()) + SizeOf.instanceSize(map.values().getClass());
    }

    private static boolean compactStrings()
    {
        try {
            HotSpotDiagnosticMXBean diagnostics = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            return Boolean.parseBoolean(diagnostics.getVMOption("CompactStrings").getValue());
        }
        catch (RuntimeException | LinkageError ignored) {
            // A JVM without the option, or a module that does not read `jdk.management`,
            // counts two bytes per character, which is never low.
            return false;
        }
    }

    // The layouts of the JDK records that free a native allocation, which are internal: the
    // session's resource list, one reference, and the cleanup that frees the allocation, a
    // reference, three longs, and a flag.
    private record NativeResourceListLayout(Object first) {}

    private record NativeCleanupLayout(Object next, long allocationBase, long allocationSize, long byteSize, boolean shouldReserve) {}

    // The layout of the queued synchronizer's internal queue node: previous and next nodes, the
    // waiting thread, and a status word.
    private record LockQueueNodeLayout(Object previous, Object next, Object waiter, int status) {}
}
