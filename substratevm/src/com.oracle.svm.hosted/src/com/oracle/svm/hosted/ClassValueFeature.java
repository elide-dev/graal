/*
 * Copyright (c) 2015, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.jdk.ClassValueSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Retains entries that were computed in the guest for reachable classes and ClassValue instances.
 * Both the ClassValue and its replacement ConcurrentHashMap remain in the guest.
 */
@AutomaticallyRegisteredFeature
public final class ClassValueFeature implements InternalFeature {

    @Override
    public void duringSetup(DuringSetupAccess access) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType map = guest.lookupType(ConcurrentHashMap.class);
        Map<JavaConstant, JavaConstant> values = ClassValueSupport.getValues();
        var setup = (JVMCIFeatureAccess.DuringSetupAccess) access;
        setup.registerObjectReachabilityHandler(obj -> values.computeIfAbsent(obj, _ -> JVMCIReflectionUtil.newInstance(map)), guest.lookupType(ClassValue.class));
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess access) {
        Map<JavaConstant, JavaConstant> values = ClassValueSupport.getValues();
        if (values.isEmpty()) {
            return;
        }

        GuestAccess guest = GuestAccess.get();
        var reflection = guest.getProviders().getConstantReflection();
        var classValue = guest.lookupType(ClassValue.class);
        var map = guest.lookupType(Map.class);
        var identity = JVMCIReflectionUtil.getUniqueDeclaredField(classValue, "identity");
        var classValueMap = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(Class.class), "classValueMap");
        var containsKey = guest.lookupMethod(map, "containsKey", Object.class);
        var get = guest.lookupMethod(classValue, "get", Class.class);
        var put = guest.lookupMethod(map, "put", Object.class, Object.class);
        var support = guest.lookupType(ClassValueSupport.class);
        support.initialize();
        JavaConstant nullMarker = JVMCIReflectionUtil.readStaticField(support, "NULL_MARKER");

        var impl = (FeatureImpl.DuringAnalysisAccessImpl) access;
        Set<JavaConstant> changed = new HashSet<>();
        for (AnalysisType type : impl.getUniverse().getTypes()) {
            if (!type.isReachable()) {
                continue;
            }
            JavaConstant mirror = reflection.asJavaClass(OriginalClassProvider.getOriginalType(type));
            JavaConstant existing = reflection.readFieldValue(classValueMap, mirror);
            if (existing.isNull()) {
                continue;
            }
            for (var entry : values.entrySet()) {
                JavaConstant runtimeMap = entry.getValue();
                if (!guest.invoke(containsKey, runtimeMap, mirror).asBoolean()) {
                    /* ClassValue.get would run user code for an absent entry. Test identity first. */
                    JavaConstant key = reflection.readFieldValue(identity, entry.getKey());
                    if (guest.invoke(containsKey, existing, key).asBoolean()) {
                        JavaConstant value = guest.invoke(get, entry.getKey(), mirror);
                        guest.invoke(put, runtimeMap, mirror, value.isNull() ? nullMarker : value);
                        changed.add(runtimeMap);
                    }
                }
            }
        }

        int numTypes = impl.getUniverse().getTypes().size();
        var reason = new OtherReason("Manual rescan triggered from " + ClassValueFeature.class);
        changed.forEach(obj -> impl.getUniverse().getHeapScanner().rescanConstant(obj, reason));
        if (numTypes != impl.getUniverse().getTypes().size()) {
            access.requireAnalysisIteration();
        }
    }
}
