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

import java.util.List;
import java.util.Set;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.VMInspectionOptions;
import com.oracle.svm.core.attach.AttachApiFeature;
import com.oracle.svm.core.code.GuestImageCodeInfo;
import com.oracle.svm.core.dcmd.DCmdFeature;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.jcmd.JCmdFeature;
import com.oracle.svm.core.jfr.JfrFeature;
import com.oracle.svm.core.nmt.NmtFeature;
import com.oracle.svm.core.option.GCOptionValue;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.classloading.RuntimeClassLoadingFeature;
import com.oracle.svm.hosted.classloading.SymbolsFeature;
import com.oracle.svm.hosted.codecompression.CodeCompressionFeature;
import com.oracle.svm.hosted.codecompression.CodeCompressionOptions;
import com.oracle.svm.hosted.gc.shenandoah.ShenandoahFeature;
import com.oracle.svm.hosted.image.AbstractImage.NativeImageKind;
import com.oracle.svm.hosted.imagelayer.AccessImageSingletonFeature;
import com.oracle.svm.hosted.imagelayer.CrossLayerConstantRegistryFeature;
import com.oracle.svm.hosted.imagelayer.CrossLayerFieldUpdaterFeature;
import com.oracle.svm.hosted.imagelayer.ImageHeapRelocatableConstantFeature;
import com.oracle.svm.hosted.imagelayer.ImageLayerSectionFeature;
import com.oracle.svm.hosted.imagelayer.InitialLayerFeature;
import com.oracle.svm.hosted.imagelayer.LayerCompilationBehaviorFeature;
import com.oracle.svm.hosted.imagelayer.LayeredCompilationSupportFeature;
import com.oracle.svm.hosted.imagelayer.LayeredDispatchTableFeature;
import com.oracle.svm.hosted.imagelayer.LayeredFieldValueTransformerSupport;
import com.oracle.svm.hosted.imagelayer.LayeredFoldFeature;
import com.oracle.svm.hosted.imagelayer.LayeredImageHooks;
import com.oracle.svm.hosted.jdk.JmxClientFeature;
import com.oracle.svm.hosted.jdk.JmxCommonFeature;
import com.oracle.svm.hosted.jdk.JmxServerFeature;
import com.oracle.svm.hosted.jfr.JfrEventFeature;
import com.oracle.svm.hosted.jni.JNIAccessFeature;
import com.oracle.svm.hosted.jni.JNIFeature;
import com.oracle.svm.hosted.jvmti.JvmtiFeature;
import com.oracle.svm.hosted.pltgot.PLTGOTOptions;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.options.OptionValues;

/**
 * Application configurations supported by the experimental Linux AMD64 native CE builder.
 * Registering a feature constructor makes its lifecycle callbacks reachable in the executable,
 * even when the application will never enable it. Reject these modes before registration.
 */
final class NativeBuilderFeatures {
    private NativeBuilderFeatures() {
    }

    // Captured while registering the runner. A closed-world runner with a Truffle compiler
    // can retain Crema and Ristretto for the application without running either itself.
    private static final boolean RISTRETTO_TARGET = Boolean.getBoolean("svm.builder.ristrettoTarget");

    private static final Set<Class<?>> EXCLUDED = Set.of(
                    AttachApiFeature.class,
                    DCmdFeature.class,
                    JCmdFeature.class,
                    JfrFeature.class,
                    NmtFeature.class,
                    CodeCompressionFeature.class,
                    ShenandoahFeature.class,
                    AccessImageSingletonFeature.class,
                    CrossLayerConstantRegistryFeature.class,
                    CrossLayerFieldUpdaterFeature.class,
                    ImageHeapRelocatableConstantFeature.class,
                    ImageLayerSectionFeature.class,
                    InitialLayerFeature.class,
                    LayerCompilationBehaviorFeature.class,
                    LayeredCompilationSupportFeature.class,
                    LayeredDispatchTableFeature.class,
                    LayeredFieldValueTransformerSupport.class,
                    LayeredFoldFeature.class,
                    LayeredImageHooks.class,
                    JmxClientFeature.class,
                    JmxCommonFeature.class,
                    JmxServerFeature.class,
                    JfrEventFeature.class,
                    JvmtiFeature.class);

    static final String RISTRETTO_FEATURE = "com.oracle.svm.interpreter.ristretto.RistrettoFeature";

    // Optional projects and package-private services are identified by their full binary names.
    private static final Set<String> EXCLUDED_SERVICES = Set.of(
                    "com.oracle.svm.core.debug.gdb.GdbSubstrateDebugInfoFeature",
                    "com.oracle.svm.core.g1.hosted.G1Feature",
                    "com.oracle.svm.core.genscavenge.JfrGCEventFeature",
                    "com.oracle.svm.core.jfr.sampler.JfrNoExecutionSamplerFeature",
                    "com.oracle.svm.core.jfr.sampler.JfrRecurringCallbackExecutionSamplerFeature",
                    "com.oracle.svm.core.posix.attach.PosixAttachApiFeature",
                    "com.oracle.svm.core.posix.debug.PosixPerfSubstrateDebugInfoFeature",
                    "com.oracle.svm.core.posix.linux.LinuxPLTGOTFeature",
                    "com.oracle.svm.graal.pltgot.amd64.PLTGOTAMD64Lowerings",
                    "com.oracle.svm.hosted.image.NativeImageDebugInfoFeature",
                    "com.oracle.svm.hosted.imagelayer.LayeredStaticFieldSupportAppLayerFeature",
                    "com.oracle.svm.hosted.imagelayer.LayeredStaticFieldSupportBaseLayerFeature",
                    "com.oracle.svm.interpreter.hosted.DebuggerFeature",
                    "com.oracle.svm.jdwp.resident.CopyNativeJDWPLibraryFeature",
                    "com.oracle.svm.jdwp.resident.ResidentJDWPFeature");

    // Required features are instantiated transitively, without automatic registration.
    static void registerDependencies() {
        if (RISTRETTO_TARGET || RuntimeClassLoading.isSupported()) {
            // These dependencies are requested by CremaFeature and InterpreterFeature, which
            // live in projects above the hosted builder in the dependency graph.
            RuntimeReflection.registerForReflectiveInstantiation(ReflectionUtil.lookupClass("com.oracle.svm.interpreter.hosted.InterpreterFeature"));
            RuntimeReflection.registerForReflectiveInstantiation(ReflectionUtil.lookupClass("com.oracle.svm.interpreter.debug.DebuggerEventsFeature"));
            RuntimeReflection.registerForReflectiveInstantiation(BytecodeHandlerFeature.class);
        }
        RuntimeReflection.registerForReflectiveInstantiation(SymbolsFeature.class);
        RuntimeReflection.registerForReflectiveInstantiation(JNIAccessFeature.class);
        for (var dependency : new JNIFeature().getRequiredFeatures()) {
            RuntimeReflection.registerForReflectiveInstantiation(dependency);
        }
    }

    static boolean supports(Class<?> candidate) {
        if (candidate.getName().equals(RISTRETTO_FEATURE)) {
            return RISTRETTO_TARGET || SubstrateOptions.useRistretto();
        }
        if (candidate == RuntimeClassLoadingFeature.class || candidate.getName().equals("com.oracle.svm.interpreter.hosted.CremaFeature")) {
            return RISTRETTO_TARGET || RuntimeClassLoading.isSupported();
        }
        if (candidate == OpenTypeWorldFeature.class) {
            return !SubstrateOptions.useClosedTypeWorldHubLayout();
        }
        return !EXCLUDED.contains(candidate) && !EXCLUDED_SERVICES.contains(candidate.getName());
    }

    static boolean supportsPluginFactory(Class<?> factory) {
        // Only Serial GC is supported. Retaining another collector's fold plugins would also
        // install its thread locals into the runner and violate the layout of the active heap.
        String name = factory.getName();
        return !name.startsWith("com.oracle.svm.core.gc.shenandoah.") && !name.startsWith("com.oracle.svm.core.g1.") &&
                        (!name.startsWith("com.oracle.svm.interpreter.") || RISTRETTO_TARGET || RuntimeClassLoading.isSupported()) &&
                        (!name.startsWith("com.oracle.svm.interpreter.ristretto.") || RISTRETTO_TARGET || SubstrateOptions.useRistretto());
    }

    static void validate(Platform platform, NativeImageKind kind, boolean layered, OptionValues options) {
        // Read the application options directly. @Fold helpers describe the bootstrap image.
        UserError.guarantee(GuestAccess.get().isFullyIsolated() && platform instanceof Platform.LINUX_AMD64 && !layered &&
                        (kind == NativeImageKind.EXECUTABLE || kind == NativeImageKind.STATIC_LIBRARY || kind == NativeImageKind.SHARED_LIBRARY),
                        "The native CE builder requires an isolated guest and a single Linux AMD64 executable or library");
        UserError.guarantee(SubstrateOptions.SupportedGCs.getValue(options).values().equals(List.of(GCOptionValue.Serial.getValue())),
                        "The native CE builder requires --gc=serial");
        UserError.guarantee(SubstrateOptions.CompilerBackend.getValue(options).equals("lir") && !CodeCompressionOptions.ConcealedOptions.EnableCodeCompression.getValue(options),
                        "The native CE builder requires the LIR backend without code compression");
        UserError.guarantee(SubstrateOptions.ConcealedOptions.RelativeCodePointers.getValue(options) == SubstrateOptions.useRelativeCodePointers(),
                        "The application and native CE builder must use the same RelativeCodePointers setting");
        // Shared type-check snippets directly access hub fields. The type world can differ,
        // but only one physical set of fields is present in the generator.
        UserError.guarantee(SubstrateOptions.ClosedTypeWorld.getValue(options) == (!RISTRETTO_TARGET && SubstrateOptions.useClosedTypeWorld()) &&
                        SubstrateOptions.ClosedTypeWorldHubLayout.getValue(options) == SubstrateOptions.useClosedTypeWorldHubLayout(),
                        "Unsupported application type world or hub layout for this native builder");
        boolean runtimeClassLoading = RuntimeClassLoading.Options.RuntimeClassLoading.getValue(options);
        UserError.guarantee(runtimeClassLoading == (RISTRETTO_TARGET || RuntimeClassLoading.isSupported()) && SubstrateOptions.EnableJVMCIGuest.getValue(options) == runtimeClassLoading,
                        "Unsupported application RuntimeClassLoading setting or guest JVMCI configuration");
        UserError.guarantee(SubstrateOptions.ConcealedOptions.GraalJITCompileAtRuntime.getValue(options) == (RISTRETTO_TARGET || SubstrateOptions.useRistretto()),
                        "Unsupported application GraalJITCompileAtRuntime setting for this native builder");
        UserError.guarantee(GuestImageCodeInfo.matchesEncoding(options), "Unsupported application code metadata encoding");
        UserError.guarantee(ClassRegistries.respectClassLoader() == ClassRegistries.Options.ClassForNameRespectsClassLoader.getValue(options),
                        "The application must use the native builder's ClassForNameRespectsClassLoader setting for class and resource lookups");
        UserError.guarantee(!PLTGOTOptions.EnablePLTGOT.getValue(options) && !SubstrateOptions.JVMTI.getValue(options),
                        "The native CE builder does not support PLT/GOT, interpreter debugging, JDWP or JVMTI in applications");
        UserError.guarantee(SubstrateOptions.GenerateDebugInfo.getValue(options) == 0 && !SubstrateOptions.RuntimeDebugInfo.getValue(options),
                        "The native CE builder does not support debug information");
        UserError.guarantee(VMInspectionOptions.EnableMonitoringFeatures.getValue(options).values().isEmpty(),
                        "The native CE builder does not support --enable-monitoring");
    }
}
