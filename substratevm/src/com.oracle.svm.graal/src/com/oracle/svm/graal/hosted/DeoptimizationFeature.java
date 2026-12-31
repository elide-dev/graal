/*
 * Copyright (c) 2013, 2017, Oracle and/or its affiliates. All rights reserved.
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

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.impl.InternalPlatform;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.deopt.DeoptReturnStack;
import com.oracle.svm.core.deopt.DeoptimizationCanaryFeature;
import com.oracle.svm.core.deopt.DeoptimizationCounters;
import com.oracle.svm.core.deopt.DeoptimizationRuntime;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.DeoptimizedBaselineCompiledFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.snippets.DeoptTestSnippets;
import com.oracle.svm.core.graal.snippets.DeoptTester;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.util.CounterFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.CompilationAccessImpl;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;

/**
 * Feature to allow deoptimization in a generated native image.
 */
@Platforms(InternalPlatform.NATIVE_ONLY.class)
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class DeoptimizationFeature implements InternalFeature {

    private static final Method eagerDeoptStubMethod = ReflectionUtil.lookupMethod(Deoptimizer.class, "eagerDeoptStub", Pointer.class, UnsignedWord.class, UnsignedWord.class);
    private static final Method lazyDeoptStubPrimitiveReturnMethod = ReflectionUtil.lookupMethod(Deoptimizer.class, "lazyDeoptStubPrimitiveReturn", Pointer.class, UnsignedWord.class,
                    UnsignedWord.class);
    private static final Method lazyDeoptStubObjectReturnMethod = ReflectionUtil.lookupMethod(Deoptimizer.class, "lazyDeoptStubObjectReturn", Pointer.class, UnsignedWord.class, UnsignedWord.class);
    private static final Method rewriteStackStubMethod = ReflectionUtil.lookupMethod(Deoptimizer.class, "rewriteStackStub", Pointer.class, UnsignedWord.class, UnsignedWord.class,
                    DeoptimizedBaselineCompiledFrame.class, Pointer.class);
    private static final Method deoptReturnTrampolineTargetMethod = ReflectionUtil.lookupMethod(DeoptReturnStack.class, "trampolineTarget", Pointer.class);

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(DeoptimizationCanaryFeature.class, CounterFeature.class);
    }

    /**
     * Registers the runtime deoptimization entry point as a hosted root for a feature that resumes
     * execution through deoptimization at run time.
     */
    public static void registerDeoptimizeRuntimeAsRoot(BeforeAnalysisAccessImpl access, Class<?> registeredIn) {
        access.registerAsRoot((AnalysisMethod) DeoptimizationRuntime.DEOPTIMIZE.findMethod(access.getMetaAccess()), true, "Deoptimization, registered in " + registeredIn);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            ImageSingletons.add(DeoptimizationSupport.class, new DeoptimizationSupport());
            GuestImageSingletonSupport.installRuntimeInstance(DeoptimizationSupport.class, DeoptimizationSupport.class);
        }
        /* Counters for deoptimization. */
        ImageSingletons.add(DeoptimizationCounters.class, new DeoptimizationCounters());
        GuestImageSingletonSupport.installRuntimeInstance(DeoptimizationCounters.class, DeoptimizationCounters.class);
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        if (!Deoptimizer.patchesReturnAddresses()) {
            /* The deoptimization slot checks after calls are only emitted by the AMD64 backend. */
            UserError.guarantee(Platform.includedIn(Platform.AMD64.class) && !SubstrateOptions.useLLVMBackend() && !SubstrateOptions.useBitcodeBackend(),
                            "Deoptimization without return address patching (%s) is only supported on AMD64 with the default compiler backend.",
                            SubstrateOptionsParser.commandArgument(Deoptimizer.Options.DeoptPatchReturnAddresses, "-"));
            /* Returns into the deoptimization return trampoline have no software CFI marker. */
            UserError.guarantee(!SubstrateControlFlowIntegrity.useSoftwareCFI(),
                            "Deoptimization without return address patching (%s) is not supported with software control-flow integrity.",
                            SubstrateOptionsParser.commandArgument(Deoptimizer.Options.DeoptPatchReturnAddresses, "-"));
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        BeforeAnalysisAccessImpl access = (BeforeAnalysisAccessImpl) a;

        /*
         * The deoptimization stub is never called directly. It is patched in as the new return
         * address during deoptimization.
         */
        access.registerAsRoot(eagerDeoptStubMethod, true, "Eager deoptimization stub, registered in " + DeoptimizationFeature.class);
        if (Deoptimizer.Options.LazyDeoptimization.getValue()) {
            access.registerAsRoot(lazyDeoptStubPrimitiveReturnMethod, true, "Lazy deoptimization stub for primitive return values, registered in " + DeoptimizationFeature.class);
            access.registerAsRoot(lazyDeoptStubObjectReturnMethod, true, "Lazy deoptimization stub for object return values, registered in " + DeoptimizationFeature.class);
        }

        registerDeoptimizeRuntimeAsRoot(access, DeoptimizationFeature.class);

        if (DeoptReturnStack.enabled()) {
            /* Called from the trampoline code in the epilogue of the exit stub. */
            access.registerAsRoot(deoptReturnTrampolineTargetMethod, true, "Deoptimization return trampoline, registered in " + DeoptimizationFeature.class);
        }

        if (DeoptTester.enabled()) {
            access.getBigBang().addRootMethod((AnalysisMethod) DeoptTester.DEOPTTEST.findMethod(access.getMetaAccess()), true, "Deoptimization test, registered in " + DeoptimizationFeature.class);
        }
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(DeoptimizationRuntime.DEOPTIMIZE);
        if (DeoptTester.enabled()) {
            foreignCalls.register(DeoptTester.DEOPTTEST);
        }
    }

    @Override
    public void registerLowerings(RuntimeConfiguration runtimeConfig, OptionValues options, Providers providers,
                    Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings, boolean hosted) {

        if (DeoptTester.enabled()) {
            DeoptTestSnippets.registerLowerings(options, providers, lowerings);
        }
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        CompilationAccessImpl config = (CompilationAccessImpl) a;
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            HostedMetaAccess metaAccess = config.getMetaAccess();
            if (GuestAccess.get().isFullyIsolated()) {
                MethodRefSupport.initializeGuestPointers(metaAccess, DeoptimizationSupport.class, "setEagerDeoptStubPointer", eagerDeoptStubMethod);
                if (Deoptimizer.Options.LazyDeoptimization.getValue()) {
                    MethodRefSupport.initializeGuestPointers(metaAccess, DeoptimizationSupport.class, "setLazyDeoptStubPrimitiveReturnPointer", lazyDeoptStubPrimitiveReturnMethod);
                    MethodRefSupport.initializeGuestPointers(metaAccess, DeoptimizationSupport.class, "setLazyDeoptStubObjectReturnPointer", lazyDeoptStubObjectReturnMethod);
                }
                if (DeoptReturnStack.enabled()) {
                    MethodRefSupport.initializeGuestPointers(metaAccess, DeoptimizationSupport.class, "setDeoptReturnTrampolinePointers", rewriteStackStubMethod, deoptReturnTrampolineTargetMethod);
                }
                config.registerAsImmutable(GuestImageSingletonSupport.lookup(DeoptimizationSupport.class));
                return;
            }
            config.registerAsImmutable(ImageSingletons.lookup(DeoptimizationSupport.class));
            DeoptimizationSupport.setEagerDeoptStubPointer(MethodRefSupport.createMethodPointer(metaAccess.lookupJavaMethod(eagerDeoptStubMethod)));
            if (Deoptimizer.Options.LazyDeoptimization.getValue()) {
                DeoptimizationSupport.setLazyDeoptStubPrimitiveReturnPointer(MethodRefSupport.createMethodPointer(metaAccess.lookupJavaMethod(lazyDeoptStubPrimitiveReturnMethod)));
                DeoptimizationSupport.setLazyDeoptStubObjectReturnPointer(MethodRefSupport.createMethodPointer(metaAccess.lookupJavaMethod(lazyDeoptStubObjectReturnMethod)));
            }
            if (DeoptReturnStack.enabled()) {
                DeoptimizationSupport.setDeoptReturnTrampolinePointers(MethodRefSupport.createMethodPointer(metaAccess.lookupJavaMethod(rewriteStackStubMethod)),
                                MethodRefSupport.createMethodPointer(metaAccess.lookupJavaMethod(deoptReturnTrampolineTargetMethod)));
            }
        }
    }
}
