/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.meta;

import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo.TypeReached;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.util.GuestAccess;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Operations on the guest hubs backing a hosted universe. Keep the handles scoped to the same
 * build as the hubs. In particular, hub initialization includes simulated class initializers,
 * which are invisible to the guest's class initialization queries on the original types.
 */
final class GuestHubAccess {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType hubType = DynamicHubUtils.guestType();
    private final ResolvedJavaType infoType = guest.lookupType(ClassInitializationInfo.class);
    private final ResolvedJavaMethod getHostedJavaClass = guest.lookupMethod(hubType, "getHostedJavaClass");
    private final ResolvedJavaMethod getClassInitializationInfo = guest.lookupMethod(hubType, "getClassInitializationInfo");
    private final ResolvedJavaMethod getTypeReached = guest.lookupMethod(infoType, "getTypeReached");
    private final ResolvedJavaMethod setTypeReached = guest.lookupMethod(infoType, "setTypeReached");
    private final ResolvedJavaMethod isProxyClass = guest.lookupMethod(hubType, "isProxyClass");
    private final ResolvedJavaMethod isInitialized = guest.lookupMethod(hubType, "isInitialized");
    private final ResolvedJavaMethod getSuperHub = guest.lookupMethod(hubType, "getSuperHub");
    private final ResolvedJavaMethod getArrayDimensions = guest.lookupMethod(hubType, "getArrayDimensions");
    private final ResolvedJavaMethod getArrayElementalHub = guest.lookupMethod(hubType, "getArrayElementalHub");

    ResolvedJavaType originalType(JavaConstant hub) {
        return guest.getProviders().getConstantReflection().asJavaType(guest.invoke(getHostedJavaClass, hub));
    }

    boolean isProxyClass(JavaConstant hub) {
        return guest.invoke(isProxyClass, hub).asBoolean();
    }

    boolean isInitialized(JavaConstant hub) {
        return guest.invoke(isInitialized, hub).asBoolean();
    }

    TypeReached typeReached(JavaConstant hub) {
        JavaConstant info = guest.invoke(getClassInitializationInfo, hub);
        return guest.asSafeHostObject(TypeReached.class, guest.invoke(getTypeReached, info));
    }

    void markReached(JavaConstant hub) {
        JavaConstant info = guest.invoke(getClassInitializationInfo, hub);
        if (guest.asSafeHostObject(TypeReached.class, guest.invoke(getTypeReached, info)) == TypeReached.NOT_REACHED) {
            guest.invoke(setTypeReached, info);
        }
    }

    JavaConstant superHub(JavaConstant hub) {
        return guest.invoke(getSuperHub, hub);
    }

    boolean verifyArrayShape(HostedType type, int dimensions, HostedType elementalType) {
        JavaConstant hub = type.getHubConstant();
        assert guest.invoke(getArrayDimensions, hub).asInt() == dimensions : type;
        JavaConstant expected = dimensions == 0 ? JavaConstant.NULL_POINTER : elementalType.getHubConstant();
        assert guest.invoke(getArrayElementalHub, hub).equals(expected) : type;
        return true;
    }

    /** The layout pass is single threaded. Its array and relocation caches are build-local. */
    final class Layout {
        private final ResolvedJavaMethod setSharedData = guest.lookupMethod(hubType, "setSharedData", int.class, int.class, int.class, long.class, boolean.class);
        private final ResolvedJavaMethod setClosed = guest.lookupMethod(hubType, "setClosedTypeWorldData", MethodRef[].class, int.class, short.class, short.class, short.class, short[].class);
        private final ResolvedJavaMethod setOpen = guest.lookupMethod(hubType, "setOpenTypeWorldData", MethodRef[].class, int.class, int.class, int.class, int.class, int.class,
                        int[].class, long[].class, int.class);
        private final ResolvedJavaType methodRef = guest.lookupType(MethodRef.class);
        private final JavaConstant emptyVTable = guest.asArrayConstant(methodRef);
        private final boolean useOffsets;
        // LayeredDispatchTableFeature identifies each dispatch slot by its MethodRef identity.
        private final Map<HostedMethod, JavaConstant> slots = ImageLayerBuildingSupport.buildingImageLayer() ? null : new HashMap<>();
        private final Map<LongBuffer, JavaConstant> interfaceHashTables = new HashMap<>();

        Layout(boolean useOffsets) {
            this.useOffsets = useOffsets;
        }

        void installSharedData(HostedType type, int encoding, int monitorOffset, int identityHashOffset, long referenceMapIndex) {
            guest.invoke(setSharedData, type.getHubConstant(), JavaConstant.forInt(encoding), JavaConstant.forInt(monitorOffset), JavaConstant.forInt(identityHashOffset),
                            JavaConstant.forLong(referenceMapIndex), JavaConstant.forBoolean(type.isInstantiated()));
        }

        void installClosedTypeWorld(HostedType type) {
            guest.invoke(setClosed, type.getHubConstant(), vtable(type.closedTypeWorldVTable), JavaConstant.forInt(type.getTypeID()),
                            JavaConstant.forShort(type.getTypeCheckStart()), JavaConstant.forShort(type.getTypeCheckRange()), JavaConstant.forShort(type.getTypeCheckSlot()),
                            guest.getSnippetReflection().forObject(type.getClosedTypeWorldTypeCheckSlots()));
        }

        void installOpenTypeWorld(HostedType type, DynamicHubUtils.TypeCheckData data) {
            /* Hash tables are immutable. Preserve sharing in the guest by comparing their contents. */
            long[] table = data.openTypeWorldInterfaceHashTable();
            JavaConstant hashTable = table == null ? JavaConstant.NULL_POINTER
                            : interfaceHashTables.computeIfAbsent(LongBuffer.wrap(table), key -> guest.getSnippetReflection().forObject(key.array()));
            guest.invoke(setOpen, type.getHubConstant(), vtable(type.openTypeWorldDispatchTables), JavaConstant.forInt(type.getTypeID()), JavaConstant.forInt(type.getInterfaceID()),
                            JavaConstant.forInt(type.getTypeIDDepth()), JavaConstant.forInt(type.getNumClassTypes()), JavaConstant.forInt(data.numIterableInterfaces()),
                            guest.getSnippetReflection().forObject(data.openTypeWorldTypeCheckSlots()), hashTable, JavaConstant.forInt(data.openTypeWorldInterfaceHashParam()));
        }

        private JavaConstant vtable(HostedMethod[] methods) {
            if (methods.length == 0) {
                return emptyVTable;
            }
            JavaConstant[] entries = new JavaConstant[methods.length];
            for (int i = 0; i < methods.length; i++) {
                entries[i] = slots == null ? createSlot(methods[i]) : slots.computeIfAbsent(methods[i], this::createSlot);
            }
            return guest.asArrayConstant(methodRef, entries);
        }

        private JavaConstant createSlot(HostedMethod method) {
            return MethodRefSupport.createGuestMethodRef(method, useOffsets);
        }
    }
}
