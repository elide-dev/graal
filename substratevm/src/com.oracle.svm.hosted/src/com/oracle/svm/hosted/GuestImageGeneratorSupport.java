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
package com.oracle.svm.hosted;

import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.impl.APIDeprecationSupport;
import org.graalvm.nativeimage.impl.AnnotationExtractor;
import org.graalvm.nativeimage.impl.CTypeConversionSupport;
import org.graalvm.nativeimage.impl.ClassLoadingSupport;
import org.graalvm.nativeimage.impl.ImageSingletonsSupport;
import org.graalvm.nativeimage.impl.ObjectHandlesSupport;
import org.graalvm.nativeimage.impl.ProcessPropertiesSupport;
import org.graalvm.nativeimage.impl.RuntimeClassInitializationSupport;
import org.graalvm.nativeimage.impl.RuntimeSystemPropertiesSupport;
import org.graalvm.nativeimage.impl.SizeOfSupport;
import org.graalvm.nativeimage.impl.UnsafeMemorySupport;
import org.graalvm.word.PointerBase;

import com.oracle.svm.core.AssertionsSupport;
import com.oracle.svm.core.CGlobalDataPointerSingleton;
import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.GuestLibCSupport;
import com.oracle.svm.core.IsolateListenerSupport;
import com.oracle.svm.core.RegisterDumper;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateSegfaultHandler;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.c.locale.LocaleSupport;
import com.oracle.svm.core.code.RuntimeMetadataEncoding;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.container.Container;
import com.oracle.svm.core.container.OperatingSystem;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.NativeLibrarySupport;
import com.oracle.svm.core.jdk.OracleJDK;
import com.oracle.svm.core.jdk.SignalHandlerSupport;
import com.oracle.svm.core.jdk.SystemPropertiesSupport;
import com.oracle.svm.core.jfr.HasJfrSupport;
import com.oracle.svm.core.jfr.JfrExecutionSamplerSupported;
import com.oracle.svm.core.layeredimagesingleton.LoadedLayeredImageSingletonInfo;
import com.oracle.svm.core.os.VirtualMemoryProvider;
import com.oracle.svm.core.thread.JavaThreads;
import com.oracle.svm.core.thread.Parker;
import com.oracle.svm.core.thread.PlatformThreads;
import com.oracle.svm.core.thread.Safepoint;
import com.oracle.svm.core.thread.ThreadListenerSupport;
import com.oracle.svm.core.thread.VMOperationControl;
import com.oracle.svm.core.thread.VMOperationListenerSupport;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.ArgsSupport;
import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.guest.staging.IsolateArgumentParser;
import com.oracle.svm.guest.staging.JavaMainSupport;
import com.oracle.svm.guest.staging.JavaMainWrapper;
import com.oracle.svm.guest.staging.config.SubstrateGuestTarget;
import com.oracle.svm.guest.staging.core.aarch64.AArch64LibCHelper;
import com.oracle.svm.guest.staging.core.amd64.AMD64LibCHelper;
import com.oracle.svm.guest.staging.core.c.ProjectHeaderResolver;
import com.oracle.svm.guest.staging.core.code.CodeInfoImpl;
import com.oracle.svm.guest.staging.core.code.RuntimeCodeInstallerPlatformHelper;
import com.oracle.svm.guest.staging.core.genscavenge.TlabDescriptor;
import com.oracle.svm.guest.staging.core.graal.snippets.CEntryPointRuntimeCalls;
import com.oracle.svm.guest.staging.core.headers.LibCSupport;
import com.oracle.svm.guest.staging.core.headers.LibMSupport;
import com.oracle.svm.guest.staging.core.headers.WindowsAPIsSupport;
import com.oracle.svm.guest.staging.core.heap.GCCauseSupport;
import com.oracle.svm.guest.staging.core.hub.ClassLoadingConfiguration;
import com.oracle.svm.guest.staging.core.locks.PlatformLockingSupport;
import com.oracle.svm.guest.staging.core.locks.VMLockSupport;
import com.oracle.svm.guest.staging.core.log.StdErrWriter;
import com.oracle.svm.guest.staging.core.riscv64.RISCV64LibCHelper;
import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.guest.staging.core.thread.ThreadCpuTimeSupport;
import com.oracle.svm.guest.staging.core.thread.VMOperationExecution;
import com.oracle.svm.guest.staging.core.util.PlatformTimeUtils;
import com.oracle.svm.guest.staging.meta.MethodRefAccess;
import com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder;
import com.oracle.svm.hosted.c.SizeOfSupportImpl;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.shared.ImageLayerBuildingSupportProvider;
import com.oracle.svm.shared.c.libc.BionicLibC;
import com.oracle.svm.shared.c.libc.CosmoLibC;
import com.oracle.svm.shared.c.libc.GLibC;
import com.oracle.svm.shared.c.libc.LibCBase;
import com.oracle.svm.shared.c.libc.MuslLibC;
import com.oracle.svm.shared.c.libc.NoLibC;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.config.ObjectLayout.IdentityHashMode;
import com.oracle.svm.shared.singletons.LayeredImageSingletonSupport;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Creates and registers guest-context state needed while setting up an image build.
 */
final class GuestImageGeneratorSupport {
    private static final String LINUX_LIBC_SUPPORT_CLASS_NAME = "com.oracle.svm.guest.staging.core.posix.linux.LinuxLibCSupport";
    private static final String BIONIC_LIBC_SUPPORT_CLASS_NAME = "com.oracle.svm.guest.staging.core.posix.linux.BionicLibCSupport";
    private static final String DARWIN_LIBC_SUPPORT_CLASS_NAME = "com.oracle.svm.guest.staging.core.posix.darwin.DarwinLibCSupport";
    private static final String WINDOWS_LIBC_SUPPORT_CLASS_NAME = "com.oracle.svm.guest.staging.core.windows.WindowsLibCSupport";
    private static final String WINDOWS_ARGS_SUPPORT_CLASS_NAME = "com.oracle.svm.core.windows.WindowsJavaMainWrapperArgsSupport";

    /** Prevents instantiation. */
    private GuestImageGeneratorSupport() {
    }

    /// Installs the target libc identity and service in the guest singleton registry.
    ///
    /// [HostedLibCFeature.afterRegistration][com.oracle.svm.hosted.c.libc.HostedLibCFeature#afterRegistration]
    /// selects and registers the authoritative builder identity under [LibCBase]. If no
    /// platform-specific selection is made,
    /// [NativeImageGenerator.setDefaultLibCIfMissing][NativeImageGenerator#setDefaultLibCIfMissing]
    /// registers [NoLibC] instead.
    ///
    /// With non-isolated VMAccess, the builder and guest share the singleton registry, so the
    /// builder registration already provides the identity and a second
    /// [ImageSingletons.add][ImageSingletons#add] under
    /// [LibCBase] would violate the unique-key contract. Fully isolated VMAccess has a separate
    /// guest registry, where an equivalent guest-owned identity must be constructed and registered.
    ///
    /// @param selectedLibC the authoritative builder-selected libc identity
    static void installLibC(LibCBase selectedLibC) {
        if (GuestAccess.get().isFullyIsolated()) {
            installLibCIdentity(selectedLibC);
        }
        GuestLibCSupport.install(installLibCSupport(selectedLibC));
    }

    /**
     * Runtime services with guest bytecodes and a self-contained no-argument constructor. Only
     * these registrations may be repeated without transferring state from the builder.
     */
    private static final Set<Class<?>> GUEST_SERVICES = Set.of(
                    CEntryPointRuntimeCalls.Support.class,
                    CGlobalDataPointerSingleton.class,
                    CTypeConversionSupport.class,
                    ClassLoadingSupport.class,
                    Container.class,
                    FrameAccess.class,
                    IsolateListenerSupport.class,
                    JavaMainWrapper.Startup.class,
                    JavaThreads.JavaThreadNumberSingleton.class,
                    LocaleSupport.class,
                    NativeLibrarySupport.class,
                    ObjectHandlesSupport.class,
                    OperatingSystem.class,
                    Parker.ParkerFactory.class,
                    PlatformThreads.class,
                    ProcessPropertiesSupport.class,
                    RegisterDumper.class,
                    RuntimeCodeInstallerPlatformHelper.class,
                    RuntimeMetadataDecoder.MetadataAccessor.class,
                    RuntimeMetadataDecoder.class,
                    RuntimeMetadataEncoding.class,
                    Safepoint.class,
                    SignalHandlerSupport.class,
                    SubstrateSegfaultHandler.class,
                    ThreadListenerSupport.class,
                    UnsafeMemorySupport.class,
                    VMOperationListenerSupport.class,
                    VMThreads.ThreadLookup.class,
                    VMThreads.class,
                    VirtualMemoryProvider.class);

    static boolean installAutomaticallyInGuest(Class<?> key) {
        return GUEST_SERVICES.contains(key);
    }

    /** The staging bridge needs configuration from the builder, including formatted messages. */
    static void installRuntimeBridges() {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            GuestStagingDependencyBridge bridge = ImageSingletons.lookup(GuestStagingDependencyBridge.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(bridge.getClass()), guest.elements.java_lang_String, guest.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(GuestStagingDependencyBridge.class, guest.invoke(constructor, null, guest.asGuestString(bridge.impreciseStackTraceMessage()),
                            JavaConstant.forBoolean(bridge.strictRuntimeJavaOptions())));
        }
    }

    /** Install the state shared by monitor entry and the VM operation controller in each image. */
    static void installVMOperationExecution() {
        ImageSingletons.add(VMOperationExecution.class, new VMOperationExecution());
        if (GuestAccess.get().isFullyIsolated()) {
            var guest = GuestAccess.get();
            GuestImageSingletonSupport.add(VMOperationExecution.class, JVMCIReflectionUtil.newInstance(guest.lookupType(VMOperationExecution.class)));
            var controller = guest.lookupType(VMOperationControl.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), controller, int.class, boolean.class);
            GuestImageSingletonSupport.add(controller, guest.invoke(constructor, null, JavaConstant.forInt(SubstrateOptions.DiagnosticBufferSize.getValue()),
                            JavaConstant.forBoolean(VMOperationControl.useDedicatedVMOperationThread())));
        }
    }

    /** The warning flag is shared, but each VM attributes calls to its own feature callbacks. */
    static void installAPIDeprecationSupport(boolean enabled) {
        ImageSingletons.add(APIDeprecationSupport.class, new APIDeprecationSupport(enabled));
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            ResolvedJavaType type = access.lookupType(APIDeprecationSupport.class);
            ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forBoolean(enabled)));
        }
    }

    /** Install the effective class loading options before evaluating substitution predicates. */
    static void installClassLoadingConfiguration() {
        boolean respectClassLoader = ClassRegistries.respectClassLoader();
        boolean runtimeClassLoading = RuntimeClassLoading.isSupported();
        ImageSingletons.add(ClassLoadingConfiguration.class, new ClassLoadingConfiguration(respectClassLoader, runtimeClassLoading));
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            ResolvedJavaType type = access.lookupType(ClassLoadingConfiguration.class);
            ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean, access.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forBoolean(respectClassLoader), JavaConstant.forBoolean(runtimeClassLoading)));

            // The builder and guest must start with the same directives but own independent runtime maps.
            ResolvedJavaType assertions = access.lookupType(AssertionsSupport.class);
            ResolvedJavaMethod constructor = JVMCIReflectionUtil.getDeclaredConstructor(assertions, access.elements.java_lang_String.getArrayClass(), access.elements.primitiveBoolean);
            String[] directives = AssertionsSupport.Options.RuntimeAssertions.getValue().values().toArray(String[]::new);
            GuestImageSingletonSupport.add(assertions, access.invoke(constructor, null, access.asGuestStringArray(directives),
                            JavaConstant.forBoolean(AssertionsSupport.Options.RuntimeSystemAssertions.getValue())));
        }
    }

    /** Use the same code pointer representation for runtime access and image heap encoding. */
    static void installMethodRefConfiguration() {
        boolean relativeCodePointers = SubstrateOptions.useRelativeCodePointers();
        ImageSingletons.add(MethodRefAccess.Configuration.class, new MethodRefAccess.Configuration(relativeCodePointers));
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            ResolvedJavaType type = access.lookupType(MethodRefAccess.Configuration.class);
            ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forBoolean(relativeCodePointers)));
        }
    }

    /** Capture the libm requirement once all JFR and sampler {@code afterRegistration} callbacks have run. */
    static void installPosixLibMConfiguration() {
        if (Platform.includedIn(Platform.LINUX.class) || Platform.includedIn(Platform.DARWIN.class)) {
            boolean required = HasJfrSupport.get() || JfrExecutionSamplerSupported.isSupported();
            ImageSingletons.add(LibMSupport.PosixConfiguration.class, new LibMSupport.PosixConfiguration(required));
            GuestAccess access = GuestAccess.get();
            if (access.isFullyIsolated()) {
                ResolvedJavaType type = access.lookupType(LibMSupport.PosixConfiguration.class);
                ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean);
                GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forBoolean(required)));
            }
        }
    }

    /**
     * Installs the guest-owned target libc identity derived from the authoritative builder
     * selection. The selected implementation is constructed in the guest context rather than
     * transferring the builder singleton. The singleton is used only while folding guest queries
     * during image building; the folded constants are what remain in runtime code.
     *
     * @param selectedLibC the authoritative builder-selected libc identity
     */
    private static void installLibCIdentity(LibCBase selectedLibC) {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType implementationType = access.lookupType(getLibCIdentityClass(selectedLibC));
        JavaConstant guestLibC = JVMCIReflectionUtil.newInstance(implementationType);
        GuestImageSingletonSupport.add(LibCBase.class, guestLibC);
    }

    /**
     * Install the native target's runtime services in the guest registry. Other targets retain
     * their own registrations (for example, Web Image's stack bounds implementation).
     */
    static void installPlatformRuntimeSupport() {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            GuestImageSingletonSupport.add(VMLockSupport.class, JVMCIReflectionUtil.newInstance(GuestAccess.get().lookupType(VMLockSupport.class)));
        }
        if (Platform.includedIn(Platform.LINUX.class) || Platform.includedIn(Platform.DARWIN.class)) {
            boolean cosmo = CosmoLibC.NAME.equals(SubstrateOptions.UseLibC.getValue());
            if (cosmo) {
                installPlatformSingleton(PlatformLockingSupport.class, "com.oracle.svm.core.posix.cosmo.CosmoLockingSupport");
                installPlatformSingleton(StackOverflowCheck.PlatformSupport.class, "com.oracle.svm.core.posix.cosmo.CosmoStackOverflowSupport");
                installPlatformSingleton(ThreadCpuTimeSupport.class, "com.oracle.svm.core.posix.cosmo.CosmoThreadCpuTimeSupport");
            } else if (Platform.includedIn(Platform.LINUX.class)) {
                installPlatformSingleton(PlatformLockingSupport.class, "com.oracle.svm.guest.staging.core.posix.linux.LinuxLockingSupport");
                installPlatformSingleton(StackOverflowCheck.PlatformSupport.class, "com.oracle.svm.guest.staging.core.posix.linux.LinuxStackOverflowSupport");
                installPlatformSingleton(ThreadCpuTimeSupport.class, "com.oracle.svm.guest.staging.core.posix.linux.LinuxThreadCpuTimeSupport", type -> {
                    GuestAccess access = GuestAccess.get();
                    ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean);
                    return access.invoke(ctor, null, JavaConstant.forBoolean(!SubstrateOptions.GraalOS.getValue()));
                });
            } else {
                installPlatformSingleton(PlatformLockingSupport.class, "com.oracle.svm.guest.staging.core.posix.darwin.DarwinLockingSupport");
                installPlatformSingleton(StackOverflowCheck.PlatformSupport.class, "com.oracle.svm.guest.staging.core.posix.darwin.DarwinStackOverflowSupport");
                installPlatformSingleton(ThreadCpuTimeSupport.class, "com.oracle.svm.guest.staging.core.posix.darwin.DarwinThreadCpuTimeSupport");
            }
            installPlatformSingleton(StdErrWriter.class, "com.oracle.svm.guest.staging.core.posix.PosixStdErrWriter");
            installPlatformSingleton(LibMSupport.class, "com.oracle.svm.guest.staging.core.posix.PosixLibMSupport");
            installPlatformSingleton(PlatformTimeUtils.class, cosmo ? "com.oracle.svm.core.posix.cosmo.CosmoPlatformTimeUtils" : "com.oracle.svm.guest.staging.core.posix.PosixPlatformTimeUtils");
        } else if (Platform.includedIn(Platform.WINDOWS.class)) {
            installPlatformSingleton(PlatformLockingSupport.class, "com.oracle.svm.guest.staging.core.windows.WindowsLockingSupport");
            installPlatformSingleton(StackOverflowCheck.PlatformSupport.class, "com.oracle.svm.guest.staging.core.windows.WindowsStackOverflowSupport");
            installPlatformSingleton(ThreadCpuTimeSupport.class, "com.oracle.svm.guest.staging.core.windows.WindowsThreadCpuTimeSupport");
            installPlatformSingleton(WindowsAPIsSupport.class, "com.oracle.svm.guest.staging.core.windows.WindowsAPIsSupport");
            installPlatformSingleton(StdErrWriter.class, "com.oracle.svm.guest.staging.core.windows.WindowsStdErrWriter");
            installPlatformSingleton(LibMSupport.class, "com.oracle.svm.guest.staging.core.windows.WindowsLibMSupport");
            installPlatformSingleton(PlatformTimeUtils.class, "com.oracle.svm.guest.staging.core.windows.WindowsPlatformTimeUtils");
        }
    }

    /** Constructs a platform service with its guest no-argument constructor. */
    private static void installPlatformSingleton(Class<?> key, String implementationClassName) {
        installPlatformSingleton(key, implementationClassName, JVMCIReflectionUtil::newInstance);
    }

    /** As in automatic singleton registration, do not replace a key handled by layer loading. */
    private static void installPlatformSingleton(Class<?> key, String implementationClassName, Function<ResolvedJavaType, JavaConstant> create) {
        if (!ImageSingletons.lookup(LoadedLayeredImageSingletonInfo.class).handledDuringLoading(key)) {
            GuestAccess access = GuestAccess.get();
            ResolvedJavaType implementation = access.lookupType(implementationClassName);
            VMError.guarantee(implementation != null, "Missing guest platform service %s", implementationClassName);
            GuestImageSingletonSupport.add(access.lookupType(key), create.apply(implementation));
        }
    }

    /** Returns the shared identity class corresponding to the builder-selected libc. */
    private static Class<? extends LibCBase> getLibCIdentityClass(LibCBase selectedLibC) {
        if (selectedLibC instanceof GLibC) {
            return GLibC.class;
        } else if (selectedLibC instanceof MuslLibC) {
            return MuslLibC.class;
        } else if (selectedLibC instanceof BionicLibC) {
            return BionicLibC.class;
        } else if (selectedLibC instanceof CosmoLibC) {
            return CosmoLibC.class;
        } else if (selectedLibC instanceof NoLibC) {
            return NoLibC.class;
        }
        throw VMError.shouldNotReachHere("Unknown target libc implementation: " + selectedLibC.getClass().getName());
    }

    /**
     * Installs the target libc service in the guest singleton registry and returns its immutable
     * availability for builder-side use.
     * <p>
     * The selected implementation is constructed in the guest context only for the first image
     * build. Extension layers retain the initial service through the initial-layer {@code GuestFold}
     * result and do not construct a replacement guest object.
     *
     * @param selectedLibC the authoritative builder-selected libc identity
     * @return whether target-specific libc runtime support is available in the guest
     */
    private static boolean installLibCSupport(LibCBase selectedLibC) {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType implementationType = getLibCSupportImplementationType(access, selectedLibC);
        boolean supported = implementationType != null;
        if (ImageLayerBuildingSupport.firstImageBuild() && supported) {
            JavaConstant libCSupport;
            try {
                libCSupport = JVMCIReflectionUtil.newInstance(implementationType);
            } catch (InvocationException ex) {
                throw VMError.shouldNotReachHere("Error creating libc support in the guest context", ex);
            }
            GuestImageSingletonSupport.add(LibCSupport.class, libCSupport);
        }
        return supported;
    }

    /** Returns the guest type that implements libc support, or {@code null} on unsupported platforms. */
    private static ResolvedJavaType getLibCSupportImplementationType(GuestAccess access, LibCBase selectedLibC) {
        String implementationClassName;
        if (Platform.includedIn(Platform.LINUX.class)) {
            if (selectedLibC instanceof BionicLibC) {
                implementationClassName = BIONIC_LIBC_SUPPORT_CLASS_NAME;
            } else if (selectedLibC instanceof GLibC || selectedLibC instanceof MuslLibC || selectedLibC instanceof CosmoLibC) {
                implementationClassName = LINUX_LIBC_SUPPORT_CLASS_NAME;
            } else {
                throw VMError.shouldNotReachHere("No libc selected for a Linux target");
            }
        } else if (Platform.includedIn(Platform.DARWIN.class)) {
            implementationClassName = DARWIN_LIBC_SUPPORT_CLASS_NAME;
        } else if (Platform.includedIn(Platform.WINDOWS.class)) {
            implementationClassName = WINDOWS_LIBC_SUPPORT_CLASS_NAME;
        } else {
            return null;
        }

        ResolvedJavaType implementationType = access.lookupType(implementationClassName);
        VMError.guarantee(implementationType != null, "Could not resolve guest libc support implementation %s for target platform %s", implementationClassName,
                        ImageSingletons.lookup(Platform.class).getClass().getName());
        return implementationType;
    }

    /** Keep run-time lookups and lazy suppliers in the image VM, with values selected by the builder. */
    static void installSystemProperties() {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated() && !GuestImageSingletonSupport.contains(SystemPropertiesSupport.class)) {
            /*
             * Look up the properties registered during setup for this image. The run-time singleton
             * accessor folds to the compiled generator's own properties, including values it has
             * already computed for lazy keys such as user.dir.
             */
            SystemPropertiesSupport selected = ImageSingletons.lookup(SystemPropertiesSupport.class);
            JavaConstant runtime = JVMCIReflectionUtil.newInstance(guest.lookupType(selected.getClass()));
            GuestImageSingletonSupport.add(SystemPropertiesSupport.class, runtime);
            GuestImageSingletonSupport.add(RuntimeSystemPropertiesSupport.class, runtime);
            var initialize = guest.lookupMethod(guest.lookupType(SystemPropertiesSupport.class), "initializeProperty", String.class, String.class);
            selected.mirrorInitialProperties((key, value) -> guest.invoke(initialize, runtime, guest.asGuestString(key), guest.asGuestString(value)));
        }
    }

    /**
     * Installs the guest-staging argument support singleton after the image singleton registries
     * have been installed.
     * <p>
     * {@link ArgsSupport} is used by runtime code in guest staging, so fully isolated builds need
     * the singleton instance in the guest registry. The implementation object is therefore created
     * in the guest context and registered through {@link GuestImageSingletonSupport}. The singleton
     * keeps the {@code InitialLayerOnly} layer contract by following the same loaded-key check as
     * automatic singleton registration: if layer loading already handled the key, setup does not
     * create or register a replacement object. GR-76716 tracks direct guest-staging support for
     * automatic singleton registration, which would let this become an ordinary guest-staging
     * registration. GR-76886 tracks moving the Windows-specific implementation into guest staging
     * once the required platform bindings and platform-specific registration selection are
     * guest-staging owned.
     */
    static void installArgsSupport() {
        if (ImageSingletons.lookup(LoadedLayeredImageSingletonInfo.class).handledDuringLoading(ArgsSupport.class)) {
            return;
        }

        GuestAccess access = GuestAccess.get();
        ResolvedJavaType argsSupportType = access.lookupType(ArgsSupport.class);
        ResolvedJavaType implementationType = getArgsSupportImplementationType(access);
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(implementationType);
        JavaConstant argsSupport;
        try {
            argsSupport = access.invoke(ctor, null);
        } catch (InvocationException ex) {
            throw VMError.shouldNotReachHere("Error creating Java argument support in the guest context", ex);
        }
        GuestImageSingletonSupport.add(argsSupportType, argsSupport);
    }

    /**
     * Installs the isolate argument parser in the builder and guest singleton registries.
     * <p>
     * The parser is manually registered because guest-staging does not participate in automatic
     * singleton registration. Layer loading retains ownership when it has already handled the
     * parser's initial-layer singleton contract.
     */
    static void installIsolateArgumentParser() {
        if (ImageSingletons.lookup(LoadedLayeredImageSingletonInfo.class).handledDuringLoading(IsolateArgumentParser.class)) {
            return;
        }

        IsolateArgumentParser parser = new IsolateArgumentParser();
        IsolateArgumentParser.install(parser);

        GuestAccess access = GuestAccess.get();
        ResolvedJavaType parserType = access.lookupType(IsolateArgumentParser.class);
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(parserType);
        JavaConstant guestParser;
        try {
            guestParser = access.invoke(ctor, null);
        } catch (InvocationException ex) {
            throw VMError.shouldNotReachHere("Error creating the isolate argument parser in the guest context", ex);
        }
        ResolvedJavaMethod install = access.lookupMethod(parserType, "install", IsolateArgumentParser.class);
        access.invoke(install, null, guestParser);
    }

    /**
     * Installs the GCCause support singleton in the builder and guest registries. The manual
     * registration can be removed when guest-staging types support automatic singleton
     * registration (GR-76716).
     */
    static void installGCCauseSupport() {
        if (ImageSingletons.lookup(LoadedLayeredImageSingletonInfo.class).handledDuringLoading(GCCauseSupport.class)) {
            return;
        }

        GCCauseSupport support = new GCCauseSupport();
        GCCauseSupport.install(support);

        GuestAccess access = GuestAccess.get();
        ResolvedJavaType supportType = access.lookupType(GCCauseSupport.class);
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(supportType);
        JavaConstant guestSupport;
        try {
            guestSupport = access.invoke(ctor, null);
        } catch (InvocationException ex) {
            throw VMError.shouldNotReachHere("Error creating GCCause support in the guest context", ex);
        }
        ResolvedJavaMethod install = access.lookupMethod(supportType, "install", GCCauseSupport.class);
        access.invoke(install, null, guestSupport);
    }

    /**
     * Returns the guest type that should implement the {@link ArgsSupport} singleton for the target
     * platform.
     */
    private static ResolvedJavaType getArgsSupportImplementationType(GuestAccess access) {
        if (Platform.includedIn(Platform.WINDOWS.class)) {
            return access.lookupType(WINDOWS_ARGS_SUPPORT_CLASS_NAME);
        }
        return access.lookupType(ArgsSupport.class);
    }

    /** Capture the launcher thread choice after libc selection has determined the musl default. */
    static void installJavaMainConfiguration() {
        boolean runMainInNewThread = SubstrateOptions.RunMainInNewThread.getValue();
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType type = access.lookupType(JavaMainWrapper.Configuration.class);
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveBoolean);
        GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forBoolean(runMainInNewThread)));
    }

    /**
     * Installs Java-main state after the image singleton registries have been installed.
     * <p>
     * {@link NativeImageGeneratorRunner} resolves the application Java main method. This method runs
     * in the generator setup phase that has active builder and guest singleton registries. The
     * {@link JavaMainSupport} object is constructed in the guest context because it owns method
     * handles for guest methods, then registered through {@link GuestImageSingletonSupport} so the
     * builder-side code path performs all guest singleton registration consistently.
     *
     * @param javaMainMethod the application Java main method resolved by
     *            {@link NativeImageGeneratorRunner}
     */
    static void installJavaMainSupport(ResolvedJavaType javaMainClass, ResolvedJavaMethod javaMainMethod) {
        GuestAccess access = GuestAccess.get();
        JavaConstant mainClass = access.getProviders().getConstantReflection().asJavaClass(javaMainClass);
        JavaConstant executable = access.asExecutableConstant(javaMainMethod);
        if (mainClass == null || executable == null) {
            throw UserError.abort("Cannot install Java main support because no reflective executable is available for %s.", javaMainMethod.format("%H.%n(%p)"));
        }

        ResolvedJavaType javaMainSupportType = access.lookupType(JavaMainSupport.class);
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(access.getProviders().getMetaAccess(), javaMainSupportType, Class.class, Method.class);
        JavaConstant javaMainSupport;
        try {
            javaMainSupport = access.invoke(ctor, null, mainClass, executable);
        } catch (InvocationException ex) {
            if (ex.getCause() instanceof IllegalArgumentException iae) {
                throw UserError.abort(iae, "%s", iae.getMessage());
            }
            throw VMError.shouldNotReachHere("Error creating Java main support in the guest context", ex);
        }
        GuestImageSingletonSupport.add(javaMainSupportType, javaMainSupport);
    }

    /** Installs the guest singleton registry and its image-layer support proxy. */
    static void installSingletonRegistry(HostedImageLayerBuildingSupport imageLayerSupport) {
        GuestImageSingletonSupport.install();
        /* Runtime-only lookups during guest folding must use this registry, not a builder proxy. */
        GuestAccess access = GuestAccess.get();
        ResolvedJavaMethod getSupport = access.lookupMethod(access.lookupType(ImageSingletonsSupport.class), "get");
        GuestImageSingletonSupport.add(LayeredImageSingletonSupport.class, access.invoke(getSupport, null));
        registerImageLayerBuildingSupport(imageLayerSupport);
    }

    /** Registers the builder's image-layer support as a guest host proxy. */
    private static void registerImageLayerBuildingSupport(HostedImageLayerBuildingSupport imageLayerSupport) {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType key = access.lookupType(ImageLayerBuildingSupportProvider.class);
        JavaConstant hostProxy = access.createHostProxy(imageLayerSupport, key);
        GuestImageSingletonSupport.add(key, hostProxy);
    }

    /** Installs a guest host proxy backed by the builder's class-initialization policy. */
    static void installClassInitializationSupport(ClassInitializationSupport builderSupport) {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType key = access.lookupType(RuntimeClassInitializationSupport.class);
        /*
         * Resolve the deprecated aliases eagerly instead of requiring the host proxy implementation
         * to invoke default methods from a concealed guest interface package.
         */
        ResolvedJavaType stringType = access.elements.java_lang_String;
        Map<ResolvedJavaMethod, String> methodNameMappings = Map.of(
                        JVMCIReflectionUtil.getUniqueDeclaredMethod(key, "rerunInitialization", stringType, stringType), "initializeAtRunTime",
                        JVMCIReflectionUtil.getUniqueDeclaredMethod(key, "rerunInitialization", access.elements.java_lang_Class, stringType), "initializeAtRunTime");
        JavaConstant hostProxy = access.createHostProxy(builderSupport, key, methodNameMappings);
        GuestImageSingletonSupport.add(key, hostProxy);
    }

    /** Keep header lookup on the builder even when the C directives run in the guest. */
    static void installProjectHeaderResolver() {
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            ResolvedJavaType key = access.lookupType(ProjectHeaderResolver.class);
            GuestImageSingletonSupport.add(key, access.createHostProxy(ImageSingletons.lookup(ProjectHeaderResolver.class), key));
        }
    }

    static void installSizeOfSupport(SizeOfSupportImpl builderSupport) {
        ImageSingletons.add(SizeOfSupport.class, builderSupport);
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            /* The proxy maps the guest Class argument to the builder's ResolvedJavaType overload. */
            ResolvedJavaType key = access.lookupType(SizeOfSupport.class);
            GuestImageSingletonSupport.add(key, access.createHostProxy(builderSupport, key));
        }
    }

    /** The builder and guest must resolve the same C and raw layouts through the SizeOfSupport proxy. */
    static boolean verifySizeOfSupport() {
        GuestAccess access = GuestAccess.get();
        if (!access.isFullyIsolated()) {
            return true;
        }
        return verifyLayout(access, CodeInfoImpl.class) &&
                        (!Platform.includedIn(Platform.AMD64.class) || verifyLayout(access, AMD64LibCHelper.CPUFeatures.class)) &&
                        (!Platform.includedIn(Platform.AARCH64.class) || verifyLayout(access, AArch64LibCHelper.CPUFeatures.class)) &&
                        (!Platform.includedIn(Platform.RISCV64.class) || verifyLayout(access, RISCV64LibCHelper.CPUFeatures.class)) &&
                        (!(SubstrateOptions.useSerialGC() || SubstrateOptions.useEpsilonGC()) || verifyLayout(access, TlabDescriptor.class));
    }

    private static boolean verifyLayout(GuestAccess access, Class<? extends PointerBase> type) {
        int size = SizeOf.get(type);
        JavaConstant guestClass = access.getProviders().getConstantReflection().asJavaClass(access.lookupType(type));
        ResolvedJavaMethod getSize = access.lookupMethod(access.lookupType(SizeOf.class), "get", Class.class);
        return size > 0 && size == access.invoke(getSize, null, guestClass).asInt();
    }

    /** Registers the guest-context annotation extractor. */
    static void registerAnnotationExtractor() {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType key = access.lookupType(AnnotationExtractor.class);
        JavaConstant hostProxy = access.createHostProxy(new AnnotationExtractorProxyTarget(), key);
        GuestImageSingletonSupport.add(key, hostProxy);
    }

    /**
     * Makes direct guest calls to {@link Platform#includedIn} use the concrete target selected by
     * the builder. Non-isolated guests already see {@code platform} in the shared registry.
     */
    static void installPlatform(Platform platform) {
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            GuestImageSingletonSupport.add(Platform.class, JVMCIReflectionUtil.newInstance(access.lookupType(platform.getClass())));
            ResolvedJavaType targetJDK = access.lookupType(OracleJDK.Target.class);
            ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(targetJDK, access.elements.primitiveBoolean);
            GuestImageSingletonSupport.add(targetJDK, access.invoke(ctor, null, JavaConstant.forBoolean(new OracleJDK().getAsBoolean())));
        }
    }

    /**
     * C global data suppliers can run in either VM. Both registries need the same word size and
     * byte order even when the supplier runs after image heap layout.
     */
    static void setupTargetDescription(SubstrateTarget target) {
        ByteOrder order = target.arch.getByteOrder();
        ImageSingletons.add(SubstrateGuestTarget.class, new SubstrateGuestTarget(target.wordSize, target.stackAlignment, order));
        GuestAccess access = GuestAccess.get();
        if (access.isFullyIsolated()) {
            ResolvedJavaType type = access.lookupType(SubstrateGuestTarget.class);
            ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(type, access.elements.primitiveInt, access.elements.primitiveInt, access.elements.java_nio_ByteOrder);
            JavaConstant byteOrder = JVMCIReflectionUtil.readStaticField(access.elements.java_nio_ByteOrder, order.toString());
            GuestImageSingletonSupport.add(type, access.invoke(ctor, null, JavaConstant.forInt(target.wordSize), JavaConstant.forInt(target.stackAlignment), byteOrder));
        }
    }

    /**
     * Installs a guest copy of the builder-selected object layout for fully isolated builds.
     * Non-isolated builds already share the builder's singleton registry.
     */
    static void setupObjectLayout() {
        GuestAccess access = GuestAccess.get();
        if (!access.isFullyIsolated()) {
            return;
        }
        ObjectLayout layout = ObjectLayout.singleton();
        ResolvedJavaType guestLayoutType = access.lookupType(ObjectLayout.class);
        ResolvedJavaType guestIdentityHashModeType = access.lookupType(IdentityHashMode.class);
        ResolvedJavaType guestIntType = access.elements.primitiveInt;
        ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(guestLayoutType,
                        guestIntType, guestIntType, guestIntType, guestIntType,
                        guestIntType, guestIntType, guestIntType, guestIntType,
                        guestIdentityHashModeType, guestIntType, guestIntType);
        IdentityHashMode identityHashMode;
        if (layout.isIdentityHashFieldInObjectHeader()) {
            identityHashMode = IdentityHashMode.OBJECT_HEADER;
        } else if (layout.isIdentityHashFieldAtTypeSpecificOffset()) {
            identityHashMode = IdentityHashMode.TYPE_SPECIFIC;
        } else {
            VMError.guarantee(layout.isIdentityHashFieldOptional());
            identityHashMode = IdentityHashMode.OPTIONAL;
        }
        int headerIdentityHashOffset = layout.isIdentityHashFieldOptional()
                        ? -1
                        : layout.getObjectHeaderIdentityHashOffset();
        ResolvedJavaMethod valueOf = JVMCIReflectionUtil.getUniqueDeclaredMethod(
                        access.getProviders().getMetaAccess(), guestIdentityHashModeType,
                        "valueOf", String.class);
        JavaConstant guestLayout;
        try {
            JavaConstant guestIdentityHashMode = access.invoke(valueOf, null,
                            access.asGuestString(identityHashMode.name()));
            guestLayout = access.invoke(ctor, null,
                            JavaConstant.forInt(layout.getReferenceSize()),
                            JavaConstant.forInt(layout.getAlignment()),
                            JavaConstant.forInt(layout.getHubSize()),
                            JavaConstant.forInt(layout.getHubOffset()),
                            JavaConstant.forInt(layout.getFirstFieldOffset()),
                            JavaConstant.forInt(layout.getArrayLengthOffset()),
                            JavaConstant.forInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(layout, JavaKind.Byte)),
                            JavaConstant.forInt(headerIdentityHashOffset),
                            guestIdentityHashMode,
                            JavaConstant.forInt(layout.getIdentityHashCodeNumBits()),
                            JavaConstant.forInt(layout.getIdentityHashCodeShift()));
        } catch (InvocationException ex) {
            throw VMError.shouldNotReachHere("Error creating the object layout in the guest context", ex);
        }
        GuestImageSingletonSupport.add(guestLayoutType, guestLayout);
    }
}
