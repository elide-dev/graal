/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.graal.hosted;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.FieldValueTransformer;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.c.GlobalLongSupplier;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.GraalConfiguration;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.graal.GraalCompilerSupport;
import com.oracle.svm.graal.substitutions.GraalSubstitutions;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.serviceprovider.GlobalAtomicLong;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

/**
 * This feature is used to contain functionality needed when a Graal compiler is included in a
 * native-image. This is used by RuntimeCompilation but not LibGraalFeature.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public class GraalCompilerFeature implements InternalFeature {
    @Override
    public void onRegistration(OnRegistrationAccess access) {
        ImageSingletons.add(GraalCompilerFeature.class, this);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        // The VM that discovers substitutions must evaluate their conditions before duringSetup.
        boolean runtimeCompilation = RuntimeCompilation.isEnabled();
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var type = guest.lookupType(GraalSubstitutions.class);
            var ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, guest.invoke(ctor, null, JavaConstant.forBoolean(runtimeCompilation)));
        } else {
            ImageSingletons.add(GraalSubstitutions.class, new GraalSubstitutions(runtimeCompilation));
        }
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(FieldsOffsetsFeature.class);
    }

    @Override
    public void duringSetup(DuringSetupAccess c) {
        if (!RuntimeCompilation.isEnabled()) {
            return;
        }

        if (!GuestAccess.get().isFullyIsolated()) {
            // GuestGraalFields handles phase statistics alongside guest node registration.
            ((FeatureImpl.DuringSetupAccessImpl) c).registerClassReachabilityListener(GraalCompilerSupport::registerPhaseStatistics);
        }
        if (ImageLayerBuildingSupport.buildingInitialLayer()) {
            // The application JIT can read fields of compiler metadata serialized in the base.
            ((FeatureImpl.DuringSetupAccessImpl) c).getHostVM().registerTypeReachabilityListener((a, clazz) -> {
                if (clazz.toClassName().startsWith("jdk.graal.compiler.")) {
                    var access = (FeatureImpl.DuringAnalysisAccessImpl) a;
                    for (var field : access.getUniverse().lookup(clazz).getInstanceFields(false)) {
                        access.registerAsRead((com.oracle.graal.pointsto.meta.AnalysisField) field, "shared compiler metadata");
                    }
                    access.requireAnalysisIteration();
                }
            });
        }
    }

    static class GlobalAtomicLongTransformer implements FieldValueTransformer {
        private final AtomicInteger nextId = new AtomicInteger();

        void register(BeforeAnalysisAccess access) {
            GuestAccess guest = GuestAccess.get();
            if (guest.isFullyIsolated()) {
                // The address supplier owns a global data relocation in the application heap.
                // Create it alongside its counter, without exporting the counter to the builder.
                var counter = guest.lookupType(GlobalAtomicLong.class);
                var field = JVMCIReflectionUtil.getUniqueDeclaredField(counter, "addressSupplier");
                var initialValue = guest.lookupMethod(counter, "getInitialValue");
                var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(GlobalLongSupplier.class), guest.elements.primitiveLong);
                ((FeatureImpl.BeforeAnalysisAccessImpl) access).registerFieldValueTransformer(field,
                                (receiver, originalValue) -> guest.invoke(constructor, null, guest.invoke(initialValue, receiver)));
            } else {
                access.registerFieldValueTransformer(ReflectionUtil.lookupField(GlobalAtomicLong.class, "addressSupplier"), this);
            }
        }

        @Override
        public Object transform(Object receiver, Object originalValue) {
            long initialValue = ((GlobalAtomicLong) receiver).getInitialValue();
            // Unnamed globals at the same allocation site share a key in layered images.
            String symbol = null;
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                String layer = ImageLayerBuildingSupport.buildingInitialLayer() ? "base" : "app";
                symbol = "__svm_" + layer + "_compiler_counter_" + nextId.getAndIncrement();
            }
            return new GlobalLongSupplier(initialValue, symbol);
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess c) {
        if (!RuntimeCompilation.isEnabled()) {
            return;
        }

        new GlobalAtomicLongTransformer().register(c);
        // Box lowering reflects on the application's wrapper caches. The native generator's
        // own reflection metadata need not include these fields or preserve declaration order.
        for (JavaKind kind : new JavaKind[]{JavaKind.Boolean, JavaKind.Byte, JavaKind.Char,
                        JavaKind.Double, JavaKind.Float, JavaKind.Int, JavaKind.Long, JavaKind.Short}) {
            var boxed = GuestAccess.get().lookupType(kind.toBoxedJavaClass());
            JVMCIRuntimeReflection.register(boxed);
            for (var nested : GuestClassQueries.classes(boxed, true)) {
                if (nested.toClassName().endsWith("Cache")) {
                    JVMCIRuntimeReflection.register(nested);
                    JVMCIRuntimeReflection.register(GuestClassQueries.declaredField(nested, "cache"));
                }
            }
        }

        GraalCompilerSupport.allocatePhaseStatisticsCache();

        GraalCompilerSupport.forImageBuild().setMatchRuleRegistry(new HashMap<>());
        GraalConfiguration.runtimeInstance().populateMatchRuleRegistry(GraalCompilerSupport.forImageBuild().getMatchRuleRegistry());
        if (GuestAccess.get().isFullyIsolated()) {
            GuestGraalFields.initializeCompiler(GraalCompilerSupport.forImageBuild().getMatchRuleRegistry().keySet());
        }
    }
}
