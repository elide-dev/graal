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
package com.oracle.svm.hosted.classloading;

import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.hosted.ClassLoaderFeature;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
public class ClassRegistryFeature implements InternalFeature {

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(SymbolsFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ClassInitializationSupport.singleton().initializeAtBuildTime("com.oracle.svm.espresso.classfile", "Native Image classes needed for runtime class loading initialized at build time");

        boolean runtimeClassLoading = RuntimeClassLoading.isSupported();
        ImageSingletons.add(ClassRegistries.class, new ClassRegistries(runtimeClassLoading));
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var type = guest.lookupType(ClassRegistries.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, guest.invoke(constructor, null, JavaConstant.forBoolean(runtimeClassLoading)));
        }
    }

    /**
     * The isolated VM loads application classes directly with their runtime loaders. Only the
     * in-process builder uses a Native Image class loader that needs to be replaced here.
     */
    public static void addAOTClass(ResolvedJavaType type) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var add = guest.lookupMethod(guest.lookupType(ClassRegistries.class), "addAOTClass", ClassLoader.class, Class.class);
            guest.invoke(add, null, JVMCIReflectionUtil.getClassLoader(type), JVMCIReflectionUtil.asReflectionConstant(guest, type));
        } else {
            Class<?> clazz = OriginalClassProvider.getJavaClass(type);
            ClassRegistries.addAOTClass(ClassLoaderFeature.getRuntimeClassLoader(clazz.getClassLoader()), clazz);
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        if (RuntimeClassLoading.isSupported()) {
            var access = (JVMCIFeatureAccess.BeforeAnalysisAccess) a;
            access.registerSubtypeReachabilityHandler((_, subtype) -> {
                // Shared-layer placeholders have no mirror in this build.
                if (((AnalysisType) subtype).isBackedByHostType()) {
                    ResolvedJavaType type = OriginalClassProvider.getOriginalType(subtype);
                    if (!type.isArray() && !type.isHidden()) {
                        addAOTClass(type);
                    }
                }
            }, GuestAccess.get().lookupType(Object.class));
        }
    }
}
