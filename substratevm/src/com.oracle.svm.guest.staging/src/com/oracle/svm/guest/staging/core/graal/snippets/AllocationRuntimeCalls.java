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
package com.oracle.svm.guest.staging.core.graal.snippets;

import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.BarrieredAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.guest.staging.SubstrateGuestOptions;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.option.FutureDefaultsOptionsSupport;
import com.oracle.svm.shared.util.VMError;

/**
 * Runtime targets of the foreign calls emitted by {@code SubstrateAllocationSnippets}. The
 * descriptors and lowering snippets depend on the compiler and stay in the builder. Pinned
 * allocations use the same validation as the unsafe allocation slow path.
 */
public final class AllocationRuntimeCalls {
    private AllocationRuntimeCalls() {
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static Object newMultiArrayStub(Word dynamicHub, int rank, Word dimensionsStackValue) {
        // newMultiArray does not have a fast path, so there is no need to encode the hub as an
        // object header.
        DynamicHub hub = (DynamicHub) dynamicHub.toObject();
        return newMultiArrayRecursion(hub, rank, dimensionsStackValue);
    }

    private static Object newMultiArrayRecursion(DynamicHub hub, int rank, Word dimensionsStackValue) {
        int length = dimensionsStackValue.readInt(0);
        Object result = java.lang.reflect.Array.newInstance(DynamicHub.toClass(hub.getComponentHub()), length);

        if (rank > 1) {
            UnsignedWord offset = LayoutEncoding.getArrayBaseOffset(hub.getLayoutEncoding());
            UnsignedWord endOffset = LayoutEncoding.getArrayElementOffset(hub.getLayoutEncoding(), length);

            while (offset.belowThan(endOffset)) {
                // Each newMultiArrayRecursion could create a cross-generational reference.
                BarrieredAccess.writeObject(result, offset,
                                newMultiArrayRecursion(hub.getComponentHub(), rank - 1, dimensionsStackValue.add(4)));
                offset = offset.add(ObjectLayout.singleton().getReferenceSize());
            }
        }
        return result;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void traceUnsafeAllocation(DynamicHub hub) {
        GuestStagingDependencyBridge bridge = GuestStagingDependencyBridge.singleton();
        if (bridge.isMetadataTracingEnabled() && bridge.shouldTraceMetadata(hub.getUnsafeAllocationMetadata())) {
            bridge.traceUnsafeAllocatedType(DynamicHub.toClass(hub));
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static DynamicHub slowPathHubOrUnsafeInstantiationError(DynamicHub hub) throws InstantiationException {
        validateUnsafeInstanceAllocationHub(hub);
        return hub;
    }

    public static void validateUnsafeInstanceAllocationHub(DynamicHub hub) throws InstantiationException {
        if (hub == null) {
            throw new NullPointerException("Allocation type is null.");
        } else if (!hub.isInstanceClass() || LayoutEncoding.isSpecial(hub.getLayoutEncoding())) {
            throw new InstantiationException("Can only allocate instance objects for concrete classes: " + hub.getTypeName());
        } else if (LayoutEncoding.isHybrid(hub.getLayoutEncoding())) {
            throw new InstantiationException("Cannot allocate objects of special hybrid types: " + hub.getTypeName());
        } else if (!hub.canUnsafeInstantiateAsInstanceSlowPath()) {
            Class<?> clazz = DynamicHub.toClass(hub);
            GuestStagingDependencyBridge bridge = GuestStagingDependencyBridge.singleton();
            if (exactReflection()) {
                throw bridge.reportUnsafeAllocation(clazz);
            }
            if (bridge.throwMissingRegistrationErrors()) {
                bridge.reportUnsafeAllocation(clazz);
            }
            throw new IllegalArgumentException("Type " + hub.getTypeName() + " is instantiated reflectively but was never registered." +
                            " Register the type by adding \"unsafeAllocated\" for the type in " + bridge.getReflectionConfigurationFileName() + ".");
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void arrayHubErrorStub(DynamicHub elementType) {
        if (elementType == null) {
            throw new NullPointerException("Allocation type is null.");
        } else if (elementType == DynamicHub.fromClass(void.class)) {
            throw new IllegalArgumentException("Cannot allocate void array.");
        } else if (elementType.getArrayHub() == null || !elementType.getArrayHub().isInstantiated()) {
            throw GuestStagingDependencyBridge.singleton().reportArrayInstantiation(DynamicHub.toClass(elementType), 1);
        } else {
            VMError.shouldNotReachHereUnexpectedInput(elementType); // ExcludeFromJacocoGeneratedReport
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static DynamicHub getOrCreateArrayHub(DynamicHub componentType) {
        assert SubstrateGuestOptions.isRuntimeClassLoadingSupported();
        return componentType.getOrCreateArrayHub();
    }

    @GuestFold
    private static boolean exactReflection() {
        return FutureDefaultsOptionsSupport.singleton().exactReflection();
    }
}
