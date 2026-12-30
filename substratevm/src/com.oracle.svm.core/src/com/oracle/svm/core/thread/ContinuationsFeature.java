/*
 * Copyright (c) 2020, 2020, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.thread;

import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateControlFlowIntegrityFeature;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.graal.nodes.NewStoredContinuationNode;
import com.oracle.svm.guest.staging.core.heap.StoredContinuationAllocation;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.guest.staging.core.heap.StoredContinuation;
import com.oracle.svm.core.gc.shared.UseNativeGC;
import com.oracle.svm.core.heap.CodeReferenceMapEncoder;
import com.oracle.svm.core.heap.SubstrateReferenceMap;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.shared.singletons.ImageSingletonLoader;
import com.oracle.svm.shared.singletons.ImageSingletonWriter;
import com.oracle.svm.shared.singletons.LayeredPersistFlags;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.LayeredCallbacksSingletonTrait;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacksSupplier;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;

import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration.Plugins;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInlineOnlyInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins.Registration;
import jdk.graal.compiler.nodes.java.ArrayLengthNode;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;

@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = ContinuationsFeature.LayeredCallbacks.class)
@AutomaticallyRegisteredFeature
public class ContinuationsFeature implements InternalFeature {
    private Boolean supported;
    private Boolean previousLayerSupported;

    public static boolean isSupported() {
        ContinuationsFeature feature = ImageSingletons.lookup(ContinuationsFeature.class);
        VMError.guarantee(feature.supported != null, "Not initialized");
        return feature.supported;
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(SubstrateControlFlowIntegrityFeature.class);
    }

    @Override
    public void onRegistration(OnRegistrationAccess access) {
        ImageSingletons.add(ContinuationsFeature.class, this);
    }

    private static boolean runtimeCompilationCompatible() {
        if (!SubstrateOptions.VMContinuationsWithRuntimeCompilation.getValue()) {
            return false;
        }
        boolean lazyDeopt = Deoptimizer.Options.LazyDeoptimization.getValue();
        /*
         * The Shenandoah library is built from the fork's sources and visits
         * StoredContinuation.codeTethers through NativeGCStackWalker. Oracle's G1 library does not
         * (elide-dev/graal#6).
         */
        boolean supportedGC = !UseNativeGC.get() || SubstrateOptions.useShenandoahGC();
        UserError.guarantee(lazyDeopt && supportedGC,
                        "Option %s requires lazy deoptimization (-H:+LazyDeoptimization) and the serial or Shenandoah GC (not --gc=G1).",
                        SubstrateOptions.VMContinuationsWithRuntimeCompilation.getName());
        return true;
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        VMError.guarantee(supported == null);

        GuestAccess guest = GuestAccess.get();
        boolean guestSupportsContinuations = false;
        if (SubstrateOptions.VMContinuations.getValue()) {
            var query = guest.lookupMethod(guest.lookupType(jdk.internal.vm.ContinuationSupport.class), "isSupported");
            guestSupportsContinuations = guest.invokeStatic(query).asBoolean();
            /*
             * An isolated guest may only provide bound virtual threads. The image has its own
             * implementation of continuations and need not inherit this limitation.
             */
            boolean available = guest.isFullyIsolated() || guestSupportsContinuations;
            UserError.guarantee(available || !SubstrateOptions.VMContinuations.hasBeenSet(),
                            "Continuation support has been explicitly enabled with option %s but is not available in the host VM", SubstrateOptions.VMContinuations.getName());
            supported = available && (!DeoptimizationSupport.enabled() || runtimeCompilationCompatible()) && !SubstrateOptions.useLLVMCodegen() && SubstrateControlFlowIntegrity.singleton()
                            .continuationsSupported();
            UserError.guarantee(supported || !SubstrateOptions.VMContinuations.hasBeenSet(),
                            "Continuation support has been explicitly enabled with option %s but is not available " +
                                            "because of the runtime compilation, LLVM backend, or control flow integrity features. " +
                                            "With runtime compilation, continuations can be enabled with option %s.",
                            SubstrateOptions.VMContinuations.getName(), SubstrateOptions.VMContinuationsWithRuntimeCompilation.getName());
        } else {
            supported = false;
        }
        if (!supported || !guestSupportsContinuations) {
            /*
             * The JDK initializer checks ContinuationSupport.isSupported(). Run it after the
             * substitution takes effect so that the image can use its own implementation. If
             * support is disabled, the initializer will reject direct uses of Continuation.
             */
            JVMCIRuntimeClassInitializationSupport rci = JVMCIRuntimeClassInitializationSupport.singleton();
            rci.initializeAtRunTime("jdk.internal.vm.Continuation", "Continuation support differs between the guest and the image or is disabled");
        }

        if (ImageLayerBuildingSupport.buildingExtensionLayer()) {
            VMError.guarantee(supported == previousLayerSupported, "The previous layer supported value was %b, but the one from the current layer is %b", previousLayerSupported, supported);
        }
    }

    @Override
    public void registerInvocationPlugins(Providers providers, Plugins plugins, ParsingReason reason) {
        Registration registration = new Registration(plugins.getInvocationPlugins(), StoredContinuationAllocation.class);
        registration.register(new RequiredInlineOnlyInvocationPlugin("allocateWords", int.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod method, Receiver receiver, ValueNode wordCount) {
                var metaAccess = b.getMetaAccess();
                b.addPush(JavaKind.Object, new NewStoredContinuationNode(metaAccess.lookupJavaType(StoredContinuation.class), metaAccess.lookupJavaType(Word.class), wordCount));
                return true;
            }
        });
        registration.register(new RequiredInlineOnlyInvocationPlugin("arrayLength", StoredContinuation.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod method, Receiver receiver, ValueNode continuation) {
                return ArrayLengthNode.intrinsify(b, continuation);
            }
        });
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (isSupported()) {
            if (!ImageSingletons.contains(ContinuationSupport.class) && ImageLayerBuildingSupport.firstImageBuild()) {
                ImageSingletons.add(ContinuationSupport.class, new ContinuationSupport());
                GuestImageSingletonSupport.installRuntimeInstance(ContinuationSupport.class, ContinuationSupport.class);
            }

            var jvmci = (JVMCIFeatureAccess.BeforeAnalysisAccess) access;
            var metaAccess = jvmci.getMetaAccess();
            var continuation = metaAccess.lookupJavaType(StoredContinuation.class);
            jvmci.registerAsAccessed(JVMCIReflectionUtil.getUniqueDeclaredField(continuation, "ip"));
            jvmci.registerAsAccessed(JVMCIReflectionUtil.getUniqueDeclaredField(continuation, "originalCarrierSP"));
            // Raw stores are invisible to the analysis.
            jvmci.registerAsUnsafeAccessed(JVMCIReflectionUtil.getUniqueDeclaredField(continuation, "codeTethers"));
            if (DeoptimizationSupport.enabled() && ImageLayerBuildingSupport.firstImageBuild()) {
                /*
                 * The native GCs visit a StoredContinuation only through the frames that
                 * NativeGCStackWalker collects, so codeTethers is passed to them as one more frame
                 * with a single reference (compressed like any reference field in the heap).
                 */
                SubstrateReferenceMap tethersMap = new SubstrateReferenceMap();
                tethersMap.markReferenceAtOffset(0, true);
                CodeReferenceMapEncoder encoder = new CodeReferenceMapEncoder();
                encoder.add(tethersMap);
                byte[] encoding = NonmovableArrays.getHostedArray(encoder.encodeAll());
                long index = encoder.lookupEncoding(tethersMap);
                ContinuationSupport.singleton().setCodeTethersReferenceMap(encoding, index);
                GuestAccess guest = GuestAccess.get();
                if (guest.isFullyIsolated()) {
                    var setter = guest.lookupMethod(guest.lookupType(ContinuationSupport.class), "setCodeTethersReferenceMap", byte[].class, long.class);
                    guest.invoke(setter, GuestImageSingletonSupport.lookup(ContinuationSupport.class), guest.getSnippetReflection().forObject(encoding), JavaConstant.forLong(index));
                }
            }

            jvmci.registerJVMCIReachabilityHandler(_ -> jvmci.registerAsInHeap(continuation),
                            JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, StoredContinuationAllocation.class, "allocate", int.class));
        } else {
            access.registerReachabilityHandler(_ -> VMError.shouldNotReachHere("Virtual threads internals are reachable but support is not available or active."), StoredContinuationAllocation.class);
        }
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (isSupported() && ImageLayerBuildingSupport.firstImageBuild()) {
            var jvmci = (JVMCIFeatureAccess.BeforeCompilationAccess) access;
            long offset = jvmci.objectFieldOffset(JVMCIReflectionUtil.getUniqueDeclaredField(jvmci.getMetaAccess(), StoredContinuation.class, "ip"));
            ContinuationSupport.singleton().setIPOffset(offset);
            long tethersOffset = jvmci.objectFieldOffset(JVMCIReflectionUtil.getUniqueDeclaredField(jvmci.getMetaAccess(), StoredContinuation.class, "codeTethers"));
            ContinuationSupport.singleton().setCodeTethersOffset(tethersOffset);
            GuestAccess guest = GuestAccess.get();
            if (guest.isFullyIsolated()) {
                var setter = guest.lookupMethod(guest.lookupType(ContinuationSupport.class), "setIPOffset", long.class);
                guest.invoke(setter, GuestImageSingletonSupport.lookup(ContinuationSupport.class), JavaConstant.forLong(offset));
                var setTethers = guest.lookupMethod(guest.lookupType(ContinuationSupport.class), "setCodeTethersOffset", long.class);
                guest.invoke(setTethers, GuestImageSingletonSupport.lookup(ContinuationSupport.class), JavaConstant.forLong(tethersOffset));
            }
        }
    }

    static class LayeredCallbacks extends SingletonLayeredCallbacksSupplier {
        @Override
        public LayeredCallbacksSingletonTrait getLayeredCallbacksTrait() {
            var action = new SingletonLayeredCallbacks<ContinuationsFeature>() {
                @Override
                public LayeredPersistFlags doPersist(ImageSingletonWriter writer, ContinuationsFeature singleton) {
                    writer.writeInt("supported", ContinuationsFeature.isSupported() ? 1 : 0);
                    return LayeredPersistFlags.CALLBACK_ON_REGISTRATION;
                }

                @Override
                public void onSingletonRegistration(ImageSingletonLoader loader, ContinuationsFeature singleton) {
                    VMError.guarantee(singleton.previousLayerSupported == null);
                    singleton.previousLayerSupported = loader.readInt("supported") == 1;
                }
            };
            return new LayeredCallbacksSingletonTrait(action);
        }
    }
}
