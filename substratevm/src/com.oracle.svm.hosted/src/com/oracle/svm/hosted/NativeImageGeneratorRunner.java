/*
 * Copyright (c) 2016, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.io.File;
import java.io.IOException;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TimerTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;

import com.oracle.graal.pointsto.infrastructure.SubstitutionProcessor;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.graal.pointsto.util.AnalysisError.ParsingError;
import com.oracle.graal.pointsto.util.ParallelExecutionException;
import com.oracle.graal.pointsto.util.Timer;
import com.oracle.graal.pointsto.util.Timer.StopTimer;
import com.oracle.graal.pointsto.util.TimerCollection;
import com.oracle.svm.core.NativeImageClassLoaderOptions;
import com.oracle.svm.core.OS;
import com.oracle.svm.core.SharedConstants;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.imagelayer.LayeredImageOptions;
import com.oracle.svm.core.util.ExitStatus;
import com.oracle.svm.core.util.InterruptImageBuilding;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.core.util.UserError.UserException;
import com.oracle.svm.guest.staging.JavaMainWrapper;
import com.oracle.svm.guest.staging.option.RuntimeBootModuleLayerOptions;
import com.oracle.svm.hosted.code.CEntryPointData;
import com.oracle.svm.hosted.image.AbstractImage.NativeImageKind;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.hosted.option.HostedOptionParser;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.shared.singletons.ImageSingletonsSupportImpl;
import com.oracle.svm.shared.util.ClassUtil;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.HostedModuleSupport;

import jdk.graal.compiler.annotation.AnnotationValue;
import jdk.graal.compiler.options.OptionDescriptors;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.graal.compiler.vmaccess.VMAccess;
import jdk.internal.misc.VM;
import jdk.vm.ci.aarch64.AArch64;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaUtil;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.Signature;
import jdk.vm.ci.riscv64.RISCV64;
import jdk.vm.ci.runtime.JVMCI;

public class NativeImageGeneratorRunner {

    static final String GUEST_SUPPORT_PATH = "svm.modulesupport.guestSupportPath";
    public static final String NATIVE_IMAGE_MODULE_PREFIX = "org.graalvm.nativeimage.";
    public static final String IMAGE_BUILDER_ARG_FILE_OPTION = SharedConstants.IMAGE_BUILDER_ARG_FILE_OPTION;

    private volatile NativeImageGenerator generator;

    public enum BuildOutcome {
        SUCCESSFUL,
        FAILED,
        STOPPED;

        public boolean successful() {
            return this.equals(SUCCESSFUL);
        }
    }

    public static void main(String[] args) {
        List<NativeImageGeneratorRunnerProvider> providers = new ArrayList<>();
        ServiceLoader.load(NativeImageGeneratorRunnerProvider.class).forEach(providers::add);

        var ueh = ForkJoinPool.commonPool().getUncaughtExceptionHandler();
        if (!(ueh instanceof CommonPoolUncaughtExceptionHandler)) {
            throw VMError.shouldNotReachHere("Unable to install " + CommonPoolUncaughtExceptionHandler.class.getName() +
                            " via java.util.concurrent.ForkJoinPool.common.exceptionHandler system property");
        }

        if (providers.isEmpty()) {
            new NativeImageGeneratorRunner().start(args);
        } else {
            if (providers.size() > 1) {
                throw VMError.shouldNotReachHere("There are multiple services provided under %s: %s", NativeImageGeneratorRunnerProvider.class.getName(), providers);
            }

            providers.getFirst().run(args);
        }
    }

    protected void start(String[] args) {
        List<String> arguments = new ArrayList<>(Arrays.asList(args));
        arguments = extractDriverArguments(arguments);
        final String[] classPath = extractImagePathEntries(arguments, SubstrateOptions.IMAGE_CLASSPATH_PREFIX);
        final String[] modulePath = extractImagePathEntries(arguments, SubstrateOptions.IMAGE_MODULEPATH_PREFIX);
        String keepAliveFile = extractKeepAliveFile(arguments);
        TimerTask timerTask = null;
        if (keepAliveFile != null) {
            timerTask = new TimerTask() {
                Path file = Paths.get(keepAliveFile);
                int fileHashCode = 0;

                @Override
                public void run() {
                    try {
                        int currentFileHashCode = Arrays.hashCode(Files.readAllBytes(file));
                        if (fileHashCode == 0) {
                            fileHashCode = currentFileHashCode;
                        } else if (currentFileHashCode != fileHashCode) {
                            throw new RuntimeException();
                        }
                    } catch (Exception e) {
                        e.printStackTrace(System.out);
                        System.out.flush();
                        System.exit(ExitStatus.WATCHDOG_EXIT.getValue());
                    }
                }
            };
            java.util.Timer timer = new java.util.Timer("native-image pid watcher");
            timer.scheduleAtFixedRate(timerTask, 0, 1000);
        }
        int exitStatus;
        ClassLoader applicationClassLoader = Thread.currentThread().getContextClassLoader();
        try {
            ImageClassLoader imageClassLoader = installNativeImageClassLoader(classPath, modulePath, arguments);
            List<String> remainingArguments = imageClassLoader.classLoaderSupport.getRemainingArguments();
            if (!remainingArguments.isEmpty()) {
                throw UserError.abort("Unknown options: %s", String.join(" ", remainingArguments));
            }

            Integer checkDependencies = SubstrateOptions.CheckBootModuleDependencies.getValue(imageClassLoader.classLoaderSupport.getParsedHostedOptions());
            if (checkDependencies > 0) {
                checkBootModuleDependencies(checkDependencies > 1);
            }
            exitStatus = build(imageClassLoader);
        } catch (UserException e) {
            reportUserError(e.getMessage());
            exitStatus = ExitStatus.BUILDER_ERROR.getValue();
        } catch (InterruptImageBuilding e) {
            if (e.getReason().isPresent()) {
                exitStatus = e.getExitStatus().orElse(ExitStatus.OK).getValue();
                String reason = e.getReason().get();
                if (!reason.isEmpty()) {
                    LogUtils.info(reason);
                }
            } else {
                exitStatus = ExitStatus.BUILDER_INTERRUPT_WITHOUT_REASON.getValue();
            }
        } catch (Throwable err) {
            reportFatalError(err);
            exitStatus = ExitStatus.BUILDER_ERROR.getValue();
        } finally {
            try {
                GuestAccess.closeIfInitialized();
            } catch (Throwable err) {
                reportFatalError(err);
                exitStatus = ExitStatus.BUILDER_ERROR.getValue();
            }
            uninstallNativeImageClassLoader();
            Thread.currentThread().setContextClassLoader(applicationClassLoader);
            if (timerTask != null) {
                timerTask.cancel();
            }
        }
        System.exit(exitStatus);
    }

    private static void checkBootModuleDependencies(boolean verbose) {
        Set<Module> allModules = ModuleLayer.boot().modules();
        Set<Module> transitiveBuilderModules = getNativeImageBuilderModules();
        if (verbose) {
            System.out.println(transitiveBuilderModules.stream()
                            .map(Module::getName)
                            .collect(Collectors.joining(System.lineSeparator(), "All builder modules: " + System.lineSeparator(), System.lineSeparator())));
        }

        Set<Module> modulesBuilderDependsOn = new LinkedHashSet<>();
        for (Module builderModule : transitiveBuilderModules) {
            transitiveRequires(verbose, builderModule, allModules, modulesBuilderDependsOn);
        }
        modulesBuilderDependsOn.removeAll(transitiveBuilderModules);
        if (verbose) {
            System.out.println(modulesBuilderDependsOn.stream()
                            .map(Module::getName)
                            .collect(Collectors.joining(System.lineSeparator(), "All modules the builder modules depend on: " + System.lineSeparator(), System.lineSeparator())));
        }

        Set<String> expectedBuilderDependencies = Set.of(
                        "java.base",
                        "java.instrument",
                        "java.management",
                        "java.logging",
                        // workaround for GR-47773 on the module-path which requires java.sql (like
                        // truffle) or java.xml
                        "java.sql",
                        "java.xml",
                        "java.transaction.xa",
                        "jdk.management",
                        "java.compiler",
                        "jdk.jfr",
                        "jdk.zipfs",
                        "jdk.management.jfr");

        Set<String> unexpectedBuilderDependencies = modulesBuilderDependsOn.stream().map(Module::getName).collect(Collectors.toSet());
        unexpectedBuilderDependencies.removeAll(expectedBuilderDependencies);
        if (!unexpectedBuilderDependencies.isEmpty()) {
            throw VMError.shouldNotReachHere("Unexpected image builder module-dependencies: " + String.join(", ", unexpectedBuilderDependencies));
        }
    }

    /**
     * Returns what are considered native-image builder modules: those are the modules with prefix
     * {@value NativeImageGeneratorRunner#NATIVE_IMAGE_MODULE_PREFIX} and their reader modules.
     * Readability is computed from the resolved boot configuration because image builds can add
     * dynamic read edges that cannot be removed from a long-lived test process.
     */
    public static Set<Module> getNativeImageBuilderModules() {
        ModuleLayer bootLayer = ModuleLayer.boot();
        final var allResolvedModules = bootLayer.configuration().modules();
        Set<Module> transitiveBuilderModules = new LinkedHashSet<>();
        for (ResolvedModule module : allResolvedModules) {
            if (module.name().startsWith(NATIVE_IMAGE_MODULE_PREFIX)) {
                transitiveReaders(module, allResolvedModules, bootLayer, transitiveBuilderModules);
            }
        }
        return transitiveBuilderModules;
    }

    private static void transitiveReaders(ResolvedModule readModule, Set<ResolvedModule> potentialReaders, ModuleLayer bootLayer, Set<Module> actualReaders) {
        for (ResolvedModule potentialReader : potentialReaders) {
            if (potentialReader.equals(readModule) || potentialReader.reads().contains(readModule)) {
                Module potentialReaderModule = bootLayer.findModule(potentialReader.name()).orElseThrow();
                if (actualReaders.add(potentialReaderModule)) {
                    transitiveReaders(potentialReader, potentialReaders, bootLayer, actualReaders);
                }
            }
        }
    }

    private static void transitiveRequires(boolean verbose, Module requiringModule, Set<Module> potentialNeededModules, Set<Module> actualNeededModules) {
        for (Module potentialNeedModule : potentialNeededModules) {
            if (requiringModule.canRead(potentialNeedModule)) {
                /* Filter out GraalVM modules */
                if (potentialNeedModule.getName().equals("jdk.internal.vm.ci") || /* JVMCI */
                                /* graal */
                                potentialNeedModule.getName().startsWith("org.graalvm.") ||
                                potentialNeedModule.getName().startsWith("jdk.graal.compiler") ||
                                /* enterprise graal */
                                potentialNeedModule.getName().startsWith("com.oracle.graal.") ||
                                /* exclude all truffle modules */
                                potentialNeedModule.getName().startsWith("com.oracle.truffle.") ||
                                /* llvm-backend optional dependencies */
                                potentialNeedModule.getName().startsWith("com.oracle.svm.shadowed.")) {
                    continue;
                }
                if (actualNeededModules.add(potentialNeedModule)) {
                    if (verbose) {
                        System.out.println(requiringModule + " reads " + potentialNeedModule);
                    }
                    transitiveRequires(verbose, potentialNeedModule, potentialNeededModules, actualNeededModules);
                }
            }
        }
    }

    public static void uninstallNativeImageClassLoader() {
        NativeImageSystemClassLoader loader = NativeImageSystemClassLoader.installed();
        if (loader != null) {
            loader.setNativeImageClassLoader(null);
        }
    }

    private record VMAccessSetup(VMAccess access, ModuleReference runtimeBytecodes) {
    }

    private static Path builderDirectory() {
        Module module = NativeImageGeneratorRunner.class.getModule();
        if (ImageInfo.inImageRuntimeCode()) {
            // A compiled runner has no file-backed builder module. Use the supplied CE JDK.
            return Path.of(System.getProperty("java.home"), "lib", "svm", "builder");
        } else {
            ResolvedModule resolved = module.getLayer().configuration().findModule(module.getName()).orElseThrow();
            var location = resolved.reference().location().filter(uri -> "file".equals(uri.getScheme())).orElseThrow(
                            () -> UserError.abort("The isolated guest requires a file-backed Native Image builder module."));
            return Path.of(location).getParent();
        }
    }

    static Path guestSnippetPath() {
        Path snippets = builderDirectory().resolve("guest").resolve("svm-snippets.jar");
        if (!Files.isRegularFile(snippets)) {
            throw UserError.abort("Missing Native Image snippet bytecodes for the isolated guest at %s", snippets);
        }
        return snippets;
    }

    private static VMAccessSetup getVmAccess(VMAccess.Builder builder, String[] classpath, String[] modulepath, ModuleFinder guestModules, OptionValues options) {
        boolean jvmciGuestEnabled = SubstrateOptions.EnableJVMCIGuest.getValue(options);

        ModuleReference runtimeBytecodes = null;
        builder.classPath(List.of(classpath));
        List<String> vmModulePath = new ArrayList<>(List.of(modulepath));
        if (builder.isFullyIsolated()) {
            /*
             * The compiler parses snippet bytecodes with guest JVMCI. Expose just these classes
             * to VMAccess under their original module name for qualified exports. Keep them off
             * the application module path and out of feature and service discovery.
             */
            Module module = NativeImageGeneratorRunner.class.getModule();
            if (module.getLayer() == null) {
                throw UserError.abort("The isolated guest requires the Native Image builder to run as a named module.");
            }
            if (guestModules.find(module.getName()).isPresent()) {
                throw UserError.abort("Module %s is reserved for Native Image snippet bytecodes in the isolated guest. Remove it from the application module path.", module.getName());
            }
            Path snippets = guestSnippetPath();
            runtimeBytecodes = ModuleFinder.of(snippets).find(module.getName()).orElseThrow(
                            () -> UserError.abort("Missing module %s in Native Image runtime bytecodes at %s", module.getName(), snippets));
            // The source JDK ships some dependencies of the upgraded compiler and snippets
            // outside lib/modules. Resolve them in the isolated VM without making them image
            // roots or letting them participate in application service and feature discovery.
            String supportPath = System.getProperty(GUEST_SUPPORT_PATH);
            if (supportPath != null && !supportPath.isEmpty()) {
                vmModulePath.addAll(List.of(supportPath.split(File.pathSeparator)));
            }
            vmModulePath.addFirst(snippets.toString());
            builder.addModule(module.getName());
            if (!jvmciGuestEnabled) {
                /*
                 * The metadata referenced from hub fields implements SharedType. Keep this
                 * dependency of snippet bytecodes private, even when the image does not use JVMCI.
                 */
                Path shared = builderDirectory().resolve("svm-jvmci-shared.jar");
                if (!Files.isRegularFile(shared)) {
                    throw UserError.abort("Missing Native Image JVMCI contracts for the isolated guest at %s", shared);
                }
                vmModulePath.addFirst(shared.toString());
                builder.addModule("org.graalvm.nativeimage.jvmci.shared");
            }
        }
        builder.modulePath(vmModulePath);

        // Make all modules on the image module path be root modules
        // so that their enclosed types can be looked up via VMAccess.
        guestModules.findAll().forEach(ref -> builder.addModule(ref.descriptor().name()));

        if (builder.isFullyIsolated()) {
            // The driver conveys --add-modules as a property when the builder and guest are separate.
            HostedModuleSupport.parseModuleSetModifierProperty(HostedModuleSupport.PROPERTY_IMAGE_EXPLICITLY_ADDED_MODULES).stream()
                            .filter(name -> guestModules.find(name).isEmpty())
                            .forEach(builder::addModule);
            /*
             * The isolated guest does not inherit system properties from the builder VM. Mark code
             * in the guest as image build-time code so that the ImageInfo API reports the correct
             * execution context.
             */
            builder.systemProperty(ImageInfo.PROPERTY_IMAGE_CODE_KEY, ImageInfo.PROPERTY_IMAGE_CODE_VALUE_BUILDTIME);
            SharedConstants.forEachMethodHandleProperty((name, value) -> builder.systemProperty(name, System.getProperty(name, value)));

            // Keep the VM-specific exports separate from the grants requested for the image.
            // GR-73131 will make this non-Espresso specific.
            List<String> addExports = new ArrayList<>(NativeImageClassLoaderOptions.AddExports.getValue(options).values());
            /*
             * Libraries can use JavaArgs in native-image.properties to access guest runtime
             * classes during initialization. Replay only explicit exports from guest modules to
             * classpath code. Builder and JDK internals stay private, as do these grants at run time.
             */
            // The compiled runner has no JVM launcher and reserves jdk.module.*. Its driver
            // passes the same startup exports separately from the image's AddExports option.
            String exportPrefix = ImageInfo.inImageRuntimeCode() ? "svm.modulesupport.builderExports." : RuntimeBootModuleLayerOptions.ADD_EXPORTS_PROPERTY_PREFIX;
            for (var grant : NativeImageClassLoaderSupport.builderPackageGrants(exportPrefix)) {
                String source = grant.sourceName();
                if (HostedModuleSupport.STANDARD_GUEST_MODULES.contains(source) && NativeImageClassLoaderSupport.ALL_UNNAMED.equals(grant.targetName())) {
                    addExports.add(source + "/" + grant.packageName() + "=" + grant.targetName());
                }
            }
            // InvocationHandler.invokeDefault dispatches default SDK registry methods in this module.
            addExports.add("org.graalvm.nativeimage/org.graalvm.nativeimage.impl=jdk.graal.compiler.espresso.vmaccess.guest");
            if (guestModules.find("org.graalvm.truffle.runtime").isPresent()) {
                // Supply the exports normally established by libtruffleattach. The isolated
                // application VM cannot use the builder VM's attach library.
                addExports.add("java.base/jdk.internal.module=org.graalvm.truffle");
                addExports.add("java.base/jdk.internal.access=org.graalvm.truffle");
                addExports.add("java.base/jdk.internal.misc=org.graalvm.truffle");
                // The guest's SubstrateTruffleRuntime lives in the private snippet module. Grant
                // it the same access as org.graalvm.truffle.runtime.svm in a conventional builder.
                addExports.add("org.graalvm.truffle.runtime/com.oracle.truffle.runtime=org.graalvm.nativeimage.builder");
            }
            addExports.add("java.base/jdk.internal.access=org.graalvm.nativeimage.guest.staging");
            // The guest reflection accessors implement the JDK's MethodAccessor and ConstructorAccessor.
            addExports.add("java.base/jdk.internal.reflect=org.graalvm.nativeimage.guest.staging");
            // DynamicHub implements Class's generic and annotation queries in the guest.
            addExports.add("java.base/sun.reflect.annotation=org.graalvm.nativeimage.guest.staging");
            addExports.add("java.base/sun.reflect.generics.factory=org.graalvm.nativeimage.guest.staging");
            addExports.add("java.base/sun.reflect.generics.repository=org.graalvm.nativeimage.guest.staging");
            // ProtectionDomainSupport uses the JDK's permission constant.
            addExports.add("java.base/sun.security.util=org.graalvm.nativeimage.guest.staging");
            // Constructing the guest NMT counters initializes UninterruptibleUtils.AtomicLong.
            addExports.add("java.base/jdk.internal.misc=org.graalvm.nativeimage.guest.staging");
            addExports.add("java.base/jdk.internal.module=org.graalvm.nativeimage.shared");
            // The guest synthesizes the runtime layer and its class-loader value maps.
            addExports.add("java.base/jdk.internal.loader=org.graalvm.nativeimage.guest.staging");
            addExports.add("java.base/jdk.internal.module=org.graalvm.nativeimage.guest.staging");
            // The guest JNI entry points access Unsafe during initialization.
            addExports.add("java.base/jdk.internal.misc=org.graalvm.nativeimage.builder");
            // The annotation parser substitution decodes the image's annotation metadata.
            addExports.add("java.base/sun.reflect.annotation=org.graalvm.nativeimage.builder");
            // ProviderConfig uses Debug and the runtime provider factory calls the built-in constructors.
            addExports.add("java.base/sun.security.util=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.security.provider=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.security.rsa=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.security.ssl=org.graalvm.nativeimage.builder");
            addExports.add("java.base/com.sun.crypto.provider=org.graalvm.nativeimage.builder");
            // The method handle substitutions use JDK field accessors and conversions.
            addExports.add("java.base/jdk.internal.reflect=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.invoke.util=org.graalvm.nativeimage.builder");
            // Inspect the owning VM's common cleaner and foreign memory sessions for the image heap.
            addExports.add("java.base/jdk.internal.ref=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.layout=org.graalvm.nativeimage.builder");
            // The runtime linker substitutions call the platform's JDK call arrangers.
            addExports.add("java.base/jdk.internal.foreign.abi.x64=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi.x64.sysv=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi.x64.windows=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi.aarch64=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi.aarch64.linux=org.graalvm.nativeimage.builder");
            addExports.add("java.base/jdk.internal.foreign.abi.aarch64.macos=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.nio.ch=org.graalvm.nativeimage.builder");
            // ResourceURLConnection extends the JDK URL handler base class.
            addExports.add("java.base/sun.net.www=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.net.www.protocol.file=org.graalvm.nativeimage.builder");
            // JRTSupport supplies resource wrappers for the JDK loader.
            addExports.add("java.base/jdk.internal.loader=org.graalvm.nativeimage.builder");
            // Runtime boot-layer augmentation resolves and patches modules in the application VM.
            addExports.add("java.base/jdk.internal.module=org.graalvm.nativeimage.builder");
            // Guest locale data comes from the JDK providers and their resource bundle parents.
            addExports.add("java.base/jdk.internal.access=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.util.locale=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.util.locale.provider=org.graalvm.nativeimage.builder");
            addExports.add("java.base/sun.util.resources=org.graalvm.nativeimage.builder");
            // Runtime string concatenation calls DecimalDigits and ArraysSupport.
            addExports.add("java.base/jdk.internal.util=org.graalvm.nativeimage.builder");
            // Snippets use JVMCI constants and the target architecture's CPU feature enum.
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.code=org.graalvm.nativeimage.builder");
            // The application compiler emits JVMCI call sites and infopoints.
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.code.site=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.common=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.amd64=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.aarch64=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.riscv64=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.meta=org.graalvm.nativeimage.builder");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.code=org.graalvm.nativeimage.jvmci.shared");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.meta=org.graalvm.nativeimage.jvmci.shared");
            addExports.add("jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=org.graalvm.nativeimage.builder");
            builder.vmOption("java.AddExports=" + String.join(File.pathSeparator, addExports));

            var opens = NativeImageClassLoaderOptions.AddOpens.getValue(options).values();
            if (!opens.isEmpty()) {
                builder.vmOption("java.AddOpens=" + String.join(File.pathSeparator, opens));
            }
            var reads = NativeImageClassLoaderOptions.AddReads.getValue(options).values();
            if (!reads.isEmpty()) {
                builder.vmOption("java.AddReads=" + String.join(File.pathSeparator, reads));
            }
            List<String> nativeAccess = new ArrayList<>(NativeImageClassLoaderOptions.EnableNativeAccess.getValue(options).values());
            // The private runtime module also owns the platform code that loads built-in libraries.
            // Mirror the builder's own grant without changing the application's requested grants.
            Module builderModule = NativeImageGeneratorRunner.class.getModule();
            if (builderModule.isNativeAccessEnabled() && !nativeAccess.contains(builderModule.getName())) {
                nativeAccess.add(builderModule.getName());
            }
            if (!nativeAccess.isEmpty()) {
                builder.vmOption("java.EnableNativeAccess=" + String.join(File.pathSeparator, nativeAccess));
            }

            /*
             * Snippet node initializers use GraalServices in the build VM. This is independent
             * of whether the application requests JVMCI modules in the runtime image.
             */
            builder.vmOption("java.EnableJVMCI=true");
        }
        return new VMAccessSetup(builder.build(), runtimeBytecodes);
    }

    private static String[] filterModulePath(String[] originalModulePath, boolean jvmciGuestEnabled, boolean isFullyIsolated) {
        if (!isFullyIsolated || jvmciGuestEnabled) {
            // no filtering
            return originalModulePath;
        } else {
            // filter out jvmci guest modules if JVMCI is not enabled
            final String[] modulepath = Arrays.stream(originalModulePath).filter(s -> HostedModuleSupport.JVMCI_GUEST_JARS.stream().noneMatch(s::endsWith)).toArray(String[]::new);
            int expectedRemovalCount = HostedModuleSupport.JVMCI_GUEST_JARS.size();
            int actualRemovalCount = originalModulePath.length - modulepath.length;
            if (actualRemovalCount != expectedRemovalCount) {
                String expectedJars = HostedModuleSupport.JVMCI_GUEST_JARS.stream().sorted().collect(Collectors.joining("\n  "));
                throw VMError.shouldNotReachHere(
                                "Expected JVMCI guest modules to be removed from module path (expected removal count: %d, actual removal count: %d); " +
                                                "expected JVMCI guest jars:\n  %s\nmodule path:\n  %s",
                                expectedRemovalCount, actualRemovalCount, expectedJars, String.join("\n  ", originalModulePath));
            }
            return modulepath;
        }
    }

    /**
     * Installs a class loader hierarchy that resolves classes and resources available in
     * {@code classpath} and {@code modulepath}. The parent for the installed {@code ClassLoader} is
     * the default system class loader (jdk.internal.loader.ClassLoaders.AppClassLoader and
     * sun.misc.Launcher.AppClassLoader for JDK11, 8 respectively).
     * <p>
     * We use a custom system class loader {@link NativeImageSystemClassLoader} that delegates to
     * the {@code ClassLoader} that {@link NativeImageClassLoaderSupport} creates, thus allowing the
     * resolution of classes in {@code classpath} and {@code modulepath} via system class loader.
     *
     * @param classpath for the application and image should be built for.
     * @param modulepath for the application and image should be built for (only for Java >= 11).
     * @param arguments
     * @return NativeImageClassLoaderSupport that exposes the {@code ClassLoader} for image building
     *         via {@link NativeImageClassLoaderSupport#getClassLoader()}.
     */
    public static ImageClassLoader installNativeImageClassLoader(String[] classpath, String[] modulepath, List<String> arguments) {
        NativeImageSystemClassLoader nativeImageSystemClassLoader = NativeImageSystemClassLoader.singleton();
        // Initializing GraalServices here can start HotSpot JVMCI before the guest VM is
        // selected. The launcher already has access to the JDK's immutable startup properties.
        VMAccess.Builder vmAccessBuilder = GuestAccess.getVmAccessBuilder(VM.getSavedProperty(GuestAccess.NAME_PROPERTY), VM.getSavedProperty(GuestAccess.OPTIONS_PROPERTY));
        final String[] builderImageModulePath;
        final Predicate<OptionDescriptors> builderOptionFilter;
        if (vmAccessBuilder.isFullyIsolated()) {
            /*
             * Pass only explicit application properties. Copying the builder's property map would
             * expose its private VM options and overwrite the guest's own VM and JDK properties.
             */
            arguments.removeIf(arg -> {
                if (!arg.startsWith(SubstrateOptions.IMAGE_PROPERTY_PREFIX)) {
                    return false;
                }
                String[] property = arg.substring(SubstrateOptions.IMAGE_PROPERTY_PREFIX.length()).split("=", 2);
                vmAccessBuilder.systemProperty(property[0], property.length == 1 ? "" : property[1]);
                return true;
            });
            // no need for guest modules in the native image class loader if isolated
            builderImageModulePath = new String[0];
            builderOptionFilter = od -> {
                Module optionModule = od.getClass().getModule();
                /*
                 * Staging and shared descriptors define options consumed by the builder as well
                 * as by the runtime. Use the builder's module identities for parsing. The guest
                 * will resolve the corresponding keys in its own module layer.
                 */
                return !optionModule.isNamed() || optionModule == JavaMainWrapper.class.getModule() || optionModule == HostedOptionKey.class.getModule() ||
                                !HostedModuleSupport.GUEST_MODULES.contains(optionModule.getName());
            };
        } else {
            builderImageModulePath = modulepath;
            builderOptionFilter = null;
        }
        NativeImageClassLoaderSupport nativeImageClassLoaderSupport = new NativeImageClassLoaderSupport(nativeImageSystemClassLoader.defaultSystemClassLoader, classpath, builderImageModulePath);
        nativeImageClassLoaderSupport.setupHostedOptionParser(arguments, builderOptionFilter);
        OptionValues options = nativeImageClassLoaderSupport.getParsedHostedOptions();
        String[] guestModulePath = filterModulePath(modulepath, SubstrateOptions.EnableJVMCIGuest.getValue(options), vmAccessBuilder.isFullyIsolated());
        ModuleFinder guestModules = ModuleFinder.of(Stream.of(guestModulePath).map(Path::of).toArray(Path[]::new));
        VMAccessSetup setup = getVmAccess(vmAccessBuilder, classpath, guestModulePath, guestModules, options);
        VMAccess vmAccess = setup.access();
        GuestAccess.plantConfiguration(vmAccess);
        nativeImageClassLoaderSupport.setAnnotationExtractor(GuestAnnotationAccess.initializeBackends());
        nativeImageClassLoaderSupport.setupLibGraalClassLoader();
        /* Perform additional post-processing with the created nativeImageClassLoaderSupport */
        for (NativeImageClassLoaderPostProcessing postProcessing : ServiceLoader.load(NativeImageClassLoaderPostProcessing.class)) {
            postProcessing.apply(nativeImageClassLoaderSupport);
        }
        ClassLoader nativeImageClassLoader = nativeImageClassLoaderSupport.getClassLoader();
        Thread.currentThread().setContextClassLoader(nativeImageClassLoader);
        /*
         * Make NativeImageSystemClassLoader delegate to the classLoader provided by
         * NativeImageClassLoaderSupport, enabling resolution of classes and resources during image
         * build-time present on the image classpath and modulepath.
         */
        nativeImageSystemClassLoader.setNativeImageClassLoader(nativeImageClassLoader);
        if (HostedImageLayerBuildingSupport.isLayeredImageBuild(nativeImageClassLoaderSupport.getParsedHostedOptions())) {
            nativeImageClassLoaderSupport.preinitializeProxyDynamicModules();
        }

        /*
         * Iterating all classes can already trigger class initialization: We need annotation
         * information, which triggers class initialization of annotation classes and enum classes
         * referenced by annotations. Therefore, we need to have the system properties that indicate
         * "during image build" set up already at this time.
         */
        NativeImageGenerator.setSystemPropertiesForImageEarly();

        /*
         * Size the common pool before creating the image class loader because it is the first
         * component to use the common pool.
         */
        NativeImageOptions.setCommonPoolParallelism(nativeImageClassLoaderSupport.getParsedHostedOptions());

        checkCommonPool(nativeImageClassLoader);

        return new ImageClassLoader(NativeImageGenerator.getTargetPlatform(nativeImageClassLoader), nativeImageClassLoaderSupport, guestModules, setup.runtimeBytecodes());
    }

    /**
     * Check that tasks executing in the {@linkplain ForkJoinPool#commonPool() common fork-join
     * pool} see the expected class loader as {@linkplain Thread#getContextClassLoader context class
     * loader}.
     */
    private static void checkCommonPool(ClassLoader expectedLoader) {
        Runnable check = () -> {
            ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
            VMError.guarantee(contextClassLoader == expectedLoader,
                            "Threads of the common fork-join pool don't see the expected context class loader. " +
                                            "Expected %s got %s. %n" +
                                            "To fix this error add -Djava.util.concurrent.ForkJoinPool.common.threadFactory=%s",
                            expectedLoader, contextClassLoader, NativeImageSystemClassLoader.NativeImageForkJoinWorkerThreadFactory.class.getName());
        };
        int parallelism = ForkJoinPool.commonPool().getParallelism();
        List<ForkJoinTask<?>> tasks = new ArrayList<>(parallelism);
        for (int i = 0; i < parallelism; i++) {
            tasks.add(ForkJoinPool.commonPool().submit(check));
        }
        try {
            for (ForkJoinTask<?> task : tasks) {
                task.get();
            }
        } catch (ExecutionException e) {
            throw VMError.shouldNotReachHere(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static List<String> extractDriverArguments(List<String> args) {
        ArrayList<String> result = args.stream().filter(arg -> !arg.startsWith(IMAGE_BUILDER_ARG_FILE_OPTION)).collect(Collectors.toCollection(ArrayList::new));
        Optional<String> argsFile = args.stream().filter(arg -> arg.startsWith(IMAGE_BUILDER_ARG_FILE_OPTION)).findFirst();

        if (argsFile.isPresent()) {
            String argFilePath = argsFile.get().substring(IMAGE_BUILDER_ARG_FILE_OPTION.length());
            try {
                String options = new String(Files.readAllBytes(Paths.get(argFilePath)));
                result.addAll(Arrays.asList(options.split("\0")));
            } catch (IOException e) {
                throw VMError.shouldNotReachHere("Exception occurred during image builder argument file processing", e);
            }
        }
        return result;
    }

    public static String[] extractImagePathEntries(List<String> arguments, String pathPrefix) {
        int cpArgIndex = arguments.indexOf(pathPrefix);
        String msgTail = " '" + pathPrefix + " <Path entries separated by File.pathSeparator>' argument.";
        if (cpArgIndex == -1) {
            return new String[0];
        }
        arguments.remove(cpArgIndex);
        try {
            String imageClasspath = arguments.remove(cpArgIndex);
            return imageClasspath.split(File.pathSeparator, Integer.MAX_VALUE);
        } catch (IndexOutOfBoundsException e) {
            throw UserError.abort("Missing path entries for %s", msgTail);
        }
    }

    public static String extractKeepAliveFile(List<String> arguments) {
        int cpIndex = arguments.indexOf(SubstrateOptions.KEEP_ALIVE_PREFIX);
        if (cpIndex >= 0) {
            if (cpIndex + 1 >= arguments.size()) {
                throw UserError.abort("Path to keep-alive file must be provided after the '%s' argument", SubstrateOptions.KEEP_ALIVE_PREFIX);
            }
            arguments.remove(cpIndex);
            String pidStr = arguments.get(cpIndex);
            arguments.remove(cpIndex);
            return pidStr;
        }
        return null;
    }

    private static void reportToolUserError(String msg) {
        reportUserError("native-image " + msg);
    }

    private static boolean isValidArchitecture() {
        final Architecture originalTargetArch = GuestAccess.get().getTarget().arch;
        return originalTargetArch instanceof AMD64 || originalTargetArch instanceof AArch64 || originalTargetArch instanceof RISCV64;
    }

    private static boolean isValidOperatingSystem() {
        return OS.LINUX.isCurrent() || OS.DARWIN.isCurrent() || OS.WINDOWS.isCurrent();
    }

    private int buildImage(ImageClassLoader classLoader) {
        if (!verifyValidJavaVersionAndPlatform()) {
            return ExitStatus.BUILDER_ERROR.getValue();
        }

        HostedOptionParser optionParser = classLoader.classLoaderSupport.getHostedOptionParser();
        OptionValues parsedHostedOptions = classLoader.classLoaderSupport.getParsedHostedOptions();

        String imageName = SubstrateOptions.Name.getValue(parsedHostedOptions);
        TimerCollection timerCollection = new TimerCollection();
        Timer totalTimer = timerCollection.get(TimerCollection.Registry.TOTAL);

        if (NativeImageOptions.ListCPUFeatures.getValue(parsedHostedOptions)) {
            printCPUFeatures(classLoader.platform);
            return ExitStatus.OK.getValue();
        }

        ProgressReporter reporter = new ProgressReporter(parsedHostedOptions);
        Throwable unhandledThrowable = null;
        BuildOutcome buildOutcome = BuildOutcome.FAILED;
        try (StopTimer _ = totalTimer.start()) {
            Timer classlistTimer = timerCollection.get(TimerCollection.Registry.CLASSLIST);
            try (StopTimer _ = classlistTimer.start()) {
                classLoader.loadAllClasses();
            }
            if (imageName.isEmpty()) {
                throw UserError.abort("No output file name specified. Use '%s'", SubstrateOptionsParser.commandArgument(SubstrateOptions.Name, "<output-file>"));
            }
            if (SubstrateOptions.useCosmoLibC(parsedHostedOptions) && !imageName.endsWith(".com") && !imageName.endsWith(".exe")) {
                // The single-architecture cosmocc driver emits an APE only for these exact suffixes.
                imageName += ".com";
            }
            Path imageNamePath = Path.of(imageName);
            assert imageNamePath.equals(imageNamePath.getFileName()) : "Expected a simple filename for -H:Name, got: " + imageName;
            try {
                Map<ResolvedJavaMethod, CEntryPointData> entryPoints = new HashMap<>();
                MainEntryPoint mainEntryPoint = null;
                ResolvedJavaType applicationMainClass = null;
                ResolvedJavaMethod applicationMainMethod = null;

                NativeImageKind imageKind = null;
                boolean isStaticExecutable = SubstrateOptions.StaticExecutable.getValue(parsedHostedOptions);
                boolean isSharedLibrary = SubstrateOptions.SharedLibrary.getValue(parsedHostedOptions);
                boolean layerCreateOptionEnabled = HostedImageLayerBuildingSupport.isLayerCreateOptionEnabled(parsedHostedOptions);
                boolean isStaticLibrary = SubstrateOptions.StaticLibrary.getValue(parsedHostedOptions);
                if (isStaticLibrary && isStaticExecutable) {
                    reportConflictingOptions(SubstrateOptions.StaticLibrary, SubstrateOptions.StaticExecutable);
                } else if (isStaticLibrary && SubstrateOptions.StaticExecutableWithDynamicLibC.getValue(parsedHostedOptions)) {
                    reportConflictingOptions(SubstrateOptions.StaticLibrary, SubstrateOptions.StaticExecutableWithDynamicLibC);
                } else if (isStaticLibrary && !layerCreateOptionEnabled) {
                    // Layer creation keeps IMAGE_LAYER as its primary output and archives the same objects.
                    imageKind = isSharedLibrary ? NativeImageKind.SHARED_LIBRARY : NativeImageKind.STATIC_LIBRARY;
                } else if (isStaticExecutable && isSharedLibrary) {
                    reportConflictingOptions(SubstrateOptions.SharedLibrary, SubstrateOptions.StaticExecutable);
                } else if (isStaticExecutable && layerCreateOptionEnabled) {
                    reportConflictingOptions(SubstrateOptions.StaticExecutable, LayeredImageOptions.LayerCreate);
                } else if (isSharedLibrary && layerCreateOptionEnabled) {
                    reportConflictingOptions(SubstrateOptions.SharedLibrary, LayeredImageOptions.LayerCreate);
                } else if (isSharedLibrary) {
                    imageKind = NativeImageKind.SHARED_LIBRARY;
                } else if (layerCreateOptionEnabled) {
                    imageKind = NativeImageKind.IMAGE_LAYER;
                } else if (isStaticExecutable) {
                    imageKind = NativeImageKind.STATIC_EXECUTABLE;
                } else {
                    imageKind = NativeImageKind.EXECUTABLE;
                }

                String className = SubstrateOptions.Class.getValue(parsedHostedOptions);
                String moduleName = SubstrateOptions.Module.getValue(parsedHostedOptions);
                if (imageKind.isExecutable && moduleName.isEmpty() && className.isEmpty()) {
                    throw UserError.abort("Must specify main entry point class when building %s native image. Use '%s'.", imageKind,
                                    SubstrateOptionsParser.commandArgument(SubstrateOptions.Class, "<fully-qualified-class-name>"));
                }

                reporter.printStart(imageName, imageKind);

                ResolvedJavaMethod mainEntryMethod = null;
                if (!className.isEmpty() || !moduleName.isEmpty()) {
                    String mainEntryPointName = SubstrateOptions.Method.getValue(parsedHostedOptions);
                    if (mainEntryPointName.isEmpty()) {
                        throw UserError.abort("Must specify main entry point method when building %s native image. Use '%s'.", imageKind,
                                        SubstrateOptionsParser.commandArgument(SubstrateOptions.Method, "<method-name>"));
                    }
                    GuestAccess access = GuestAccess.get();
                    try {
                        ResolvedJavaType buildTimeSupport = access.lookupType("com.oracle.svm.guest.hosted.BuildTimeSupport");
                        ResolvedJavaMethod getMainEntryPointInfoMethod = access.lookupMethod(buildTimeSupport, "getMainEntryPointInfo",
                                        String.class,
                                        String.class,
                                        String.class,
                                        boolean.class);
                        boolean optionalMain = isStaticLibrary && isSharedLibrary && !SubstrateOptions.Method.hasBeenSet(parsedHostedOptions);
                        JavaConstant mainEntryPointInfo = access.invokeStatic(getMainEntryPointInfoMethod,
                                        access.asGuestString(className),
                                        access.asGuestString(moduleName),
                                        access.asGuestString(mainEntryPointName),
                                        JavaConstant.forBoolean(optionalMain));
                        ResolvedJavaType mainEntryPointInfoType = access.lookupType("com.oracle.svm.guest.hosted.BuildTimeSupport$MainEntryPointInfo");
                        ResolvedJavaMethod mainClassAccessor = access.lookupMethod(mainEntryPointInfoType, "mainClass");
                        ResolvedJavaMethod mainMethodAccessor = access.lookupMethod(mainEntryPointInfoType, "mainMethod");
                        JavaConstant mainMethod = access.invoke(mainMethodAccessor, mainEntryPointInfo);
                        if (!mainMethod.isNull()) {
                            applicationMainClass = access.getProviders().getConstantReflection().asJavaType(access.invoke(mainClassAccessor, mainEntryPointInfo));
                            mainEntryMethod = access.asResolvedJavaMethod(mainMethod);
                        }
                    } catch (InvocationException ex) {
                        if (ex.getCause() instanceof ClassNotFoundException cnfe && cnfe.getMessage().equals(className)) {
                            throw UserError.abort(classLoader.getMainClassNotFoundErrorMessage(className));
                        }
                        throw UserError.abort(ex, "Error in guest");
                    }
                }

                if (mainEntryMethod != null) {
                    ResolvedJavaMethod cEntryPointMethod;
                    String cEntryFunctionSig = "(I" + MetaUtil.toInternalName(CCharPointerPointer.class.getName()) + ";)";
                    if (mainEntryMethod.getSignature().toMethodDescriptor().startsWith(cEntryFunctionSig)) {
                        /*
                         * The resolved method already is the native image entry point.
                         */
                        cEntryPointMethod = mainEntryMethod;
                    } else {
                        /*
                         * The resolved method is the application Java main invoked by the wrapper
                         * entry point.
                         */
                        applicationMainMethod = mainEntryMethod;
                        cEntryPointMethod = getMainEntryMethod(classLoader);
                    }

                    verifyMainEntryPoint(cEntryPointMethod);
                    mainEntryPoint = createMainEntryPoint(imageKind, cEntryPointMethod);
                }

                generator = createImageGenerator(classLoader, optionParser, mainEntryPoint, reporter);
                generator.run(entryPoints, applicationMainClass, applicationMainMethod, imageName, imageKind, SubstitutionProcessor.IDENTITY, optionParser.getRuntimeOptionNames(), timerCollection);
                buildOutcome = BuildOutcome.SUCCESSFUL;
            } finally {
                if (!buildOutcome.successful()) {
                    reporter.printUnsuccessfulInitializeEnd();
                }
            }
        } catch (InterruptImageBuilding e) {
            Optional<ExitStatus> exitStatus = e.getExitStatus();
            if (exitStatus.isPresent()) {
                if (exitStatus.get().equals(ExitStatus.REBUILD_AFTER_ANALYSIS)) {
                    buildOutcome = BuildOutcome.STOPPED;
                }
            }
            throw e;
        } catch (ParsingError e) {
            NativeImageGeneratorRunner.reportFatalError(e);
            return ExitStatus.BUILDER_ERROR.getValue();
        } catch (UserException | AnalysisError e) {
            reportUserError(e, parsedHostedOptions);
            return ExitStatus.BUILDER_ERROR.getValue();
        } catch (ParallelExecutionException pee) {
            boolean hasUserError = false;
            for (Throwable exception : pee.getExceptions()) {
                if (exception instanceof UserException) {
                    reportUserError(exception, parsedHostedOptions);
                    hasUserError = true;
                } else if (exception instanceof AnalysisError && !(exception instanceof ParsingError)) {
                    reportUserError(exception, parsedHostedOptions);
                    hasUserError = true;
                } else if (exception.getCause() instanceof UserException) {
                    reportUserError(exception.getCause(), parsedHostedOptions);
                    hasUserError = true;
                }
            }

            if (!hasUserError) {
                unhandledThrowable = pee;
            }
            return ExitStatus.BUILDER_ERROR.getValue();
        } catch (Throwable e) {
            unhandledThrowable = e;
            return ExitStatus.BUILDER_ERROR.getValue();
        } finally {
            reportEpilog(imageName, reporter, classLoader, buildOutcome, unhandledThrowable, parsedHostedOptions);
            NativeImageGenerator.clearSystemPropertiesForImage();
            ImageSingletonsSupportImpl.HostedManagement.clear();
        }
        return ExitStatus.OK.getValue();
    }

    protected void verifyMainEntryPoint(ResolvedJavaMethod mainEntryPoint) {
        AnnotationValue cEntryPoint = GuestAnnotationAccess.getAnnotationValue(mainEntryPoint, CEntryPoint.class);
        if (cEntryPoint == null) {
            throw UserError.abort("Entry point '%s' must have the '@%s' annotation", mainEntryPoint.format("%R %H.%n(%P)"), CEntryPoint.class.getSimpleName());
        }
    }

    private static void reportConflictingOptions(HostedOptionKey<Boolean> o1, HostedOptionKey<?> o2) {
        throw UserError.abort("Cannot pass both options: %s and %s", SubstrateOptionsParser.commandArgument(o1, "+"), SubstrateOptionsParser.commandArgument(o2, "+"));
    }

    protected void reportEpilog(String imageName, ProgressReporter reporter, ImageClassLoader classLoader, BuildOutcome buildOutcome, Throwable unhandledThrowable, OptionValues parsedHostedOptions) {
        reporter.printEpilog(Optional.ofNullable(imageName), Optional.ofNullable(generator), classLoader, buildOutcome, Optional.ofNullable(unhandledThrowable), parsedHostedOptions);
    }

    protected NativeImageGenerator createImageGenerator(ImageClassLoader classLoader, HostedOptionParser optionParser, MainEntryPoint mainEntryPoint,
                    ProgressReporter reporter) {
        return new NativeImageGenerator(classLoader, optionParser, mainEntryPoint, reporter);
    }

    protected MainEntryPoint createMainEntryPoint(NativeImageKind imageKind, ResolvedJavaMethod mainEntryMethod) {
        Signature sig = mainEntryMethod.getSignature();
        String expect = "(I%s)I".formatted(MetaUtil.toInternalName(CCharPointerPointer.class.getName()));
        String actual = sig.toMethodDescriptor();
        if (!actual.equals(expect)) {
            throw UserError.abort("Main entry point must have signature '%s', not '%s'.", expect, actual);
        }
        return new MainEntryPoint(mainEntryMethod, () -> CEntryPointData.create(mainEntryMethod, imageKind.mainEntryPointName));
    }

    /** Returns the Java launcher entry point in the guest context. */
    protected ResolvedJavaMethod getMainEntryMethod(@SuppressWarnings("unused") ImageClassLoader classLoader) throws NoSuchMethodException {
        GuestAccess access = GuestAccess.get();
        return access.lookupMethod(access.lookupType(JavaMainWrapper.class), "run", int.class, CCharPointerPointer.class);
    }

    public static boolean verifyValidJavaVersionAndPlatform() {
        if (!isValidArchitecture()) {
            reportToolUserError("Runs on AMD64, AArch64 and RISCV64 only. Detected architecture: " + ClassUtil.getUnqualifiedName(GuestAccess.get().getTarget().arch.getClass()));
        }
        if (!isValidOperatingSystem()) {
            reportToolUserError("Runs on Linux, Mac OS X and Windows only. Detected OS: " + System.getProperty("os.name"));
            return false;
        }

        return true;
    }

    public static void printCPUFeatures(Platform platform) {
        StringBuilder message = new StringBuilder();
        Architecture arch = ImageInfo.inImageRuntimeCode() ? GuestAccess.get().getTarget().arch : JVMCI.getRuntime().getHostJVMCIBackend().getTarget().arch;
        if (NativeImageGenerator.includedIn(platform, Platform.AMD64.class)) {
            message.append("All AMD64 CPUFeatures: ").append(Arrays.toString(AMD64.CPUFeature.values()));
            if (arch instanceof AMD64) {
                message.append(System.lineSeparator()).append("Host machine AMD64 CPUFeatures: ").append(((AMD64) arch).getFeatures().toString());
            }
        } else {
            assert NativeImageGenerator.includedIn(platform, Platform.AARCH64.class);
            message.append("All AArch64 CPUFeatures: ").append(Arrays.toString(AArch64.CPUFeature.values()));
            if (arch instanceof AArch64) {
                message.append(System.lineSeparator()).append("Host machine AArch64 CPUFeatures: ").append(((AArch64) arch).getFeatures().toString());
            }
        }
        System.out.println(message);
    }

    /**
     * Reports an unexpected error caused by a crash in the SVM image builder.
     *
     * @param e error to be reported.
     */
    protected static void reportFatalError(Throwable e) {
        System.out.print("Fatal error: ");
        e.printStackTrace(System.out);
    }

    /**
     * Reports an unexpected error caused by a crash in the SVM image builder.
     *
     * @param e error to be reported.
     * @param msg message to report.
     */
    protected static void reportFatalError(Throwable e, String msg) {
        System.out.print("Fatal error: " + msg);
        e.printStackTrace(System.out);
    }

    /**
     * Function for reporting all fatal errors in SVM.
     *
     * @param msg error message that is printed.
     */
    public static void reportUserError(String msg) {
        System.out.println("Error: " + msg);
    }

    /**
     * Function for reporting all fatal errors in SVM.
     *
     * @param e error message that is printed.
     * @param parsedHostedOptions
     */
    public static void reportUserError(Throwable e, OptionValues parsedHostedOptions) {
        reportUserException(e, parsedHostedOptions);
    }

    private static void reportUserException(Throwable e, OptionValues parsedHostedOptions) {
        if (e instanceof UserException ue) {
            for (String message : ue.getMessages()) {
                reportUserError(message);
            }
        } else {
            reportUserError(e.getMessage());
        }
        Throwable cause = e.getCause();
        if (cause != null) {
            System.out.print("Caused by: ");
            cause.printStackTrace(System.out);
        }
        if (parsedHostedOptions != null && NativeImageOptions.ReportExceptionStackTraces.getValue(parsedHostedOptions)) {
            System.out.print("Internal exception: ");
            e.printStackTrace(System.out);
        }
        System.out.flush();
    }

    public int build(ImageClassLoader imageClassLoader) {
        return buildImage(imageClassLoader);
    }
}
