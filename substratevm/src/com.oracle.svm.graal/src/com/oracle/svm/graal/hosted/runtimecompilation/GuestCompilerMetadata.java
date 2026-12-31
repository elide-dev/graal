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
package com.oracle.svm.graal.hosted.runtimecompilation;

import java.util.HashMap;
import java.util.Map;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.graal.meta.EncodedLineNumberTable;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Runtime compiler metadata in an isolated image. Use analysis identities for indexing. Only
 * the guest can construct the runtime types because their hubs belong to the application.
 */
final class GuestCompilerMetadata {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType typeClass = guest.lookupType(SubstrateType.class);
    private final ResolvedJavaMethod createType = JVMCIReflectionUtil.getDeclaredMethod(typeClass, "createInGuest", typeClass, guest.elements.primitiveInt, DynamicHubUtils.guestType());
    private final ResolvedJavaMethod createMethod = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "createInGuest",
                    int.class, byte[].class, int.class, String.class, int.class, SubstrateType.class, SubstrateType[].class, SubstrateType.class);
    private final AnalysisUniverse universe;
    private final Map<AnalysisMethod, JavaConstant> methods = new HashMap<>();
    private final Map<AnalysisType, JavaConstant> types = new HashMap<>();

    GuestCompilerMetadata(AnalysisUniverse universe) {
        this.universe = universe;
    }

    JavaConstant type(ResolvedJavaType original) {
        AnalysisType key = original instanceof AnalysisType analysisType ? analysisType : universe.lookup(original);
        JavaConstant existing = types.get(key);
        if (existing != null) {
            return existing;
        }
        key.registerAsReachable("type reachable from runtime compiler metadata");
        JavaConstant hub = ((SVMHost) universe.hostVM()).dynamicHubConstant(key);
        JavaConstant value = guest.invokeStatic(createType, JavaConstant.forInt(key.getJavaKind().ordinal()), hub);
        types.put(key, value);
        if (key.getSuperclass() != null) {
            type(key.getSuperclass());
        }
        if (key.getComponentType() != null) {
            type(key.getComponentType());
        }
        for (AnalysisType iface : key.getInterfaces()) {
            type(iface);
        }
        return value;
    }

    JavaConstant method(ResolvedJavaMethod original) {
        AnalysisMethod key = original instanceof AnalysisMethod analysisMethod ? analysisMethod : universe.lookup(original);
        JavaConstant existing = methods.get(key);
        if (existing != null) {
            return existing;
        }
        var signature = key.getSignature();
        JavaConstant[] parameters = new JavaConstant[signature.getParameterCount(false)];
        for (int index = 0; index < parameters.length; index++) {
            parameters[index] = type(signature.getParameterType(index));
        }
        // Preserve the key hash used in the snippet offset table. Line tables are primitive
        // arrays and can be copied by the external snippet reflection provider.
        byte[] lines = EncodedLineNumberTable.encode(key.getLineNumberTable());
        JavaConstant value = guest.invokeStatic(createMethod, JavaConstant.forInt(SubstrateMethod.computeFlags(key)), guest.getSnippetReflection().forObject(lines),
                        JavaConstant.forInt(key.getModifiers()), guest.asGuestString(key.getName()), JavaConstant.forInt(key.hashCode()),
                        type(key.getDeclaringClass()), guest.asArrayConstant(typeClass, parameters), type(signature.getReturnType()));
        methods.put(key, value);
        universe.getHeapScanner().rescanConstant(value, new OtherReason("runtime compiler method metadata"));
        return value;
    }
}
