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
package com.oracle.svm.core.graal.bitcode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.objectfile.ObjectFile;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.code.SubstrateBackendFactory;
import com.oracle.svm.core.graal.code.SubstrateLoweringProviderFactory;
import com.oracle.svm.core.graal.code.SubstrateSuitesCreatorProvider;
import com.oracle.svm.core.graal.code.SubstrateVectorArchitectureFactory;
import com.oracle.svm.core.graal.bitcode.ir.LLVMInProcessCompiler;
import com.oracle.svm.core.graal.llvm.LLVMBatchCompiler;
import com.oracle.svm.core.graal.llvm.LLVMNativeImageCodeCache;
import com.oracle.svm.core.graal.llvm.lowering.LLVMLoadExceptionObjectLowering;
import com.oracle.svm.core.graal.llvm.lowering.SubstrateLLVMLoweringProvider;
import com.oracle.svm.core.graal.llvm.replacements.LLVMGraphBuilderPlugins;
import com.oracle.svm.core.graal.llvm.runtime.LLVMExceptionUnwind;
import com.oracle.svm.core.graal.llvm.util.LLVMOptions;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.snippets.ExceptionUnwind;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.code.CompileQueue;
import com.oracle.svm.hosted.image.LLVMToolchain;
import com.oracle.svm.hosted.image.LLVMToolchain.RunFailureException;
import com.oracle.svm.hosted.image.NativeImageCodeCache;
import com.oracle.svm.hosted.image.NativeImageCodeCacheFactory;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.image.ObjectFileFactory;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ModuleSupport;

import jdk.graal.compiler.core.common.spi.ForeignCallsProvider;
import jdk.graal.compiler.core.common.spi.MetaAccessExtensionProvider;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.nodes.java.LoadExceptionObjectNode;
import jdk.graal.compiler.nodes.spi.PlatformConfigurationProvider;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.schedule.SchedulePhase.FinalSchedulePhase;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.DefaultJavaLoweringProvider;
import jdk.graal.compiler.replacements.TargetGraphBuilderPlugins;
import jdk.graal.compiler.vector.architecture.VectorArchitecture;
import jdk.vm.ci.code.TargetDescription;
import jdk.vm.ci.meta.MetaAccessProvider;

/**
 * Enables the bitcode backend of Native Image ({@code -H:CompilerBackend=bitcode}). Like the LLVM
 * backend, it emits LLVM bitcode from Graal graphs and compiles it with the LLVM toolchain, and it
 * shares the LLVM backend's lowerings, code cache, stack-map reading and exception handling. It
 * authors the bitcode in-process through elide-toolchain's libLLVM-C (see {@link LLVMLibrary})
 * instead of the bytedeco binding.
 */
@AutomaticallyRegisteredFeature
@Platforms({Platform.LINUX.class, Platform.MACOS_AARCH64.class, Platform.WINDOWS_AMD64.class})
public class BitcodeFeature implements InternalFeature {
    private BitcodeScalarPhase scalarPhase;

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        if (!SubstrateOptions.useBitcodeBackend()) {
            for (HostedOptionKey<?> option : new HostedOptionKey<?>[]{BitcodeOptions.BitcodeLLVMLibrary, BitcodeOptions.BitcodeInProcessLLVM}) {
                if (option.hasBeenSet()) {
                    throw UserError.abort("Flag %s can only be used together with -H:CompilerBackend=bitcode", option.getName());
                }
            }
            return false;
        }
        UserError.guarantee(!Platform.includedIn(Platform.WINDOWS_AMD64.class) || SubstrateOptions.useBitcodeWithLIR(),
                        "Windows AMD64 supports only scalar bitcode with -H:+RuntimeClassLoading. The full bitcode backend requires Windows exception and unwind support.");
        if (LLVMOptions.UseLLVMDataSection.hasBeenSet()) {
            throw UserError.abort("Flag %s is not supported by the bitcode backend", LLVMOptions.UseLLVMDataSection.getName());
        }
        return true;
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        checkLLVMVersion();
        if (SubstrateOptions.useBitcodeWithLIR()) {
            UserError.guarantee(!BitcodeOptions.BitcodeLLVMLibrary.hasBeenSet() && !BitcodeOptions.BitcodeInProcessLLVM.hasBeenSet(),
                            "Runtime class loading uses llc for scalar code generation and does not support selecting an in-process LLVM library.");
            String compiler = Platform.includedIn(Platform.WINDOWS_AMD64.class) ? "llc.exe" : "llc";
            UserError.guarantee(Files.isExecutable(LLVMToolchain.getLLVMBinDir().resolve(compiler)), "The bitcode backend with runtime class loading requires %s.", compiler);
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, BitcodeFeature.class, false, "jdk.internal.vm.ci", "jdk.vm.ci.code", "jdk.vm.ci.meta");
            ModuleSupport.accessModuleByClass(ModuleSupport.Access.EXPORT, NodeClass.class, BitcodeFeature.class);
            scalarPhase = new BitcodeScalarPhase();
            return;
        }
        if (Platform.includedIn(Platform.MACOS_AARCH64.class)) {
            Path bin = LLVMToolchain.getLLVMBinDir();
            Path linker = Path.of(LLVMOptions.CustomLD.hasBeenSet() ? LLVMOptions.CustomLD.getValue() : "/usr/bin/ld");
            UserError.guarantee(Files.isExecutable(bin.resolve("llvm-mc")) && Files.isExecutable(bin.resolve("llvm-objcopy")) && Files.isExecutable(linker),
                            "The macOS bitcode backend requires llvm-mc and llvm-objcopy in %s and a linker supporting relocatable Mach-O output at %s.", bin, linker);
        }
        LLVMLibrary.load();

        ModuleSupport.accessModuleByClass(ModuleSupport.Access.EXPORT, NodeClass.class, LLVMGraphBuilderPlugins.class);
        ModuleSupport.accessModuleByClass(ModuleSupport.Access.EXPORT, NodeClass.class, SubstrateLLVMLoweringProvider.class);

        /* The shared code in org.graalvm.nativeimage.llvm needs the same access as this module. */
        for (Class<?> moduleClass : new Class<?>[]{BitcodeFeature.class, LLVMNativeImageCodeCache.class}) {
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, moduleClass, false, "jdk.internal.vm.ci", "jdk.vm.ci.code.site", "jdk.vm.ci.code", "jdk.vm.ci.meta");
        }

        ImageSingletons.add(SubstrateBackendFactory.class, new BitcodeSubstrateBackendFactory());
        ImageSingletons.add(SubstrateLoweringProviderFactory.class, new BitcodeSubstrateLoweringProviderFactory());
        ImageSingletons.add(NativeImageCodeCacheFactory.class, new BitcodeCodeCacheFactory());
        ImageSingletons.add(ObjectFileFactory.class, new BitcodeObjectFileFactory());
        ImageSingletons.add(ExceptionUnwind.class, LLVMExceptionUnwind.createRaiseExceptionHandler());
        ImageSingletons.add(TargetGraphBuilderPlugins.class, new LLVMGraphBuilderPlugins());
        ImageSingletons.add(SubstrateSuitesCreatorProvider.class, new BitcodeSubstrateSuitesCreatorProvider());
    }

    @Override
    public void registerGraalPhases(Providers providers, Suites suites, boolean hosted, boolean fallback) {
        if (scalarPhase != null && hosted && !fallback) {
            var position = suites.getLowTier().findPhase(FinalSchedulePhase.class);
            if (position != null) {
                position.previous();
                position.add(scalarPhase);
            }
        }
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        if (scalarPhase != null) {
            scalarPhase.report();
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (scalarPhase != null) {
            return;
        }
        FeatureImpl.BeforeAnalysisAccessImpl accessImpl = (FeatureImpl.BeforeAnalysisAccessImpl) access;
        accessImpl.registerAsRoot((AnalysisMethod) LLVMExceptionUnwind.getRetrieveExceptionMethod(accessImpl.getMetaAccess()), true, "LLVM exception unwind, registered in " + BitcodeFeature.class);
    }

    @Override
    public void registerLowerings(RuntimeConfiguration runtimeConfig, OptionValues options, Providers providers,
                    java.util.Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings, boolean hosted) {
        if (scalarPhase == null) {
            lowerings.put(LoadExceptionObjectNode.class, new LLVMLoadExceptionObjectLowering());
        }
    }

    private static final int MIN_LLVM_VERSION = 23;

    /*
     * The bitcode is written by libLLVM-C and read by the toolchain's opt and llc, so the toolchain
     * must be at least as new as the bitcode format.
     */
    private static void checkLLVMVersion() {
        String versionString;
        try {
            if (Platform.includedIn(Platform.WINDOWS_AMD64.class)) {
                // The scalar path needs only the Windows LLVM code generator.
                String output = LLVMToolchain.runLLVMCommand("llc.exe", null, "--version");
                var match = Pattern.compile("LLVM version ([0-9]+)\\.").matcher(output);
                UserError.guarantee(match.find(), "Could not determine the LLVM version from llc.exe --version.");
                versionString = match.group(1);
            } else {
                versionString = LLVMToolchain.runLLVMCommand("llvm-config", null, "--version");
            }
        } catch (RunFailureException e) {
            throw UserError.abort("Using the bitcode backend requires elide-toolchain's LLVM. Set its bin directory with -J-Dllvm.bin.dir=<dir>.");
        }
        int version = Integer.parseInt(versionString.trim().split("\\.")[0]);
        if (version < MIN_LLVM_VERSION) {
            throw UserError.abort("Unsupported LLVM version: %d. The bitcode backend needs LLVM %d or later.", version, MIN_LLVM_VERSION);
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
    private static final class BitcodeSubstrateBackendFactory extends SubstrateBackendFactory {
        @Override
        public SubstrateBackend newBackend(Providers newProviders) {
            return new SubstrateBitcodeBackend(newProviders);
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
    private static final class BitcodeSubstrateLoweringProviderFactory extends SubstrateVectorArchitectureFactory implements SubstrateLoweringProviderFactory {
        @Override
        public DefaultJavaLoweringProvider newLoweringProvider(MetaAccessProvider metaAccess, ForeignCallsProvider foreignCalls, PlatformConfigurationProvider platformConfig,
                        MetaAccessExtensionProvider metaAccessExtensionProvider, TargetDescription target) {
            VectorArchitecture vectorArchitecture = getSingletonVectorArchitecture(target.arch, platformConfig.getBarrierSet());
            return new SubstrateLLVMLoweringProvider(metaAccess, foreignCalls, platformConfig, metaAccessExtensionProvider, target, vectorArchitecture);
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
    private static final class BitcodeSubstrateSuitesCreatorProvider extends SubstrateSuitesCreatorProvider {
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
    private static final class BitcodeCodeCacheFactory extends NativeImageCodeCacheFactory {
        @Override
        public NativeImageCodeCache newCodeCache(CompileQueue compileQueue, NativeImageHeap heap, org.graalvm.nativeimage.Platform platform, Path tempDir) {
            LLVMBatchCompiler batchCompiler = BitcodeOptions.BitcodeInProcessLLVM.getValue() ? new LLVMInProcessCompiler(LLVMLibrary.load()) : LLVMBatchCompiler.EXTERNAL_TOOLS;
            return new LLVMNativeImageCodeCache(compileQueue.getCompilationResults(), heap, platform, tempDir, batchCompiler);
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
    private static final class BitcodeObjectFileFactory implements ObjectFileFactory {
        @Override
        public ObjectFile newObjectFile(int pageSize, Path tempDir, BigBang bb) {
            return ObjectFile.getNativeObjectFile(pageSize);
        }
    }
}
