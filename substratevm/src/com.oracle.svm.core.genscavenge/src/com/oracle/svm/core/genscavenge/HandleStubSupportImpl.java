/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.core.genscavenge;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.HandleStubSupport;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.locks.VMMutex;
import com.oracle.svm.core.thread.SafepointSlowpath;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.guest.staging.core.heap.ObjectReferenceVisitor;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.InitialLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.api.replacements.Fold;

/**
 * The serial collector's side of {@link HandleStubSupport}.
 *
 * <p>
 * A registry is a native block of longs (see the {@code R_*} indices). Its entries are one native
 * array of stub addresses: the first {@code oldCount} entries are stubs whose referent is in the
 * old generation, the rest are stubs whose referent may still be young (every stub starts there).
 * The registries themselves are listed in a native table that only {@link #createRegistry} and
 * {@link #destroyRegistry} change, under {@link #tableMutex}.
 *
 * <p>
 * Every change of a registry or of the table happens in one uninterruptible method, so a collection
 * (which runs at a safepoint) never sees an array pointer, a capacity, a count or an entry half
 * written. The collector reads the registries at three points:
 * <ol>
 * <li>{@link #visitRoots}, after the other roots: the referent of every stub whose count is above
 * the registry's "no native references" value and whose flags have none of the registry's root
 * suppressing bits is visited like a stack slot, so a copying collection moves it and the handle
 * word gets the new address. If the registry's owner thread (the only one whose native code may
 * change counts) is not the collecting thread and is not stopped in Java code, its native code
 * keeps running during the collection and could move a counted reference from a stub not yet read
 * to one already read; then every stub of the registry is visited ("conservative"). An incremental
 * collection reads only the young part: a referent in the old generation can neither move nor die
 * there, and what it references is found through the remembered set.</li>
 * <li>{@link #afterScan}, after marking and before any sweep or compaction, over the same part: a
 * forwarded referent's address is updated, a dead referent's stub gets {@code MARK_BIT} alone in
 * its handle word and is linked into the dead list through the high bits of its flags word, and
 * young survivors that are now old move into the old part (all survivors after a complete
 * collection).</li>
 * <li>{@link #fixupBeforeCompaction}, in a compacting complete collection: every stub's address is
 * updated to the referent's location after compaction.</li>
 * </ol>
 * The collector never allocates, frees or reuses a stub and never calls the embedder.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = InitialLayerOnly.class)
public final class HandleStubSupportImpl implements HandleStubSupport {
    /* Registry layout: indices of longs. */
    private static final int R_COUNT_OFFSET = 0;
    private static final int R_HANDLE_OFFSET = 1;
    private static final int R_FLAGS_OFFSET = 2;
    private static final int R_SUPPRESS_MASK = 3;
    private static final int R_NO_NATIVE_REFS = 4;
    private static final int R_ENTRIES = 5;
    private static final int R_SIZE = 6;
    private static final int R_CAPACITY = 7;
    private static final int R_OLD_COUNT = 8;
    private static final int R_DEAD_HEAD = 9;
    private static final int R_DEAD_COUNT = 10;
    private static final int R_NATIVE_OWNER = 11;
    private static final int R_LONGS = 12;

    private static final int INITIAL_CAPACITY = 1024;

    private final VMMutex tableMutex = new VMMutex("handleStubRegistries");
    /* Native array of registry addresses; changed only under tableMutex, uninterruptibly. */
    private long table;
    private int tableSize;
    private int tableCapacity;

    @Platforms(Platform.HOSTED_ONLY.class)
    public HandleStubSupportImpl() {
    }

    @Fold
    static HandleStubSupportImpl singleton() {
        return (HandleStubSupportImpl) ImageSingletons.lookup(HandleStubSupport.class);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long get(long registry, int index) {
        return Word.<Pointer> pointer(registry).readLong(index * 8);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void set(long registry, int index, long value) {
        Word.<Pointer> pointer(registry).writeLong(index * 8, value);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long entry(long entries, long i) {
        return Word.<Pointer> pointer(entries).readLong(Word.unsigned(i * 8));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void setEntry(long entries, long i, long stub) {
        Word.<Pointer> pointer(entries).writeLong(Word.unsigned(i * 8), stub);
    }

    @Override
    public long createRegistry(long countOffset, long handleOffset, long flagsOffset, long rootSuppressMask, long noNativeReferences) {
        if ((rootSuppressMask & ~EMBEDDER_FLAGS) != 0) {
            return 0;
        }
        return createRegistry0(countOffset, handleOffset, flagsOffset, rootSuppressMask, noNativeReferences);
    }

    @Uninterruptible(reason = "The registry table must be consistent at safepoints.")
    private long createRegistry0(long countOffset, long handleOffset, long flagsOffset, long rootSuppressMask, long noNativeReferences) {
        Pointer r = UntrackedNullableNativeMemory.calloc(Word.unsigned(R_LONGS * 8));
        if (r.isNull()) {
            return 0;
        }
        long registry = r.rawValue();
        set(registry, R_COUNT_OFFSET, countOffset);
        set(registry, R_HANDLE_OFFSET, handleOffset);
        set(registry, R_FLAGS_OFFSET, flagsOffset);
        set(registry, R_SUPPRESS_MASK, rootSuppressMask);
        set(registry, R_NO_NATIVE_REFS, noNativeReferences);
        tableMutex.lockNoTransition();
        try {
            if (tableSize == tableCapacity) {
                int newCapacity = tableCapacity == 0 ? 4 : tableCapacity * 2;
                Pointer t = UntrackedNullableNativeMemory.realloc(Word.<Pointer> pointer(table), Word.unsigned(newCapacity * 8L));
                if (t.isNull()) {
                    UntrackedNullableNativeMemory.free(r);
                    return 0;
                }
                table = t.rawValue();
                tableCapacity = newCapacity;
            }
            setEntry(table, tableSize, registry);
            tableSize++;
        } finally {
            tableMutex.unlock();
        }
        return registry;
    }

    @Override
    public void destroyRegistry(long registry) {
        destroyRegistry0(registry);
    }

    @Uninterruptible(reason = "The registry table must be consistent at safepoints.")
    private void destroyRegistry0(long registry) {
        boolean found = false;
        tableMutex.lockNoTransition();
        try {
            for (int i = 0; i < tableSize; i++) {
                if (entry(table, i) == registry) {
                    setEntry(table, i, entry(table, tableSize - 1));
                    tableSize--;
                    found = true;
                    break;
                }
            }
            if (tableSize == 0 && table != 0) {
                UntrackedNullableNativeMemory.free(Word.<Pointer> pointer(table));
                table = 0;
                tableCapacity = 0;
            }
        } finally {
            tableMutex.unlock();
        }
        if (found) {
            /* The referents are no longer tracked: make every stub read as dead, not as a stale address. */
            long entries = get(registry, R_ENTRIES);
            long handleOffset = get(registry, R_HANDLE_OFFSET);
            for (long i = 0; i < get(registry, R_SIZE); i++) {
                Word.<Pointer> pointer(entry(entries, i)).writeLong(Word.signed(handleOffset), MARK_BIT);
            }
            UntrackedNullableNativeMemory.free(Word.<Pointer> pointer(get(registry, R_ENTRIES)));
            UntrackedNullableNativeMemory.free(Word.<Pointer> pointer(registry));
        }
    }

    @Override
    public long stubCount(long registry) {
        return stubCount0(registry);
    }

    @Uninterruptible(reason = "The registry must be consistent at safepoints.")
    private static long stubCount0(long registry) {
        return get(registry, R_SIZE) + get(registry, R_DEAD_COUNT);
    }

    @Override
    public int destroyRegistry(long registry, long[] stubs, Object[] referents) {
        return destroyRegistry0(registry, stubs, referents);
    }

    @Uninterruptible(reason = "The registry table must be consistent at safepoints, and no referent may move or die before it is stored.")
    private int destroyRegistry0(long registry, long[] stubs, Object[] referents) {
        long size = get(registry, R_SIZE);
        long total = size + get(registry, R_DEAD_COUNT);
        if (total > stubs.length || total > referents.length) {
            return -1;
        }
        long handleOffset = get(registry, R_HANDLE_OFFSET);
        long flagsOffset = get(registry, R_FLAGS_OFFSET);
        long entries = get(registry, R_ENTRIES);
        int n = 0;
        for (long i = 0; i < size; i++) {
            long stub = entry(entries, i);
            stubs[n] = stub;
            referents[n] = get0(stub, handleOffset);
            n++;
        }
        for (long stub = get(registry, R_DEAD_HEAD); stub != 0; n++) {
            Pointer s = Word.<Pointer> pointer(stub);
            long flags = s.readLong(Word.signed(flagsOffset));
            s.writeLong(Word.signed(flagsOffset), flags & EMBEDDER_FLAGS);
            stubs[n] = stub;
            referents[n] = null;
            stub = flags & ~EMBEDDER_FLAGS;
        }
        set(registry, R_DEAD_HEAD, 0);
        set(registry, R_DEAD_COUNT, 0);
        /* marks the registered stubs dead and frees the registry */
        destroyRegistry0(registry);
        return n;
    }

    @Override
    public boolean bind(long registry, long stub, Object obj) {
        return bind0(registry, stub, obj);
    }

    @Uninterruptible(reason = "The object must not move between taking its address and registering the stub, and the registry must be consistent at safepoints.")
    private static boolean bind0(long registry, long stub, Object obj) {
        Pointer s = Word.<Pointer> pointer(stub);
        Pointer objPointer = Word.objectToUntrackedPointer(obj);
        boolean neverReclaimed = HeapImpl.getHeapImpl().isInImageHeap(obj) || (Metaspace.isSupported() && Metaspace.singleton().isInAddressSpace(objPointer));
        if (!neverReclaimed) {
            /* Secure the capacity first: nothing is written if this fails. */
            long size = get(registry, R_SIZE);
            long capacity = get(registry, R_CAPACITY);
            if (size == capacity) {
                long newCapacity = capacity == 0 ? INITIAL_CAPACITY : capacity * 2;
                Pointer e = UntrackedNullableNativeMemory.realloc(Word.<Pointer> pointer(get(registry, R_ENTRIES)), Word.unsigned(newCapacity * 8));
                if (e.isNull()) {
                    return false;
                }
                set(registry, R_ENTRIES, e.rawValue());
                set(registry, R_CAPACITY, newCapacity);
            }
            setEntry(get(registry, R_ENTRIES), size, stub);
            set(registry, R_SIZE, size + 1);
        }
        /* An image heap or metaspace object never moves and never dies: it needs no entry. */
        s.writeLong(Word.signed(get(registry, R_HANDLE_OFFSET)), objPointer.rawValue() | MARK_BIT);
        return true;
    }

    @Override
    public Object get(long registry, long stub) {
        return get0(stub, get(registry, R_HANDLE_OFFSET));
    }

    @Uninterruptible(reason = "The address must not be used across a safepoint.")
    private static Object get0(long stub, long handleOffset) {
        long word = Word.<Pointer> pointer(stub).readLong(Word.signed(handleOffset));
        long address = word & ADDRESS_MASK;
        if (address == 0) {
            return null;
        }
        return Word.<Pointer> pointer(address).toObjectNonNull();
    }

    @Override
    public boolean setFlags(long registry, long stub, long mask, long value) {
        return setFlags0(stub, get(registry, R_HANDLE_OFFSET), get(registry, R_FLAGS_OFFSET), mask & EMBEDDER_FLAGS, value & mask & EMBEDDER_FLAGS);
    }

    @Uninterruptible(reason = "The collector writes the flags word of a stub whose referent died.")
    private static boolean setFlags0(long stub, long handleOffset, long flagsOffset, long mask, long value) {
        Pointer s = Word.<Pointer> pointer(stub);
        if ((s.readLong(Word.signed(handleOffset)) & ADDRESS_MASK) == 0) {
            return false;
        }
        long flags = s.readLong(Word.signed(flagsOffset));
        s.writeLong(Word.signed(flagsOffset), (flags & ~mask) | value);
        return true;
    }

    @Override
    public long takeDead(long registry) {
        return takeDead0(registry);
    }

    @Uninterruptible(reason = "The dead list must be consistent at safepoints.")
    private static long takeDead0(long registry) {
        long head = get(registry, R_DEAD_HEAD);
        set(registry, R_DEAD_HEAD, 0);
        set(registry, R_DEAD_COUNT, 0);
        return head;
    }

    @Override
    public long nextDead(long registry, long stub) {
        return Word.<Pointer> pointer(stub).readLong(Word.signed(get(registry, R_FLAGS_OFFSET))) & ~EMBEDDER_FLAGS;
    }

    @Override
    public long deadCountAddress(long registry) {
        return registry + R_DEAD_COUNT * 8;
    }

    @Override
    public long nativeOwnerAddress(long registry) {
        return registry + R_NATIVE_OWNER * 8;
    }

    /**
     * True if the registry's owner thread may run native code, and so change counts, while this
     * collection reads them: it is another thread and it did not stop at this safepoint from Java
     * code. A thread that is not in the thread list any more runs no code.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean ownerMayRunNativeCode(long registry) {
        long owner = get(registry, R_NATIVE_OWNER);
        if (owner == 0 || owner == CurrentIsolate.getCurrentThread().rawValue()) {
            return false;
        }
        for (IsolateThread thread = VMThreads.firstThread(); thread.isNonNull(); thread = VMThreads.nextThread(thread)) {
            if (thread.rawValue() == owner) {
                return !SafepointSlowpath.isStoppedFromJava(thread);
            }
        }
        return false;
    }

    /** Pass 1: visit the referents of stubs that native code holds counted references to. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void visitRoots(ObjectReferenceVisitor visitor, boolean complete) {
        HandleStubSupportImpl s = singleton();
        for (int t = 0; t < s.tableSize; t++) {
            long registry = entry(s.table, t);
            long from = complete ? 0 : get(registry, R_OLD_COUNT);
            long size = get(registry, R_SIZE);
            if (from < size) {
                visitRootsIn(registry, from, size, ownerMayRunNativeCode(registry), visitor);
            }
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void visitRootsIn(long registry, long from, long size, boolean conservative, ObjectReferenceVisitor visitor) {
        WordPointer slot = StackValue.get(WordPointer.class);
        long entries = get(registry, R_ENTRIES);
        long countOffset = get(registry, R_COUNT_OFFSET);
        long handleOffset = get(registry, R_HANDLE_OFFSET);
        long flagsOffset = get(registry, R_FLAGS_OFFSET);
        long suppress = get(registry, R_SUPPRESS_MASK);
        long noNativeRefs = get(registry, R_NO_NATIVE_REFS);
        for (long i = from; i < size; i++) {
            Pointer stub = Word.<Pointer> pointer(entry(entries, i));
            /*
             * Unless conservative, no thread changes the counts or flags while they are read.
             * Conservative: every referent, also with a suppressing flag (native code may change
             * counts and clear flags meanwhile).
             */
            if (conservative || (stub.readLong(Word.signed(countOffset)) > noNativeRefs && (stub.readLong(Word.signed(flagsOffset)) & suppress) == 0)) {
                long word = stub.readLong(Word.signed(handleOffset));
                long address = word & ADDRESS_MASK;
                slot.write(Word.<Pointer> pointer(address));
                visitor.visitObjectReferences((Pointer) slot, false, 8, null, 1);
                long newAddress = ((Pointer) slot.read()).rawValue();
                if (newAddress != address) {
                    stub.writeLong(Word.signed(handleOffset), (word & ~ADDRESS_MASK) | newAddress);
                }
            }
        }
    }

    /** Pass 2, after marking and before sweeping or compacting. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void afterScan(boolean complete) {
        HandleStubSupportImpl s = singleton();
        for (int t = 0; t < s.tableSize; t++) {
            long registry = entry(s.table, t);
            if (complete) {
                processAll(registry);
            } else if (get(registry, R_OLD_COUNT) < get(registry, R_SIZE)) {
                processYoung(registry);
            }
        }
    }

    /**
     * Updates the handle word of a stub whose referent survives (returns its object) or marks the
     * stub dead and links it into the dead list (returns null).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Object updateOrKill(long registry, Pointer stub, long handleOffset, long flagsOffset, boolean complete) {
        long word = stub.readLong(Word.signed(handleOffset));
        Pointer p = Word.<Pointer> pointer(word & ADDRESS_MASK);
        ObjectHeaderImpl ohi = ObjectHeaderImpl.getObjectHeaderImpl();
        UnsignedWord header = ohi.readHeaderFromPointer(p);
        Object obj;
        if (ObjectHeaderImpl.isForwardedHeader(header)) {
            obj = ohi.getForwardedObject(p);
            stub.writeLong(Word.signed(handleOffset), (word & ~ADDRESS_MASK) | Word.objectToUntrackedPointer(obj).rawValue());
            return obj;
        }
        obj = p.toObjectNonNull();
        if (!complete && HeapChunk.getSpace(HeapChunk.getEnclosingHeapChunk(obj)).isOldSpace()) {
            /* An incremental collection frees nothing in the old generation (bound when already old). */
            return obj;
        }
        if (willSurviveThisCollection(obj)) {
            return obj;
        }
        /* Dead: MARK_BIT stays so that the stub still reads as bound; link it into the dead list. */
        stub.writeLong(Word.signed(handleOffset), MARK_BIT);
        long flags = stub.readLong(Word.signed(flagsOffset));
        stub.writeLong(Word.signed(flagsOffset), (flags & EMBEDDER_FLAGS) | get(registry, R_DEAD_HEAD));
        set(registry, R_DEAD_HEAD, stub.rawValue());
        set(registry, R_DEAD_COUNT, get(registry, R_DEAD_COUNT) + 1);
        return null;
    }

    /** Incremental collection: the young part; survivors now in the old generation join the old part. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void processYoung(long registry) {
        long entries = get(registry, R_ENTRIES);
        long handleOffset = get(registry, R_HANDLE_OFFSET);
        long flagsOffset = get(registry, R_FLAGS_OFFSET);
        long oldCount = get(registry, R_OLD_COUNT);
        long size = get(registry, R_SIZE);
        long i = oldCount;
        while (i < size) {
            Pointer stub = Word.<Pointer> pointer(entry(entries, i));
            Object obj = updateOrKill(registry, stub, handleOffset, flagsOffset, false);
            if (obj == null) {
                size--;
                setEntry(entries, i, entry(entries, size));
                continue;
            }
            if (HeapChunk.getSpace(HeapChunk.getEnclosingHeapChunk(obj)).isOldSpace()) {
                /* entries[oldCount] is i itself or a young survivor already processed */
                setEntry(entries, i, entry(entries, oldCount));
                setEntry(entries, oldCount, stub.rawValue());
                oldCount++;
            }
            i++;
        }
        set(registry, R_OLD_COUNT, oldCount);
        set(registry, R_SIZE, size);
    }

    /** Complete collection: every entry; all survivors are in the old generation afterwards. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void processAll(long registry) {
        long entries = get(registry, R_ENTRIES);
        long handleOffset = get(registry, R_HANDLE_OFFSET);
        long flagsOffset = get(registry, R_FLAGS_OFFSET);
        long size = get(registry, R_SIZE);
        long kept = 0;
        for (long i = 0; i < size; i++) {
            long stub = entry(entries, i);
            if (updateOrKill(registry, Word.<Pointer> pointer(stub), handleOffset, flagsOffset, true) != null) {
                setEntry(entries, kept, stub);
                kept++;
            }
        }
        set(registry, R_SIZE, kept);
        set(registry, R_OLD_COUNT, kept);
    }

    /** Same rule as {@code ReferenceObjectProcessing.willSurviveThisCollection}, before sweeping. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean willSurviveThisCollection(Object obj) {
        if (ObjectHeaderImpl.isMarked(obj)) {
            return true;
        }
        if (SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection()) {
            return false;
        }
        HeapChunk.Header<?> chunk = HeapChunk.getEnclosingHeapChunk(obj);
        Space space = HeapChunk.getSpace(chunk);
        return space.isToSpace() || space.isCompactingOldSpace();
    }

    /** Pass 3 (compacting complete collection): point every stub at its referent's new location. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void fixupBeforeCompaction(ObjectReferenceVisitor fixupVisitor) {
        HandleStubSupportImpl s = singleton();
        WordPointer slot = StackValue.get(WordPointer.class);
        for (int t = 0; t < s.tableSize; t++) {
            long registry = entry(s.table, t);
            long entries = get(registry, R_ENTRIES);
            long handleOffset = get(registry, R_HANDLE_OFFSET);
            long size = get(registry, R_SIZE);
            for (long i = 0; i < size; i++) {
                Pointer stub = Word.<Pointer> pointer(entry(entries, i));
                long word = stub.readLong(Word.signed(handleOffset));
                long address = word & ADDRESS_MASK;
                slot.write(Word.<Pointer> pointer(address));
                fixupVisitor.visitObjectReferences((Pointer) slot, false, 8, null, 1);
                long newAddress = ((Pointer) slot.read()).rawValue();
                if (newAddress != address) {
                    stub.writeLong(Word.signed(handleOffset), (word & ~ADDRESS_MASK) | newAddress);
                }
            }
        }
    }
}
