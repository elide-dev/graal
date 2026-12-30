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
package com.oracle.svm.hosted.c;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.svm.core.CGlobalDataPointerSingleton;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.guest.staging.c.CGlobalDataImpl;
import com.oracle.svm.guest.staging.c.CGlobalDataInfo;
import com.oracle.svm.guest.staging.c.CGlobalDataNonConstantRegistry;
import com.oracle.svm.hosted.phases.GuestFoldInvocationPlugin;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Connects the guest identities used by CGlobalData.get to the builder's section layout.
 * Constant accesses use the builder descriptor directly. Only non-constant accesses and runtime
 * compilation need an entry in the image heap, with the offset assigned by that same layout.
 */
final class GuestCGlobalData {
    private final GuestAccess guest = GuestAccess.get();
    private final CGlobalDataFeature feature;
    private final ResolvedJavaType dataType = guest.lookupType(CGlobalDataImpl.class);
    private final ResolvedJavaType infoType = guest.lookupType(CGlobalDataInfo.class);
    private final ResolvedJavaType registryType = guest.lookupType(CGlobalDataNonConstantRegistry.class);
    private final JavaConstant registry = JVMCIReflectionUtil.newInstance(registryType);
    private final JavaConstant baseAddress;
    private final Map<JavaConstant, CGlobalDataInfo> descriptors = new ConcurrentHashMap<>();
    private final Map<CGlobalDataInfo, JavaConstant> runtimeEntries = new ConcurrentHashMap<>();

    GuestCGlobalData(CGlobalDataFeature feature) {
        this.feature = feature;
        // The lowering and the runtime diagnostics must use the same relocated base.
        ResolvedJavaType baseType = guest.lookupType(CGlobalDataPointerSingleton.class);
        baseAddress = guest.invoke(guest.lookupMethod(baseType, "getRuntimeBaseAddress"), GuestImageSingletonSupport.lookup(baseType));
    }

    void register(JavaConstant value) {
        if (dataType.isInstance(value)) {
            descriptors.computeIfAbsent(value, this::createDescriptor);
        }
    }

    private JavaConstant field(JavaConstant data, String name) {
        return JVMCIReflectionUtil.readInstanceField(data, dataType, name);
    }

    private CGlobalDataInfo createDescriptor(JavaConstant data) {
        String symbolName = guest.asHostString(field(data, "symbolName"));
        JavaConstant bytes = field(data, "bytesSupplier");
        JavaConstant size = field(data, "sizeSupplier");
        Supplier<byte[]> bytesSupplier = bytes.isNull() ? null : () -> guest.asHostObject(byte[].class, guest.invoke(guest.lookupMethod(guest.lookupType(Supplier.class), "get"), bytes));
        IntSupplier sizeSupplier = size.isNull() ? null : () -> guest.invoke(guest.lookupMethod(guest.lookupType(IntSupplier.class), "getAsInt"), size).asInt();
        boolean nonConstant = field(data, "nonConstant").asBoolean();
        CGlobalDataImpl<?> description = CGlobalDataImpl.forImageLayout(symbolName, bytesSupplier, sizeSupplier, nonConstant, field(data, "deferred").asBoolean(),
                        field(data, "appLayerForwardReference").asBoolean());
        CGlobalDataInfo info = feature.registerAsAccessedOrGet(description);
        if (nonConstant) {
            JavaConstant entry = runtimeEntry(data, info);
            guest.invoke(guest.lookupMethod(registryType, "registerNonConstantSymbol", CGlobalDataInfo.class), registry, entry);
        }
        return info;
    }

    private JavaConstant runtimeEntry(JavaConstant data, CGlobalDataInfo info) {
        return runtimeEntries.computeIfAbsent(info, _ -> {
            var ctor = JVMCIReflectionUtil.getDeclaredConstructor(infoType, dataType, guest.elements.primitiveBoolean, guest.elements.primitiveInt);
            return guest.invoke(ctor, null, data, JavaConstant.FALSE, JavaConstant.forInt(info.getLayerNumber()));
        });
    }

    CGlobalDataInfo lookup(GraphBuilderContext b, JavaConstant data) {
        JavaConstant value = GuestFoldInvocationPlugin.asGuestConstant(b.getConstantReflection(), data);
        return value == null || value.isNull() ? null : descriptors.computeIfAbsent(value, this::createDescriptor);
    }

    JavaConstant runtimeInfo(GraphBuilderContext b, JavaConstant data, CGlobalDataInfo info) {
        return asImageConstant(b, runtimeEntry(GuestFoldInvocationPlugin.asGuestConstant(b.getConstantReflection(), data), info));
    }

    JavaConstant registry(GraphBuilderContext b) {
        return asImageConstant(b, registry);
    }

    JavaConstant baseAddress(GraphBuilderContext b) {
        return asImageConstant(b, baseAddress);
    }

    private static JavaConstant asImageConstant(GraphBuilderContext b, JavaConstant value) {
        return b.getMetaAccess() instanceof UniverseMetaAccess metaAccess ? metaAccess.getUniverse().lookup(value) : value;
    }

    void finishLayout() {
        var assignSize = guest.lookupMethod(infoType, "assignSize", int.class);
        var assignOffset = guest.lookupMethod(infoType, "assignOffset", int.class);
        runtimeEntries.forEach((info, entry) -> {
            guest.invoke(assignSize, entry, JavaConstant.forInt(info.getSize()));
            guest.invoke(assignOffset, entry, JavaConstant.forInt(info.getOffset()));
        });
    }
}
