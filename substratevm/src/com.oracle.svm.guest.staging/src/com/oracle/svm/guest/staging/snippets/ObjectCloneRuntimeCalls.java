/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.snippets;

import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.BarrieredAccess;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.JavaMemoryUtil;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.graal.MemoryBarriers;
import com.oracle.svm.guest.staging.core.graal.MemoryBarriers.BarrierKind;
import com.oracle.svm.guest.staging.core.heap.InstanceReferenceMapDecoder;
import com.oracle.svm.guest.staging.core.heap.Pod;
import com.oracle.svm.guest.staging.core.heap.PodReferenceMapDecoder;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.guest.staging.hub.DynamicHubSupport;
import com.oracle.svm.guest.staging.hub.HubType;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.UnsignedUtils;
import com.oracle.svm.shared.util.VMError;

/**
 * Runtime implementation of {@link Object#clone()}. The compiler lowers non-virtualized clones in
 * {@code SubstrateObjectCloneSnippets} to a call to this guest method.
 */
public final class ObjectCloneRuntimeCalls {
    private ObjectCloneRuntimeCalls() {
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+13/src/hotspot/share/prims/jvm.cpp#L645-L694")
    private static Object doClone(Object original) throws CloneNotSupportedException {
        if (original == null) {
            throw new NullPointerException();
        } else if (!(original instanceof Cloneable)) {
            throw new CloneNotSupportedException("Object is no instance of Cloneable: " + original.getClass().getName());
        }

        DynamicHub hub = KnownIntrinsics.readHub(original);
        if (hub.getHubType() == HubType.REFERENCE_INSTANCE) {
            throw new CloneNotSupportedException("Subclasses of java.lang.ref.Reference are not cloneable: " + hub.getName());
        }

        int layoutEncoding = hub.getLayoutEncoding();
        boolean isArrayLike = LayoutEncoding.isArrayLike(layoutEncoding);

        Object result;
        if (isArrayLike) {
            if (KnownIntrinsics.fastPath(LayoutEncoding.isArray(layoutEncoding))) {
                int length = KnownIntrinsics.readArrayLikeLength(original);
                Object newArray = KnownIntrinsics.unvalidatedNewArray(DynamicHub.toClass(hub.getComponentHub()), length);
                if (LayoutEncoding.isObjectArray(layoutEncoding)) {
                    JavaMemoryUtil.copyObjectArrayForward(original, 0, newArray, 0, length, layoutEncoding);
                } else {
                    JavaMemoryUtil.copyPrimitiveArrayForward(original, 0, newArray, 0, length, layoutEncoding);
                }
                return newArray;
            } else if (Pod.RuntimeSupport.isPresent() && hub.isPodInstanceClass()) {
                result = PodReferenceMapDecoder.clone(original, hub, layoutEncoding);
            } else {
                throw VMError.shouldNotReachHere("Hybrid classes do not support Object.clone().");
            }
        } else {
            result = KnownIntrinsics.unvalidatedAllocateInstance(DynamicHub.toClass(hub));
        }

        /*
         * Now, we know that we have an object with an instance reference map. The UniverseBuilder
         * actively groups object references together. So, the loop below will typically be only
         * executed for a very small number of iterations.
         */
        Pointer refMapPos = (Pointer) DynamicHubSupport.getInstanceReferenceMap(hub);
        int entryCount = refMapPos.readInt(0);
        refMapPos = refMapPos.add(4);

        int referenceSize = ObjectLayout.singleton().getReferenceSize();

        assert entryCount >= 0;
        UnsignedWord sizeOfEntries = Word.unsigned(InstanceReferenceMapDecoder.MAP_ENTRY_SIZE).multiply(entryCount);
        Pointer refMapEnd = refMapPos.add(sizeOfEntries);

        long curOffset = ObjectLayout.singleton().getFirstFieldOffset();
        while (refMapPos.belowThan(refMapEnd)) {
            int objectOffset = refMapPos.readInt(0);
            refMapPos = refMapPos.add(4);

            long count = refMapPos.readInt(0);
            refMapPos = refMapPos.add(4);

            /* Copy non-object data. */
            long primitiveDataSize = objectOffset - curOffset;
            assert primitiveDataSize >= 0;
            assert curOffset >= 0;
            JavaMemoryUtil.copyForward(original, Word.unsigned(curOffset), result, Word.unsigned(curOffset), Word.unsigned(primitiveDataSize));
            curOffset += primitiveDataSize;

            /* Copy object data. */
            assert curOffset >= 0;
            assert count >= 0;
            JavaMemoryUtil.copyReferencesForward(original, Word.unsigned(curOffset), result, Word.unsigned(curOffset), Word.unsigned(count));
            curOffset += count * referenceSize;
        }

        /* Copy remaining non-object data. */
        int endOffset = isArrayLike ? LayoutEncoding.getArrayBaseOffsetAsInt(layoutEncoding)
                        : UnsignedUtils.safeToInt(LayoutEncoding.getPureInstanceAllocationSize(layoutEncoding));
        long primitiveDataSize = endOffset - curOffset;
        assert primitiveDataSize >= 0;
        assert curOffset >= 0;
        JavaMemoryUtil.copyForward(original, Word.unsigned(curOffset), result, Word.unsigned(curOffset), Word.unsigned(primitiveDataSize));
        curOffset += primitiveDataSize;
        assert curOffset == endOffset;

        /* Reset monitor to uninitialized values. */
        int monitorOffset = hub.getMonitorOffset();
        if (monitorOffset != 0) {
            BarrieredAccess.writeObject(result, monitorOffset, null);
        }

        /* Reset identity hashcode if it is outside the object header. */
        if (ObjectLayout.singleton().isIdentityHashFieldAtTypeSpecificOffset()) {
            int offset = LayoutEncoding.getIdentityHashOffset(result);
            ObjectAccess.writeInt(result, offset, 0);
        }

        /*
         * Emit a STORE_STORE barrier to ensure that other threads see consistent values for final
         * fields and VM internal fields.
         */
        MemoryBarriers.memoryBarrier(BarrierKind.STORE_STORE);

        return result;
    }
}
