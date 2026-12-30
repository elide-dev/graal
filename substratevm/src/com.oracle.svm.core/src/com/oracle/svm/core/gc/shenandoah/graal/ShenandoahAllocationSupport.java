/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.gc.shenandoah.graal;

import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.core.gc.shared.graal.NativeGCAllocationSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;
import com.oracle.svm.core.gc.shenandoah.ShenandoahHeap;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.core.gc.shenandoah.nativelib.ShenandoahLibrary;
import com.oracle.svm.core.thread.VMOperationControl;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBytes;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.DuplicatedInNativeCode;

import org.graalvm.word.impl.Word;

import jdk.graal.compiler.api.replacements.Fold;

@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
public class ShenandoahAllocationSupport extends NativeGCAllocationSupport {
    @Fold
    static FastThreadLocalBytes<Word> tlabThreadLocal() {
        return ShenandoahHeap.barrierAndAllocationDataTL;
    }

    @Override
    public Word getThreadLocalData() {
        return tlabThreadLocal().getAddress();
    }

    @Override
    public int tlabTopOffset() {
        return ShenandoahConstants.tlabTopOffset();
    }

    @Override
    public int tlabEndOffset() {
        return ShenandoahConstants.tlabEndOffset();
    }

    /*
     * During bootstrap a null result can request VM thread startup. Only a failed attempt may
     * cross this interruptible boundary. No object has been allocated, and the retry recomputes
     * the raw hub address from the tracked Java reference. A second failure is a normal OOME.
     */
    @Override
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.", callerMustBe = true, calleeMustBe = false)
    protected Object allocateInstance0(DynamicHub hub) {
        boolean bootstrap = ShenandoahOptions.deferServiceThreads() && !VMOperationControl.serviceThreadsStarted();
        Word result = ShenandoahLibrary.allocateInstance(Word.objectToUntrackedWord(hub));
        if (bootstrap && result.isNull()) {
            VMOperationControl.ensureServiceThreads();
            result = ShenandoahLibrary.allocateInstance(Word.objectToUntrackedWord(hub));
        }
        return result.toObject();
    }

    @Override
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.", callerMustBe = true, calleeMustBe = false)
    protected Object allocateArray0(int length, DynamicHub hub) {
        boolean bootstrap = ShenandoahOptions.deferServiceThreads() && !VMOperationControl.serviceThreadsStarted();
        Word result = ShenandoahLibrary.allocateArray(Word.objectToUntrackedWord(hub), length);
        if (bootstrap && result.isNull()) {
            VMOperationControl.ensureServiceThreads();
            result = ShenandoahLibrary.allocateArray(Word.objectToUntrackedWord(hub), length);
        }
        return result.toObject();
    }

    @Override
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.", callerMustBe = true, calleeMustBe = false)
    protected Object allocateStoredContinuation0(int length, DynamicHub hub) {
        boolean bootstrap = ShenandoahOptions.deferServiceThreads() && !VMOperationControl.serviceThreadsStarted();
        Word result = ShenandoahLibrary.allocateStoredContinuation(Word.objectToUntrackedWord(hub), length);
        if (bootstrap && result.isNull()) {
            VMOperationControl.ensureServiceThreads();
            result = ShenandoahLibrary.allocateStoredContinuation(Word.objectToUntrackedWord(hub), length);
        }
        return result.toObject();
    }

    @Override
    @Uninterruptible(reason = "The newly allocated object must be young or all its covered cards must be dirty.", callerMustBe = true, calleeMustBe = false)
    protected Object allocatePod0(int length, DynamicHub hub) {
        boolean bootstrap = ShenandoahOptions.deferServiceThreads() && !VMOperationControl.serviceThreadsStarted();
        Word result = ShenandoahLibrary.allocatePod(Word.objectToUntrackedWord(hub), length);
        if (bootstrap && result.isNull()) {
            VMOperationControl.ensureServiceThreads();
            result = ShenandoahLibrary.allocatePod(Word.objectToUntrackedWord(hub), length);
        }
        return result.toObject();
    }

    @Override
    public DynamicHub allocateMetaspaceDynamicHub(int numVTableEntries) {
        DynamicHub hub = DynamicHub.fromClass(DynamicHub.class);
        return (DynamicHub) allocateMetaspaceArrayLikeObject(hub, numVTableEntries, MetaspaceAllocationKind.DYNAMIC_HUB);
    }

    @Override
    public byte[] allocateMetaspaceByteArray(int length) {
        DynamicHub hub = DynamicHub.fromClass(byte[].class);
        return (byte[]) allocateMetaspaceArrayLikeObject(hub, length, MetaspaceAllocationKind.BYTE_ARRAY);
    }

    @Override
    public int[] allocateMetaspaceIntArray(int length) {
        DynamicHub hub = DynamicHub.fromClass(int[].class);
        return (int[]) allocateMetaspaceArrayLikeObject(hub, length, MetaspaceAllocationKind.INT_ARRAY);
    }

    @Override
    public long[] allocateMetaspaceLongArray(int length) {
        DynamicHub hub = DynamicHub.fromClass(long[].class);
        return (long[]) allocateMetaspaceArrayLikeObject(hub, length, MetaspaceAllocationKind.LONG_ARRAY);
    }

    @Override
    public Object allocateMetaspaceInstance(DynamicHub hub) {
        return allocateMetaspaceInstance0(hub);
    }

    @Uninterruptible(reason = "Uses raw pointers", calleeMustBe = false)
    private static Object allocateMetaspaceArrayLikeObject(DynamicHub hub, int length, int allocationKind) {
        Word result = ShenandoahLibrary.allocateMetaspaceArray(Word.objectToUntrackedWord(hub), length, allocationKind);
        return result.toObject();
    }

    @Uninterruptible(reason = "Uses raw pointers", calleeMustBe = false)
    private static Object allocateMetaspaceInstance0(DynamicHub hub) {
        Word result = ShenandoahLibrary.allocateMetaspaceInstance(Word.objectToUntrackedWord(hub));
        return result.toObject();
    }

    @DuplicatedInNativeCode
    private interface MetaspaceAllocationKind {
        int DYNAMIC_HUB = 0;
        int BYTE_ARRAY = 1;
        int INT_ARRAY = 2;
        int LONG_ARRAY = 3;
    }
}
