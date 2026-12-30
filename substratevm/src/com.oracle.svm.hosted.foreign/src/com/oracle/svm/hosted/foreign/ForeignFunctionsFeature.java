/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.foreign;

import static com.oracle.svm.core.invoke.MethodHandleUtils.JLI_PACKAGE;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.HAS_SIDE_EFFECT;

import java.io.FileDescriptor;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Executable;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.function.Supplier;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeForeignAccessSupport;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.configure.ConfigurationParser;
import com.oracle.svm.core.ForeignSupport;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.OS;
import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.foreign.AbiUtils;
import com.oracle.svm.core.foreign.ForeignAPIPredicates.SharedArenaConfiguration;
import com.oracle.svm.core.foreign.ForeignFunctionCalls;
import com.oracle.svm.core.foreign.ForeignFunctionsRuntime;
import com.oracle.svm.core.foreign.JavaEntryPointInfo;
import com.oracle.svm.core.foreign.NativeEntryPointHelper;
import com.oracle.svm.core.foreign.NativeEntryPointInfo;
import com.oracle.svm.core.foreign.RuntimeSystemLookup;
import com.oracle.svm.core.foreign.SubstrateForeignUtil;
import com.oracle.svm.core.foreign.SubstrateMappedMemoryUtils;
import com.oracle.svm.core.foreign.Target_java_nio_MappedMemoryUtils;
import com.oracle.svm.core.foreign.phases.SubstrateOptimizeSharedArenaAccessPhase;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.code.SubstrateBackendWithAssembler;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.jdk.VectorAPIEnabled;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.nodes.SubstrateMethodCallTargetNode;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.thread.JavaThreads;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.core.JavaMemoryUtil;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.code.FactoryMethodHolder;
import com.oracle.svm.guest.staging.core.code.FactoryThrowMethodHolder;
import com.oracle.svm.guest.staging.core.code.OutlinedSBMethodHolder;
import com.oracle.svm.guest.staging.core.foreign.CallStateCapture;
import com.oracle.svm.guest.staging.core.invoke.VarHandleInitialization;
import com.oracle.svm.guest.staging.core.thread.CarrierThreadAccess;
import com.oracle.svm.guest.staging.meta.MethodPointer;
import com.oracle.svm.hosted.ConditionalConfigurationRegistry;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.ForeignHostedSupport;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.ProgressReporter;
import com.oracle.svm.hosted.SharedArenaSupport;
import com.oracle.svm.hosted.code.CEntryPointData;
import com.oracle.svm.hosted.config.ConfigurationParserUtils;
import com.oracle.svm.hosted.dynamicaccess.GuestForeignDescriptors;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.OriginalMethodProvider;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration.Plugins;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInlineOnlyInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.graphbuilderconf.NodePlugin;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.phases.BasePhase;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.CanonicalizerPhase;
import jdk.graal.compiler.phases.common.IterativeConditionalEliminationPhase;
import jdk.graal.compiler.phases.tiers.MidTierContext;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.MethodHandleWithExceptionPlugin;
import jdk.graal.compiler.util.Digest;
import jdk.graal.compiler.word.WordTypes;
import jdk.internal.foreign.MemorySessionImpl;
import jdk.internal.foreign.NativeMemorySegmentImpl;
import jdk.internal.foreign.abi.CapturableState;
import jdk.internal.foreign.abi.LinkerOptions;
import jdk.internal.misc.ScopedMemoryAccess.ScopedAccessError;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.MethodHandleAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
@Platforms(Platform.HOSTED_ONLY.class)
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public class ForeignFunctionsFeature implements InternalFeature, ForeignHostedSupport {
    static final SnippetRuntime.SubstrateForeignCallDescriptor CAPTURE_CALL_STATE = SnippetRuntime.findForeignCall(CallStateCapture.class,
                    "captureCallState", HAS_SIDE_EFFECT, LocationIdentity.any());

    private static final Map<String, String[]> REQUIRES_CONCEALED = Map.of(
                    "jdk.internal.vm.ci", new String[]{"jdk.vm.ci.code", "jdk.vm.ci.meta", "jdk.vm.ci.amd64", "jdk.vm.ci.aarch64"},
                    "java.base", new String[]{
                                    "jdk.internal.access.foreign",
                                    "jdk.internal.misc",
                                    "jdk.internal.util",
                                    "jdk.internal.foreign",
                                    "jdk.internal.foreign.abi",
                                    "jdk.internal.foreign.abi.aarch64",
                                    "jdk.internal.foreign.abi.aarch64.macos",
                                    "jdk.internal.foreign.abi.aarch64.linux",
                                    "jdk.internal.foreign.abi.x64",
                                    "jdk.internal.foreign.abi.x64.sysv",
                                    "jdk.internal.foreign.abi.x64.windows",
                                    "jdk.internal.foreign.layout"});

    /** Indicates if the registration of stubs is no longer allowed. */
    private RuntimeForeignAccessSupportImpl accessSupport;

    /** Indicates if at least one stub was registered. */
    private boolean stubsRegistered;

    private final EconomicSet<ResolvedJavaType> neverAccessesSharedArena = EconomicSet.create();

    private final EconomicSet<ResolvedJavaMethod> neverAccessesSharedArenaMethods = EconomicSet.create();

    private AbiUtils abiUtils;
    private ForeignFunctionsRuntime foreignFunctionsRuntime;
    private UpcallStubRenamingSubstitutionProcessor upcallStubRenamingSubstitutionProcessor;
    private final DirectUpcallStubFactory directUpcallStubFactory = new DirectUpcallStubFactory();

    private final Deque<JavaConstant> nativeEntryPointsInImageHeap = new ConcurrentLinkedDeque<>();

    @Fold
    public static ForeignFunctionsFeature singleton() {
        return ImageSingletons.lookup(ForeignFunctionsFeature.class);
    }

    @Override
    public void registerGuestDirectUpcall(AccessCondition condition, JavaConstant target, JavaConstant descriptor, JavaConstant[] options) {
        GuestAccess guest = GuestAccess.get();
        FunctionDescriptor fd = GuestForeignDescriptors.descriptor(guest, descriptor);
        Linker.Option[] decoded = new Linker.Option[options.length];
        for (int i = 0; i < decoded.length; i++) {
            decoded[i] = GuestForeignDescriptors.option(guest, options[i]);
        }
        accessSupport.registerDirectUpcall(condition, target, descriptor, options, fd, decoded);
    }

    @Override
    public MethodHandleWithExceptionPlugin createHandleWithExceptionPlugin(MethodHandleAccessProvider methodHandleAccess) {
        return new ForeignCapableMethodHandleWithExceptionPlugin(methodHandleAccess);
    }

    @Override
    public ResolvedJavaMethod resolveDowncallStub(JavaConstant nativeEntryPoint) {
        assert !nativeEntryPoint.isNull();
        JavaConstant hostedConstant = toHostedConstant(nativeEntryPoint);
        if (hostedConstant == null) {
            /*
             * The image heap constant is not be backed by a hosted object. This is usually the case
             * when building layered native images which is currently unsupported.
             */
            return null;
        }

        NativeEntryPointInfo resolve = NativeEntryPointHelper.extractNativeEntryPointInfo(hostedConstant);
        if (resolve == null) {
            /*
             * The NativeEntryPoint could not be found in NEP_CACHE and we cannot re-create the
             * corresponding NativeEntryPointInfo.
             */
            return null;
        }

        MethodPointer downcallStubPointer = accessSupport.ensureDowncallStubCreated(resolve);
        assert downcallStubPointer != null;
        return MethodRefSupport.getMethod(downcallStubPointer);
    }

    private static JavaConstant toHostedConstant(JavaConstant c) {
        if (c instanceof ImageHeapConstant ihc) {
            return ihc.getHostedObject(); // may be null
        }
        return c;
    }

    /**
     * Descriptor that represents both, up- and downcalls.
     */
    private record SharedDesc(FunctionDescriptor fd, LinkerOptions options) {
    }

    private record DirectUpcallDesc(GuestDirectUpcalls.Target target, JavaConstant descriptor, JavaConstant guestOptions, SharedDesc signature) {
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    private final class RuntimeForeignAccessSupportImpl extends ConditionalConfigurationRegistry implements ForeignFunctionsConfigurationParser.RegistrationSupport {

        private AnalysisMetaAccess analysisMetaAccess;

        RuntimeForeignAccessSupportImpl() {
        }

        void duringSetup(AnalysisMetaAccess metaAccess, AnalysisUniverse analysisUniverse) {
            this.analysisMetaAccess = metaAccess;
            setUniverse(analysisUniverse);
        }

        public MethodPointer ensureDowncallStubCreated(NativeEntryPointInfo resolve) {
            if (mayRegisterDowncallStub()) {
                if (!foreignFunctionsRuntime.downcallStubExists(resolve)) {
                    createStub(DowncallStubFactory.INSTANCE, resolve);
                }
                /*
                 * Downcall stub invokers exist per MethodType and may be used to invoke several
                 * downcall stubs. Ensure the invoker independently from the downcall stub
                 * registration above: the downcall stub may already exist even though the
                 * compatible invoker has not been created yet.
                 */
                ensureDowncallStubInvokerRegistered(resolve.methodType());
            }
            return (MethodPointer) foreignFunctionsRuntime.getDowncallStubPointer(resolve);
        }

        public CFunctionPointer ensureDowncallStubInvokerCreated(MethodType methodType) {
            if (mayRegisterDowncallStub()) {
                ensureDowncallStubInvokerRegistered(methodType);
            }
            return foreignFunctionsRuntime.getDowncallStubInvokerPointer(methodType);
        }

        private boolean mayRegisterDowncallStub() {
            /*
             * BuildPhaseProvider.isAnalysisFinished() closes the small window between
             * markAnalysisFinished() and this feature's afterAnalysis() calling seal().
             */
            return !isSealed() && !BuildPhaseProvider.isAnalysisFinished();
        }

        private void ensureDowncallStubInvokerRegistered(MethodType methodType) {
            if (!foreignFunctionsRuntime.downcallStubInvokerExists(methodType)) {
                createStub(DowncallStubInvokerFactory.INSTANCE, methodType);
            }
        }

        @Override
        public void registerForDowncall(AccessCondition condition, FunctionDescriptor desc, Linker.Option... options) {
            abortIfSealed();
            try {
                LinkerOptions linkerOptions = LinkerOptions.forDowncall(desc, options);
                SharedDesc sharedDesc = new SharedDesc(desc, linkerOptions);
                runConditionalTask(condition, _ -> {
                    NativeEntryPointInfo nepi = abiUtils.makeNativeEntrypoint(sharedDesc.fd, sharedDesc.options);
                    DowncallStub stub = createStub(DowncallStubFactory.INSTANCE, nepi);
                    if (stub != null) {
                        createStub(DowncallStubInvokerFactory.INSTANCE, nepi.methodType());
                    }
                });
            } catch (IllegalArgumentException e) {
                throw UserError.abort(e, "Could not register downcall");
            }
        }

        @Override
        public void registerForUpcall(AccessCondition condition, FunctionDescriptor desc, Linker.Option... options) {
            abortIfSealed();
            try {
                LinkerOptions linkerOptions = LinkerOptions.forUpcall(desc, options);
                SharedDesc sharedDesc = new SharedDesc(desc, linkerOptions);
                runConditionalTask(condition, _ -> createStub(UpcallStubFactory.INSTANCE, sharedDesc));
            } catch (IllegalArgumentException e) {
                throw UserError.abort(e, "Could not register upcall");
            }
        }

        @Override
        public void registerConfiguredDirectUpcall(AccessCondition condition, ResolvedJavaMethod method, FunctionDescriptor desc, Linker.Option[] options) {
            // The metadata parser validates that this JDK accepts no upcall options.
            VMError.guarantee(options.length == 0, "Unexpected configured upcall options");
            JavaConstant target = GuestDirectUpcalls.unreflect(method);
            JavaConstant descriptor = GuestForeignDescriptors.asGuestDescriptor(GuestAccess.get(), desc);
            registerDirectUpcall(condition, target, descriptor, new JavaConstant[0], desc, options);
        }

        @Override
        public void registerForDirectUpcall(AccessCondition condition, MethodHandle target, FunctionDescriptor desc, Linker.Option... options) {
            var reflection = GuestAccess.get().getSnippetReflection();
            JavaConstant[] guestOptions = new JavaConstant[options.length];
            for (int i = 0; i < options.length; i++) {
                guestOptions[i] = reflection.forObject(options[i]);
            }
            registerDirectUpcall(condition, reflection.forObject(target), reflection.forObject(desc), guestOptions, desc, options);
        }

        void registerDirectUpcall(AccessCondition condition, JavaConstant target, JavaConstant descriptor, JavaConstant[] guestOptions, FunctionDescriptor fd, Linker.Option[] options) {
            abortIfSealed();
            var resolved = GuestDirectUpcalls.resolve(target);
            try {
                var signature = new SharedDesc(fd, LinkerOptions.forUpcall(fd, options));
                var direct = new DirectUpcallDesc(resolved, descriptor, GuestDirectUpcalls.options(descriptor, guestOptions), signature);
                runConditionalTask(condition, _ -> {
                    JVMCIRuntimeReflection.register(resolved.method());
                    createStub(UpcallStubFactory.INSTANCE, signature);
                    createStub(directUpcallStubFactory, direct);
                });
            } catch (IllegalArgumentException e) {
                throw UserError.abort(e, "Could not register direct upcall");
            }
        }

        /**
         * Generic routine for creating a single stub. This method must be thread-safe because it is
         * called during analysis.
         *
         * @param <S> The descriptor type which instances uniquely identify the stubs at run time
         *            (e.g. {@link NativeEntryPointInfo}).
         * @param <T> The stub descriptor type (e.g. {@link SharedDesc}).
         * @param <U> The stub type (e.g. {@link DowncallStub}).
         */
        private <S, T, U extends ResolvedJavaMethod> U createStub(StubFactory<S, T, U> factory, T descriptor) {

            /*
             * If foreign function calls are generally not supported on this platform, we just
             * remember (for reporting) that there was an attempt to create a stub.
             */
            if (!ForeignFunctionsRuntime.areFunctionCallsSupported()) {
                stubsRegistered = true;
                return null;
            }

            S key = factory.createKey(ForeignFunctionsFeature.this, descriptor);

            /*
             * Early test if there is already a stub for 'key'. We do this just to save some
             * unnecessary work. However, since an equivalent stub may be created concurrently,
             * there is no guarantee that this condition holds until the end of this method
             * execution.
             */
            if (factory.stubExists(foreignFunctionsRuntime, key)) {
                return null;
            }

            U stub = factory.generateStub(analysisMetaAccess.getWrapped(), universe, key);
            AnalysisMethod analysisStub = universe.lookup(stub);

            /*
             * If 'factory.registerStub' returns 'true', then the stub created in this method
             * execution was actually "consumed" and we need to register it as root method as well.
             * If the return value is 'false', the stub was not consumed since a concurrent method
             * execution created an equal stub and this execution lost the race.
             */
            if (factory.registerStub(foreignFunctionsRuntime, key, MethodRefSupport.createMethodPointer(analysisStub))) {
                universe.getBigbang().addRootMethod(analysisStub, false, "Foreign stub, registered in " + ForeignFunctionsFeature.class);
                if (factory.registerAsEntryPoint()) {
                    analysisStub.registerAsNativeEntryPoint(CEntryPointData.createCustomUnpublished());
                }
                return stub;
            }
            return null;
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
    private final class SharedArenaSupportImpl implements SharedArenaSupport {

        @Override
        public BasePhase<MidTierContext> createOptimizeSharedArenaAccessPhase(boolean hosted) {
            VMError.guarantee(SubstrateOptions.isSharedArenaSupportEnabled(), "Support for shared arenas must be enabled");
            VMError.guarantee(!VectorAPIEnabled.getValue(), "Shared arenas cannot be used together with Vector API support (GR-65162)");

            PhaseSuite<MidTierContext> sharedArenaPhases = new PhaseSuite<>();
            if (hosted) {
                sharedArenaPhases.appendPhase(new SubstrateOptimizeSharedArenaAccessPhase(CanonicalizerPhase.create(), method -> {
                    if (getNeverAccessesSharedArena().contains(((HostedType) method.getDeclaringClass()).getWrapped())) {
                        return true;
                    }
                    return getNeverAccessesSharedArenaMethods().contains(((HostedMethod) method).getWrapped());
                }));
            } else {
                sharedArenaPhases.appendPhase(new SubstrateOptimizeSharedArenaAccessPhase(CanonicalizerPhase.create(), foreignFunctionsRuntime::isSafeCallee));
            }
            /*
             * After we injected all necessary scope wide session checks we need to cleanup any new,
             * potentially repetitive, control flow logic.
             */
            sharedArenaPhases.appendPhase(new IterativeConditionalEliminationPhase(CanonicalizerPhase.create(), false));
            sharedArenaPhases.appendPhase(CanonicalizerPhase.create());
            return sharedArenaPhases;
        }

        @Override
        public void registerSafeArenaAccessorClass(AnalysisMetaAccess metaAccess, Class<?> klass) {
            assert SubstrateOptions.isSharedArenaSupportEnabled();
            ForeignFunctionsFeature.this.registerSafeArenaAccessorClass(metaAccess, klass);
        }

        @Override
        public void registerSafeArenaAccessorsForRuntimeCompilation(Function<ResolvedJavaMethod, ResolvedJavaMethod> objectReplacer, Function<ResolvedJavaType, ResolvedJavaType> createType) {
            for (var method : getNeverAccessesSharedArenaMethods()) {
                foreignFunctionsRuntime.registerSafeArenaAccessorMethod(objectReplacer.apply(method));
            }
            for (var type : getNeverAccessesSharedArena()) {
                foreignFunctionsRuntime.registerSafeArenaAccessorClass(createType.apply(type));
            }
        }
    }

    protected ForeignFunctionsFeature() {
        /*
         * We intentionally add these exports in the constructor to avoid access errors from plugins
         * when the feature is disabled in the config.
         */
        for (var modulePackages : REQUIRES_CONCEALED.entrySet()) {
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, ForeignFunctionsFeature.class, false, modulePackages.getKey(), modulePackages.getValue());
        }
    }

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return SubstrateOptions.isForeignAPIEnabled();
    }

    @Override
    public void onRegistration(OnRegistrationAccess access) {
        ImageSingletons.add(ForeignFunctionsFeature.class, this);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        abiUtils = AbiUtils.create();
        accessSupport = new RuntimeForeignAccessSupportImpl();
        foreignFunctionsRuntime = new ForeignFunctionsRuntime(abiUtils, accessSupport::ensureDowncallStubCreated,
                        accessSupport::ensureDowncallStubInvokerCreated);
        ImageSingletons.add(RuntimeForeignAccessSupport.class, accessSupport);
        ImageSingletons.add(AbiUtils.class, abiUtils);
        ImageSingletons.add(ForeignSupport.class, new ForeignFunctionCalls());
        GuestImageSingletonSupport.installRuntimeInstance(ForeignFunctionCalls.class, ForeignSupport.class);
        ImageSingletons.add(ForeignFunctionsRuntime.class, foreignFunctionsRuntime);
        GuestForeignFunctions.install(abiUtils);
        ImageSingletons.add(ForeignHostedSupport.class, this);

        boolean sharedArenas = SubstrateOptions.isSharedArenaSupportEnabled();
        ImageSingletons.add(SharedArenaConfiguration.class, new SharedArenaConfiguration(sharedArenas));
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            ResolvedJavaType type = guest.lookupType(SharedArenaConfiguration.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, guest.invoke(constructor, null, JavaConstant.forBoolean(sharedArenas)));
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        var access = (FeatureImpl.DuringSetupAccessImpl) a;
        accessSupport.duringSetup(access.getMetaAccess(), access.getUniverse());
        upcallStubRenamingSubstitutionProcessor = new UpcallStubRenamingSubstitutionProcessor();
        access.registerSubstitutionProcessor(upcallStubRenamingSubstitutionProcessor);
        if (SubstrateOptions.isSharedArenaSupportEnabled()) {
            ImageSingletons.add(SharedArenaSupport.class, new SharedArenaSupportImpl());
        }

        ImageClassLoader imageClassLoader = access.getImageClassLoader();
        ConfigurationParserUtils.parseAndRegisterConfigurationsFromCombinedFile(getConfigurationParser(imageClassLoader), imageClassLoader, "panama foreign");
        access.registerObjectReachabilityHandler(nativeEntryPointsInImageHeap::add, GuestAccess.get().elements.jdk_internal_foreign_abi_NativeEntryPoint);
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        var access = (FeatureImpl.BeforeCompilationAccessImpl) a;
        if (ForeignFunctionsRuntime.areFunctionCallsSupported()) {
            SubstrateBackend b = access.getRuntimeConfiguration().getBackendForNormalMethod();
            if (b instanceof SubstrateBackendWithAssembler<?> bAsm) {
                var code = abiUtils.generateTrampolineTemplate(bAsm);
                foreignFunctionsRuntime.setTrampolineTemplate(code.assembly(), code.isolateOffset(), code.methodHandleOffset(), code.stubOffset());
                GuestForeignFunctions.installTrampoline(code);
            } else {
                throw VMError.shouldNotReachHere("Support for the Foreign Function and Memory API needs a backend with an assembler, it is not available with backend %s", b.getClass());
            }
        }

        /*
         * NativeEntryPoint objects store a relocatable pointer to the downcall stub and the
         * invoker. Therefore, we must explicitly register them as immutable.
         */
        for (var nativeEntryPoint : nativeEntryPointsInImageHeap) {
            access.registerAsImmutable(nativeEntryPoint);
        }
    }

    private ConfigurationParser getConfigurationParser(ImageClassLoader imageClassLoader) {
        /*
         * If foreign function calls are not supported on this platform, we still want to parse the
         * configuration files such that their syntax is validated. In this case,
         * 'AbiUtils.singleton()' would return the 'Unsupported' ABI and calling method
         * 'canonicalLayouts' would cause an exception. However, since the layouts won't be
         * consumed, it doesn't matter much which ones we use and so we just use the hosted ones.
         */
        Map<String, MemoryLayout> canonicalLayouts = ForeignFunctionsRuntime.areFunctionCallsSupported() ? AbiUtils.singleton().canonicalLayouts() : Linker.nativeLinker().canonicalLayouts();
        return new ForeignFunctionsConfigurationParser(imageClassLoader, accessSupport, canonicalLayouts);
    }

    private interface StubFactory<S, T, U extends ResolvedJavaMethod> {
        S createKey(ForeignFunctionsFeature feature, T registeredDescriptor);

        U generateStub(MetaAccessProvider metaAccessProvider, AnalysisUniverse universe, S stubDescriptor);

        boolean registerStub(ForeignFunctionsRuntime runtime, S stubDescriptor, MethodPointer stubPointer);

        boolean stubExists(ForeignFunctionsRuntime runtime, S key);

        boolean registerAsEntryPoint();
    }

    private record DowncallStubFactory() implements StubFactory<NativeEntryPointInfo, NativeEntryPointInfo, DowncallStub> {
        private static final DowncallStubFactory INSTANCE = new DowncallStubFactory();

        @Override
        public NativeEntryPointInfo createKey(ForeignFunctionsFeature feature, NativeEntryPointInfo nativeEntryPointInfo) {
            return nativeEntryPointInfo;
        }

        @Override
        public DowncallStub generateStub(MetaAccessProvider metaAccessProvider, AnalysisUniverse universe, NativeEntryPointInfo stubDescriptor) {
            return new DowncallStub(stubDescriptor, metaAccessProvider);
        }

        @Override
        public boolean registerStub(ForeignFunctionsRuntime runtime, NativeEntryPointInfo stubDescriptor, MethodPointer stubPointer) {
            if (runtime.addDowncallStubPointer(stubDescriptor, stubPointer)) {
                GuestForeignFunctions.registerDowncall(stubDescriptor, stubPointer);
                return true;
            }
            return false;
        }

        @Override
        public boolean stubExists(ForeignFunctionsRuntime runtime, NativeEntryPointInfo key) {
            return runtime.downcallStubExists(key);
        }

        @Override
        public boolean registerAsEntryPoint() {
            return false;
        }
    }

    private record DowncallStubInvokerFactory() implements StubFactory<MethodType, MethodType, DowncallStubInvoker> {
        private static final DowncallStubInvokerFactory INSTANCE = new DowncallStubInvokerFactory();

        @Override
        public MethodType createKey(ForeignFunctionsFeature feature, MethodType methodType) {
            return methodType;
        }

        @Override
        public DowncallStubInvoker generateStub(MetaAccessProvider metaAccessProvider, AnalysisUniverse universe, MethodType methodType) {
            WordTypes wordTypes = universe.getBigbang().getWordTypes();
            return new DowncallStubInvoker(DowncallStub.createSignature(metaAccessProvider, methodType), metaAccessProvider, wordTypes);
        }

        @Override
        public boolean registerStub(ForeignFunctionsRuntime runtime, MethodType methodType, MethodPointer stubPointer) {
            if (runtime.addDowncallStubInvokerPointer(methodType, stubPointer)) {
                GuestForeignFunctions.registerInvoker(methodType, stubPointer);
                return true;
            }
            return false;
        }

        @Override
        public boolean stubExists(ForeignFunctionsRuntime runtime, MethodType methodType) {
            return runtime.downcallStubInvokerExists(methodType);
        }

        @Override
        public boolean registerAsEntryPoint() {
            return false;
        }
    }

    private record DirectUpcall(DirectMethodHandleDesc targetDesc, JavaConstant guestTargetDesc, JavaConstant bindings, FunctionDescriptor nativeFd, JavaConstant guestNativeFd,
                    JavaEntryPointInfo nativeJep, JavaEntryPointInfo targetJep, boolean injectedReceiver) {
        @Override
        public boolean equals(Object o) {
            if (this == o || !(o instanceof DirectUpcall that)) {
                return this == o;
            }
            return Objects.equals(targetDesc, that.targetDesc) && Objects.equals(nativeFd, that.nativeFd) && Objects.equals(nativeJep, that.nativeJep);
        }

        @Override
        public int hashCode() {
            return Objects.hash(targetDesc, nativeFd, nativeJep);
        }
    }

    private record UpcallStubFactory() implements StubFactory<JavaEntryPointInfo, SharedDesc, UpcallStub> {
        private static final UpcallStubFactory INSTANCE = new UpcallStubFactory();

        @Override
        public JavaEntryPointInfo createKey(ForeignFunctionsFeature feature, SharedDesc registeredDescriptor) {
            return feature.abiUtils.makeJavaEntryPoint(registeredDescriptor.fd, registeredDescriptor.options);
        }

        @Override
        public UpcallStub generateStub(MetaAccessProvider metaAccessProvider, AnalysisUniverse universe, JavaEntryPointInfo stubDescriptor) {
            return LowLevelUpcallStub.make(stubDescriptor, universe, metaAccessProvider);
        }

        @Override
        public boolean registerStub(ForeignFunctionsRuntime runtime, JavaEntryPointInfo stubDescriptor, MethodPointer stubPointer) {
            if (runtime.addUpcallStubPointer(stubDescriptor, stubPointer)) {
                GuestForeignFunctions.registerUpcall(stubDescriptor, stubPointer);
                return true;
            }
            return false;
        }

        @Override
        public boolean stubExists(ForeignFunctionsRuntime runtime, JavaEntryPointInfo key) {
            return runtime.upcallStubExists(key);
        }

        @Override
        public boolean registerAsEntryPoint() {
            return true;
        }
    }

    /** Builder-side ABI selection and stub generation. Each build owns its guest binding cache. */
    private static final class DirectUpcallStubFactory implements StubFactory<DirectUpcall, DirectUpcallDesc, UpcallStub> {
        private final ConcurrentMap<SharedDesc, JavaConstant> bindingsMakers = new ConcurrentHashMap<>();

        @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-24+25/src/java.base/share/classes/jdk/internal/foreign/abi/AbstractLinker.java#L117-L135")
        @Override
        public DirectUpcall createKey(ForeignFunctionsFeature feature, DirectUpcallDesc desc) {
            // Match both sides of the link to AbstractLinker.upcallStub's descriptor normalization.
            AbiUtils abiUtils = feature.abiUtils;
            GuestAccess guest = GuestAccess.get();
            JavaConstant guestNativeFd = GuestDirectUpcalls.stripNames(desc.descriptor());
            FunctionDescriptor nativeFd = guest.isFullyIsolated() ? GuestForeignDescriptors.descriptor(guest, guestNativeFd) : guest.asHostObject(FunctionDescriptor.class, guestNativeFd);
            boolean receiver = desc.target().needsReceiver();
            FunctionDescriptor targetFd = receiver ? nativeFd.insertArgumentLayouts(0, ValueLayout.JAVA_LONG) : nativeFd;
            var options = desc.signature().options();
            boolean inMemoryReturn = abiUtils.isInMemoryReturn(targetFd.returnLayout());
            var targetDesc = new SharedDesc(targetFd, options);
            var maker = bindingsMakers.computeIfAbsent(targetDesc, key -> GuestDirectUpcalls.createBindingsMaker(guestNativeFd, desc.guestOptions(), receiver, inMemoryReturn,
                            feature.upcallStubRenamingSubstitutionProcessor, stableUpcallStubName(key)));
            var bindings = GuestDirectUpcalls.bind(desc.target(), maker, inMemoryReturn, abiUtils.dropReturn());
            return new DirectUpcall(desc.target().symbolic(), desc.target().descriptor(), bindings, nativeFd, guestNativeFd,
                            abiUtils.makeJavaEntryPoint(nativeFd, options), abiUtils.makeJavaEntryPoint(targetFd, options), receiver);
        }

        private static String stableUpcallStubName(SharedDesc desc) {
            LinkerOptions options = desc.options();
            String semanticDescriptor = platform() + "|" + desc.fd() + "|variadic=" + options.isVariadicFunction() +
                            (options.isVariadicFunction() ? ":" + options.firstVariadicArgIndex() : "") +
                            "|capturedState=" + options.capturedCallStateMask() +
                            "|critical=" + options.isCritical() +
                            "|heap=" + options.allowsHeapAccess();
            return "Ljdk/internal/foreign/abi/UpcallStub.s" + Digest.digestAsHex(semanticDescriptor) + ";";
        }

        @Override
        public UpcallStub generateStub(MetaAccessProvider metaAccessProvider, AnalysisUniverse universe, DirectUpcall directUpcall) {
            return LowLevelUpcallStub.makeDirect(directUpcall.bindings(), directUpcall.nativeJep(), directUpcall.targetJep(), universe, metaAccessProvider, directUpcall.injectedReceiver());
        }

        @Override
        public boolean registerStub(ForeignFunctionsRuntime runtime, DirectUpcall stubDescriptor, MethodPointer stubPointer) {
            if (runtime.addDirectUpcallStubPointer(stubDescriptor.targetDesc(), stubDescriptor.nativeJep(), stubDescriptor.nativeFd(), stubPointer)) {
                GuestForeignFunctions.registerDirectUpcall(stubDescriptor.guestTargetDesc(), stubDescriptor.nativeJep(), stubDescriptor.guestNativeFd(), stubPointer);
                return true;
            }
            return false;
        }

        @Override
        public boolean stubExists(ForeignFunctionsRuntime runtime, DirectUpcall key) {
            return runtime.directUpcallStubExists(key.targetDesc(), key.nativeJep(), key.nativeFd());
        }

        @Override
        public boolean registerAsEntryPoint() {
            return true;
        }
    }

    /**
     * List of (generated) classes that provide accessor methods for memory segments. Those methods
     * are referenced with {@code java.lang.invoke.SegmentVarHandle}. Unfortunately, the classes
     * containing the methods are not subclasses of {@link java.lang.invoke.VarHandle} and so the
     * automatic registration for reflective access (see
     * {@link com.oracle.svm.hosted.methodhandles.MethodHandleFeature#beforeAnalysis}) does not
     * trigger.
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+13/src/java.base/share/classes/java/lang/invoke/VarHandles.java#L313-L344") //
    private static final List<String> VAR_HANDLE_SEGMENT_ACCESSORS = List.of(
                    "VarHandleSegmentAsBooleans",
                    "VarHandleSegmentAsBytes",
                    "VarHandleSegmentAsShorts",
                    "VarHandleSegmentAsChars",
                    "VarHandleSegmentAsInts",
                    "VarHandleSegmentAsLongs",
                    "VarHandleSegmentAsFloats",
                    "VarHandleSegmentAsDoubles");

    private static void registerVarHandleMethodsForReflection(@SuppressWarnings("unused") JVMCIFeatureAccess.DuringAnalysisAccess access, ResolvedJavaType subtype) {
        ResolvedJavaType original = OriginalClassProvider.getOriginalType(subtype);
        assert JLI_PACKAGE.equals(JVMCIReflectionUtil.getPackageName(original));
        JVMCIRuntimeReflection.register(original.getDeclaredMethods(false));
    }

    private static String platform() {
        return (OS.getCurrent().className + "-" + SubstrateUtil.getArchitectureName()).toLowerCase(Locale.ROOT);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        var access = (FeatureImpl.BeforeAnalysisAccessImpl) a;

        accessSupport.setAnalysisAccess(a);

        GuestAccess guest = GuestAccess.get();
        for (String simpleName : VAR_HANDLE_SEGMENT_ACCESSORS) {
            ResolvedJavaType varHandleSegmentAsXClass = guest.lookupBootClassLoaderType(JLI_PACKAGE + '.' + simpleName);
            access.registerSubtypeReachabilityHandler(ForeignFunctionsFeature::registerVarHandleMethodsForReflection, varHandleSegmentAsXClass);
        }

        /*
         * Allow constant folding of stable field 'MemorySessionImpl.state' to enable cut-offs for
         * implicit/global sessions.
         */
        var sessionState = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(MemorySessionImpl.class), "state");
        access.allowStableFieldFoldingBeforeAnalysis(sessionState);

        /*
         * Specializing an adapter would define a new class at runtime, which is not allowed in
         * SubstrateVM
         */
        for (String linker : List.of("jdk.internal.foreign.abi.DowncallLinker", "jdk.internal.foreign.abi.UpcallLinker")) {
            var useSpecialization = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupBootClassLoaderType(linker), "USE_SPEC");
            access.registerFieldValueTransformer(useSpecialization, (_, _) -> JavaConstant.FALSE);
        }

        JVMCIRuntimeClassInitializationSupport.singleton().initializeAtRunTime(guest.lookupType(RuntimeSystemLookup.class));

        if (ForeignFunctionsRuntime.isLibcSupported()) {
            AnalysisMethod captureCallState = (AnalysisMethod) CAPTURE_CALL_STATE.findMethod(access.getMetaAccess());
            access.registerAsRoot(captureCallState, false, "Runtime support, registered in " + ForeignFunctionsFeature.class);
        }

        /*
         * Even if there is no instance of MemorySessionImpl, we will kill the field location of
         * 'MemorySessionImpl.state' which may trigger registration of the declaring type after the
         * analysis universe was sealed. So, we eagerly register the field as accessed.
         */
        access.registerAsRead(access.getUniverse().lookup(sessionState), "field location is killed after safepoint");
        try {
            initSafeArenaAccessors(access);
        } catch (Throwable t) {
            throw GraalError.shouldNotReachHere(t);
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        accessSupport.seal();
        if (!ForeignFunctionsRuntime.areFunctionCallsSupported() && stubsRegistered) {
            assert getCreatedDowncallStubsCount() == 0;
            assert getCreatedUpcallStubsCount() == 0;
            assert getCreatedDirectUpcallStubsCount() == 0;
            LogUtils.warning("Registered down- and upcall stubs will be ignored because calling foreign functions is currently not supported on platform: %s", platform());
        }
        ProgressReporter.singleton().setForeignFunctionsInfo(getCreatedDowncallStubsCount(), getCreatedUpcallStubsCount());
    }

    /**
     * Remember a set of known methods that frequently appear in scoped memory access methods as
     * callees. Not all of those callees have to be inlined because some of them are SVM specific
     * and are known to never access a (potentially already closed) memory session. Thus, such
     * callees can be excluded during verification.
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+14/src/java.base/share/classes/java/nio/MappedMemoryUtils.java")
    protected void initSafeArenaAccessors(BeforeAnalysisAccessImpl access) throws NoSuchMethodException {
        MetaAccessProvider metaAccess = access.getMetaAccess();

        registerSafeArenaAccessorClass(metaAccess, FactoryMethodHolder.class);
        registerSafeArenaAccessorClass(metaAccess, FactoryThrowMethodHolder.class);
        registerSafeArenaAccessorClass(metaAccess, OutlinedSBMethodHolder.class);
        registerSafeArenaAccessorClass(metaAccess, LogUtils.class);

        /*
         * Some methods that are normally part of the exception handler code for the calls to
         * checkValidStateRaw
         */
        registerSafeArenaAccessorMethod(metaAccess, Supplier.class.getMethod("get"));
        registerSafeArenaAccessorMethod(metaAccess, ScopedAccessError.class.getMethod("newRuntimeException"));
        registerSafeArenaAccessorMethod(metaAccess, Throwable.class.getMethod("getMessage"));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(Throwable.class, "fillInStackTrace", int.class));
        registerSafeArenaAccessorClass(metaAccess, VMError.class);

        /*
         * Our uninterruptible implementations of Unsafe.setMemory0, Unsafe.copyMemory0, and
         * Unsafe.copySwapMemory0 are also safe to be called.
         */
        registerSafeArenaAccessorMethod(metaAccess,
                        ReflectionUtil.lookupMethod(JavaMemoryUtil.class, "copyOnHeap", Object.class, UnsignedWord.class, Object.class, UnsignedWord.class, UnsignedWord.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(JavaMemoryUtil.class, "fill", Pointer.class, UnsignedWord.class, byte.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(JavaMemoryUtil.class, "fillOnHeap", Object.class, long.class, long.class, byte.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(JavaMemoryUtil.class, "copySwapOnHeap", Object.class, long.class, Object.class, long.class, long.class, long.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(JavaMemoryUtil.class, "copySwap", Pointer.class, Pointer.class, UnsignedWord.class, UnsignedWord.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(UnmanagedMemoryUtil.class, "copy", Pointer.class, Pointer.class, UnsignedWord.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(UnmanagedMemoryUtil.class, "copy0", Pointer.class, Pointer.class, UnsignedWord.class));

        /*
         * Calls to the following methods may remain in the @Scoped-annotated methods because they
         * don't actually access the native memory in a way that it could lead to a crash. They do
         * syscalls which can handle unmapped memory gracefully. However, any changes in class
         * 'MappedMemoryUtils' must be carefully considered!
         */
        Class<?> mappedMemoryUtils = Target_java_nio_MappedMemoryUtils.class;
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(mappedMemoryUtils, "force", FileDescriptor.class, long.class, boolean.class, long.class, long.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(mappedMemoryUtils, "isLoaded", long.class, boolean.class, long.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(mappedMemoryUtils, "unload", long.class, boolean.class, long.class));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(SubstrateMappedMemoryUtils.class, "load", long.class, boolean.class, long.class));
        registerSafeArenaAccessorMethod(metaAccess, Thread.class.getMethod("currentThread"));
        registerSafeArenaAccessorMethod(metaAccess, JavaThreads.class.getMethod("getCurrentThreadOrNull"));
        registerSafeArenaAccessorMethod(metaAccess, CarrierThreadAccess.class.getMethod("getCurrentThreadOrNull"));

        /*
         * The actual method checking a valid session state (if not inlined) is also safe as this
         * one would yield the error.
         */
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(MemorySessionImpl.class, "checkValidStateRaw"));

        /*
         * In case of open type world, methods 'ScopedMemoryAccess.(load|store)*MemorySegment*' do
         * virtual calls to 'AbstractMemorySegmentImpl.unsafeGet(Base|Offset)'. Those cannot be
         * inlined (since virtual) but we know that those methods do not access native memory.
         *
         * Keep this list explicit instead of matching overrides by inheritance: the safety argument
         * only applies to the concrete JDK implementations that have been inspected.
         */
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(NativeMemorySegmentImpl.class, "unsafeGetBase"));
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(NativeMemorySegmentImpl.class, "unsafeGetOffset"));
        Class<?> heapMemorySegmentImpl = ReflectionUtil.lookupClass("jdk.internal.foreign.HeapMemorySegmentImpl");
        registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(heapMemorySegmentImpl, "unsafeGetOffset"));
        for (var heapSegmentImpl : List.of(
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfByte",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfChar",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfShort",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfInt",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfLong",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfFloat",
                        "jdk.internal.foreign.HeapMemorySegmentImpl$OfDouble")) {
            Class<?> concreteHeapSegmentImpl = ReflectionUtil.lookupClass(heapSegmentImpl);
            registerSafeArenaAccessorMethod(metaAccess, ReflectionUtil.lookupMethod(concreteHeapSegmentImpl, "unsafeGetBase"));
        }
    }

    protected void registerSafeArenaAccessorClass(MetaAccessProvider metaAccess, Class<?> klass) {
        neverAccessesSharedArena.add(metaAccess.lookupJavaType(klass));
    }

    protected void registerSafeArenaAccessorMethod(MetaAccessProvider metaAccess, Executable method) {
        neverAccessesSharedArenaMethods.add(metaAccess.lookupJavaMethod(method));
    }

    public EconomicSet<ResolvedJavaType> getNeverAccessesSharedArena() {
        return neverAccessesSharedArena;
    }

    public EconomicSet<ResolvedJavaMethod> getNeverAccessesSharedArenaMethods() {
        return neverAccessesSharedArenaMethods;
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(CAPTURE_CALL_STATE);
    }

    @Override
    public void registerGraphBuilderPlugins(Providers providers, Plugins plugins, ParsingReason reason) {
        /*
         * If support for shared arenas is enabled, register a graph builder plugin that replaces
         * invocations '((MemorySessionImpl)session).checkValidStateRaw' with
         * 'SubstrateForeignUtil.checkValidStateRawInRuntimeCompiledCode(session)'
         * in @Scoped-annotated methods that are built for runtime compilation (GR-66841). We use a
         * graph builder plugin such that the invocation can already be replaced during bytecode
         * parsing where the call is still virtual (and thus, an invocation plugin won't trigger).
         */
        if (!SubstrateOptions.isSharedArenaSupportEnabled() || !RuntimeCompilation.isEnabled()) {
            return;
        }

        ResolvedJavaMethod checkValidState = providers.getMetaAccess().lookupJavaMethod(ReflectionUtil.lookupMethod(MemorySessionImpl.class, "checkValidStateRaw"));
        ResolvedJavaMethod checkValidStateRawInRuntimeCompiledCode = providers.getMetaAccess().lookupJavaMethod(
                        ReflectionUtil.lookupMethod(SubstrateForeignUtil.class, "checkValidStateRawInRuntimeCompiledCode", MemorySessionImpl.class));
        plugins.appendNodePlugin(new NodePlugin() {
            @Override
            public boolean handleInvoke(GraphBuilderContext b, ResolvedJavaMethod method, ValueNode[] args) {
                if (!checkValidState.equals(method)) {
                    return false;
                }
                if (MethodVariant.isOriginalMethod(b.getMethod())) { // not for hosted compilation
                    return false;
                }
                if (!GuestAnnotationAccess.isAnnotationPresent(b.getMethod(), SharedArenaSupport.SCOPED_ANNOTATION)) {
                    return false;
                }
                MethodCallTargetNode mt = b.add(new SubstrateMethodCallTargetNode(InvokeKind.Static, checkValidStateRawInRuntimeCompiledCode, args, b.getInvokeReturnStamp(b.getAssumptions())));
                b.handleReplacedInvoke(mt, b.getInvokeReturnType().getJavaKind());
                return true;
            }
        });
    }

    /**
     * Invocation plugin to initialize the ValueLayouts' VarHandle cache (which is annotated
     * with @Stable) early. This should enable intrinsification of the VarHandles.
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25.0.2+4/src/java.base/share/classes/jdk/internal/foreign/layout/ValueLayouts.java#L69-L70")
    private static final class FoldValueLayoutVarHandlePlugin extends RequiredInvocationPlugin {
        FoldValueLayoutVarHandlePlugin() {
            super("varHandle", Receiver.class);
        }

        @Override
        public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
            ValueNode receiverNode = receiver.get(false);
            if (!receiverNode.isJavaConstant() || receiverNode.isNullConstant()) {
                return false;
            }
            JavaConstant layout = toHostedConstant(receiverNode.asJavaConstant());
            if (layout == null) {
                return false;
            }

            // The layout and its stable VarHandle caches belong to the VM being analyzed.
            GuestAccess guest = GuestAccess.get();
            JavaConstant handle = guest.invoke(OriginalMethodProvider.getOriginalMethod(targetMethod), layout);
            VMError.guarantee(!handle.isNull());
            guest.invokeStatic(guest.lookupMethod(guest.lookupType(VarHandleInitialization.class), "eagerlyInitializeVarHandle", VarHandle.class), handle);
            if (b.getMetaAccess() instanceof UniverseMetaAccess metaAccess) {
                handle = metaAccess.getUniverse().lookup(handle);
            }
            b.addPush(JavaKind.Object, ConstantNode.forConstant(handle, b.getMetaAccess(), b.getGraph()));
            return true;
        }
    }

    @Override
    public void registerInvocationPlugins(Providers providers, Plugins plugins, ParsingReason reason) {
        InvocationPlugins.Registration capture = new InvocationPlugins.Registration(plugins.getInvocationPlugins(), CallStateCapture.class);
        capture.register(new RequiredInlineOnlyInvocationPlugin("isWindows") {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                b.addPush(JavaKind.Boolean, ConstantNode.forBoolean(OS.WINDOWS.isCurrent()));
                return true;
            }
        });
        capture.register(new RequiredInlineOnlyInvocationPlugin("getMask", String.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver, ValueNode state) {
                VMError.guarantee(state.isJavaConstant(), "Call state name must be constant");
                String name = b.getSnippetReflection().asObject(String.class, state.asJavaConstant());
                b.addPush(JavaKind.Int, ConstantNode.forInt(CapturableState.maskFromName(name)));
                return true;
            }
        });

        InvocationPlugins.Registration valueLayoutRegistration = new InvocationPlugins.Registration(plugins.getInvocationPlugins(), ValueLayout.class);
        valueLayoutRegistration.register(new FoldValueLayoutVarHandlePlugin());

        Class<?> abstractValueLayout = ReflectionUtil.lookupClass("jdk.internal.foreign.layout.ValueLayouts$AbstractValueLayout");
        InvocationPlugins.Registration abstractValueLayoutRegistration = new InvocationPlugins.Registration(plugins.getInvocationPlugins(), abstractValueLayout);
        abstractValueLayoutRegistration.register(new FoldValueLayoutVarHandlePlugin());
    }

    /* Testing and reporting interface */

    public int getCreatedDowncallStubsCount() {
        assert accessSupport.isSealed();
        return foreignFunctionsRuntime.getDowncallStubsCount();
    }

    public int getCreatedUpcallStubsCount() {
        assert accessSupport.isSealed();
        return foreignFunctionsRuntime.getUpcallStubsCount();
    }

    public int getCreatedDirectUpcallStubsCount() {
        assert accessSupport.isSealed();
        return foreignFunctionsRuntime.getDirectUpcallStubsCount();
    }
}
