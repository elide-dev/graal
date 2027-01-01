/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.svm.truffle;

import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.meta.SubstrateLoweringProvider;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.thread.ContinuationsFeature;
import com.oracle.svm.core.thread.VirtualThreadMountListener;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompilationFeature;
import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompiledMethodSupport;
import com.oracle.svm.hosted.BytecodeHandlerFeature;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.truffle.api.SubstrateKnownTruffleTypes;
import com.oracle.svm.truffle.api.SubstrateThreadLocalHandshake;
import com.oracle.svm.truffle.api.SubstrateThreadLocalHandshakeSnippets;
import com.oracle.svm.truffle.api.SubstrateTruffleUniverseFactory;
import com.oracle.svm.truffle.api.SubstrateTruffleVirtualThreadSupport;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.graal.compiler.truffle.KnownTruffleTypes;
import jdk.graal.compiler.truffle.nodes.TruffleEarlyEscapeAnchorNode;

/**
 * Builder callbacks for an optimized Truffle runtime in an isolated application. The builder
 * keeps analysis metadata and compiler policy. All state retained by Truffle lives in the guest.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class IsolatedTruffleFeature implements InternalFeature {
    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(RuntimeCompilationFeature.class, TruffleBaseFeature.class, BytecodeHandlerFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(RuntimeCompiledMethodSupport.class, new TruffleRuntimeCompiledMethodSupport());
        GuestImageSingletonSupport.installRuntimeInstance(TruffleJitEnabled.class, TruffleJitEnabled.class);
        RuntimeCompilationFeature compilation = RuntimeCompilationFeature.singleton();
        ImageSingletons.lookup(TruffleBaseFeature.class).initializeGuestRuntime(compilation);
        compilation.addAfterInstallRuntimeConfigCallback(() -> {
            Providers providers = RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders();
            ImageSingletons.add(KnownTruffleTypes.class, new SubstrateKnownTruffleTypes((AnalysisMetaAccess) providers.getMetaAccess(), providers.getConstantReflection()));
        });
        compilation.setUniverseFactory(SubstrateTruffleUniverseFactory.forGuest(TruffleBaseFeature.isGuestJavaInstrumentationActive()));
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(SubstrateThreadLocalHandshake.FOREIGN_POLL);
    }

    @Override
    public void registerLowerings(RuntimeConfiguration runtimeConfig, OptionValues options, Providers providers, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings, boolean hosted) {
        new SubstrateThreadLocalHandshakeSnippets(options, providers, lowerings);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        UserError.guarantee(!SubstrateOptions.SupportCompileInIsolates.getValue(), "The isolated Truffle runtime requires -H:-SupportCompileInIsolates");
        BeforeAnalysisAccessImpl config = (BeforeAnalysisAccessImpl) access;
        if (ContinuationsFeature.isSupported()) {
            var guest = GuestAccess.get();
            var register = guest.lookupMethod(guest.lookupType(VirtualThreadMountListener.class), "register", VirtualThreadMountListener.class);
            guest.invokeStatic(register, JVMCIReflectionUtil.newInstance(guest.lookupType(SubstrateTruffleVirtualThreadSupport.class)));
        }
        config.registerAsRoot((AnalysisMethod) SubstrateThreadLocalHandshake.FOREIGN_POLL.findMethod(config.getMetaAccess()), true, "Truffle thread local foreign poll");
        config.registerAsUnsafeAllocated(TruffleEarlyEscapeAnchorNode.class);
        installGuestSafepointLowering();
        TruffleBaseFeature.initializeGuestKnownMethods(config);
        TruffleFeature.prepareGuestGraphs(config);
        GuestTruffleCompiler.install((SubstrateKnownTruffleTypes) ImageSingletons.lookup(KnownTruffleTypes.class));
        TruffleBaseFeature.preInitializeGuestEngine();
    }

    private static void installGuestSafepointLowering() {
        var source = (SubstrateLoweringProvider) RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders().getLowerer();
        var poll = SubstrateThreadLocalHandshakeSnippets.getRuntimeSnippet(source.getLowerings());
        VMError.guarantee(poll != null, "Missing Truffle safepoint lowering in the runtime compiler");
        var guest = GuestAccess.get();
        var snippets = guest.lookupType(SubstrateThreadLocalHandshakeSnippets.class);
        // The private location must refer to the same guest thread-local key as the poll graph.
        var pending = guest.invokeStatic(guest.lookupMethod(snippets, "pendingLocation"));
        var snippet = RuntimeCompilationFeature.singleton().guestLoweringSnippet(poll, Map.of(SubstrateThreadLocalHandshakeSnippets.pendingLocation(), pending));
        guest.invokeStatic(guest.lookupMethod(snippets, "installGuestLowering", SnippetInfo.class), snippet);
    }
}
