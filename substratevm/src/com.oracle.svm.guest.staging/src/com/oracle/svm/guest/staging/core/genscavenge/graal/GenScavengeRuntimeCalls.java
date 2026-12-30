/*
 * Copyright (c) 2014, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.genscavenge.graal;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.meta.GuestFold;

/**
 * Runtime targets extracted from {@code BarrierSnippets} and {@code GenScavengeAllocationSupport}.
 * The builder retains the compiler snippets and foreign call descriptors. The serial and epsilon
 * collectors share the allocation paths. Only collectors with a remembered set emit write barriers.
 */
public final class GenScavengeRuntimeCalls {
    private GenScavengeRuntimeCalls() {
    }

    /**
     * The existing {@code HeapImpl} singleton supplies the two calls into interruptible allocation.
     * Remove this interface when {@code ThreadLocalAllocation} moves to guest staging. Allocation
     * can collect before it returns. Once it returns, the caller must mark the object's cards
     * before another collection can occur.
     */
    public interface AllocationSupport {
        @Uninterruptible(reason = "Switch from uninterruptible to interruptible code.", calleeMustBe = false)
        Object slowNewInstanceInterruptibly(Word objectHeader);

        @Uninterruptible(reason = "Switch from uninterruptible to interruptible code.", calleeMustBe = false)
        Object slowNewArrayLikeObjectInterruptibly(Word objectHeader, int length, byte[] podReferenceMap);
    }

    @GuestFold
    private static AllocationSupport allocationSupport() {
        return (AllocationSupport) Heap.getHeap();
    }

    /**
     * The outlined write barriers use the collector's existing {@code RememberedSet} singleton.
     * Call {@code ObjectHeaderImpl.isUnalignedObject} directly once it moves to guest staging.
     * Fold the remaining operations back into {@code RememberedSet} when it moves there.
     */
    public interface WriteBarrierSupport {
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        boolean isUnalignedObject(Object object);

        /**
         * Marks an object as dirty. May only be called for objects for which remembered set tracking is
         * enabled. This tells the GC that the object may contain a reference to another generation
         * (from old generation to young generation, or from image heap to runtime heap).
         */
        @AlwaysInline("GC performance")
        @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
        void dirtyCardForAlignedObject(Object object, boolean verifyOnly);

        /**
         * Marks an object as dirty. May only be called for objects for which remembered set tracking is
         * enabled. This tells the GC that the object may contain a reference to another generation
         * (from old generation to young generation, or from image heap to runtime heap).
         */
        @AlwaysInline("GC performance")
        @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
        void dirtyCardForUnalignedObject(Object object, Pointer address, boolean verifyOnly);

        /**
         * Marks a range within an array object as dirty. May only be called for objects for which
         * remembered set tracking is enabled. This tells the GC that the object may contain references
         * to another generation (from old generation to young generation, or from image heap to runtime
         * heap).
         */
        @AlwaysInline("GC performance")
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        void dirtyCardRangeForUnalignedObject(Object object, Pointer startAddress, Pointer endAddress);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void postWriteBarrierStub(Object object, Pointer address) {
        WriteBarrierSupport barriers = ImageSingletons.lookup(WriteBarrierSupport.class);
        if (barriers.isUnalignedObject(object)) {
            barriers.dirtyCardForUnalignedObject(object, address, false);
        } else {
            barriers.dirtyCardForAlignedObject(object, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void arrayRangePostWriteBarrierStub(Object object, Pointer startAddress, Pointer endAddress) {
        WriteBarrierSupport barriers = ImageSingletons.lookup(WriteBarrierSupport.class);
        if (barriers.isUnalignedObject(object)) {
            barriers.dirtyCardRangeForUnalignedObject(object, startAddress, endAddress);
        } else {
            // Arrays in aligned chunks are always marked imprecise.
            barriers.dirtyCardForAlignedObject(object, false);
        }
    }

    /*
     * The allocation slow paths are uninterruptible to ensure that newly allocated objects are
     * either young or have all their covered cards marked dirty. This allows the compiler to
     * eliminate GC write barriers for initializing writes.
     */
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.")
    private static Object slowNewInstance(Word objectHeader) {
        StackOverflowCheck.singleton().makeYellowZoneAvailable();
        try {
            Object result = allocationSupport().slowNewInstanceInterruptibly(objectHeader);
            Heap.getHeap().dirtyAllReferencesOf(result);
            return result;
        } finally {
            StackOverflowCheck.singleton().protectYellowZone();
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.")
    private static Object slowNewArray(Word objectHeader, int length) {
        StackOverflowCheck.singleton().makeYellowZoneAvailable();
        try {
            Object result = allocationSupport().slowNewArrayLikeObjectInterruptibly(objectHeader, length, null);
            Heap.getHeap().dirtyAllReferencesOf(result);
            return result;
        } finally {
            StackOverflowCheck.singleton().protectYellowZone();
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.")
    private static Object slowNewPodInstance(Word objectHeader, int arrayLength, byte[] referenceMap) {
        StackOverflowCheck.singleton().makeYellowZoneAvailable();
        try {
            Object result = allocationSupport().slowNewArrayLikeObjectInterruptibly(objectHeader, arrayLength, referenceMap);
            Heap.getHeap().dirtyAllReferencesOf(result);
            return result;
        } finally {
            StackOverflowCheck.singleton().protectYellowZone();
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Just to be consistent with the other allocation slowpath code.")
    private static Object slowNewStoredContinuation(Word objectHeader, int length) {
        StackOverflowCheck.singleton().makeYellowZoneAvailable();
        try {
            /* Stored continuations only use explicit write barriers, so no dirtying needed. */
            return allocationSupport().slowNewArrayLikeObjectInterruptibly(objectHeader, length, null);
        } finally {
            StackOverflowCheck.singleton().protectYellowZone();
        }
    }
}
