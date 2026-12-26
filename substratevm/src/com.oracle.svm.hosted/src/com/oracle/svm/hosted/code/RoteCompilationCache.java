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
package com.oracle.svm.hosted.code;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.flow.PlatformGraphCache;
import com.oracle.graal.pointsto.reports.AnalysisReportsOptions;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.VMInspectionOptions;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.core.graal.code.SharedCompilationResult;
import com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.thread.RecurringCallbackSupport;
import com.oracle.svm.core.thread.SafepointCheckCounter;
import com.oracle.svm.core.threadlocal.VMThreadLocalOffsetProvider;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.hosted.FeatureHandler;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.SecurityServicesFeature;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.phases.ReduceImplicitExceptionStackTraceInformationPhase;
import com.oracle.svm.hosted.thread.VMThreadLocalCollector;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.option.MultiOptionValue;
import com.oracle.svm.util.HostModuleUtil;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.debug.DebugCloseable;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.graal.compiler.util.Digest;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Cache of unpatched AOT compilation results. Only explicit code archives may bind methods
 * from indexed dependencies. Class path and module path inputs never supply machine code.
 * A hit still goes through the ordinary reachability queue, linker, stack map encoder and
 * image writer. No pointer to the SDK or a JAR survives the build.
 */
final class RoteCompilationCache {
    private static final String FORMAT = "svm.rote.code.8";
    private static final String PROPERTY = "svm.roteCode";
    static final boolean DEPENDENCIES = Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphCache")) &&
                    Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY, "true")) &&
                    (GraalServices.getSavedProperty(PROPERTY + ".write") != null || GraalServices.getSavedProperty(PROPERTY + ".read") != null);
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_METHODS = 250000;
    private static final int FINGERPRINT_CHARS = 64;

    private final boolean trace = Boolean.getBoolean(PROPERTY + ".trace") || Boolean.getBoolean("svm.graphCache.trace");
    private final boolean verify = Boolean.getBoolean(PROPERTY + ".verify");
    private final boolean recording;
    private final Path output;
    private final Map<String, Entry> entries = new HashMap<>();
    private final Set<String> owners = new HashSet<>();
    private final Map<String, Entry> accepted = new ConcurrentHashMap<>();
    private Map<String, HostedMethod> symbols = Map.of();
    private final AtomicBoolean shown = new AtomicBoolean();
    private final LongAdder eligible = new LongAdder();
    private final LongAdder restored = new LongAdder();
    private final LongAdder matched = new LongAdder();
    private final LongAdder changed = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder installedBytes = new LongAdder();
    private final LongAdder slotLoads = new LongAdder();
    private final LongAdder methodReferences = new LongAdder();
    private final LongAdder arrayCopies = new LongAdder();
    private final LongAdder arrayCreations = new LongAdder();
    private final LongAdder sdkRoots = new LongAdder();
    private final LongAdder postCandidates = new LongAdder();
    private final LongAdder postEligible = new LongAdder();
    private final LongAdder postVerified = new LongAdder();
    private final LongAdder postReused = new LongAdder();
    private final LongAdder dependencyMatches = new LongAdder();
    private final LongAdder dependencyRestores = new LongAdder();
    private final Predicate<ResolvedJavaMethod> reduceExceptions = ReduceImplicitExceptionStackTraceInformationPhase.reductionPolicy();
    private final String configuration;
    private final RoteHeapPaths paths;

    // The last two flags describe this recording. On read, derive provenance and the
    // compilation stage from the live graph, never from the archive.
    record Entry(String input, byte[] data, boolean dependency, boolean postInline) {
    }

    private static String owner(String name) {
        int separator = name.indexOf('.');
        return separator < 0 ? name : name.substring(0, separator);
    }

    /**
     * Index existing original methods by owner without building a descriptor string for every
     * method in the image. A call or frame can refer to a method absent from the archive, so
     * retain all owners and resolve complete keys on first use. Group by name across class
     * loaders and remove ambiguous keys before publishing any binding.
     */
    private static final class MethodSymbols extends AbstractMap<String, HostedMethod> {
        private final Map<String, List<HostedMethod>> groups = new HashMap<>();
        private final Map<String, Map<String, HostedMethod>> resolved = new ConcurrentHashMap<>();

        MethodSymbols(HostedUniverse universe) {
            var ambiguous = new HashSet<String>();
            for (HostedMethod method : universe.getMethods()) {
                if (method.isOriginalMethod()) {
                    String name = owner(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()));
                    var methods = groups.computeIfAbsent(name, _ -> new ArrayList<>(4));
                    if (DEPENDENCIES && !methods.isEmpty() && !methods.getFirst().getDeclaringClass().equals(method.getDeclaringClass())) {
                        ambiguous.add(name);
                    }
                    methods.add(method);
                    if (DEPENDENCIES) {
                        var target = method.getMethodVariant(SubstrateCompilationDirectives.DEOPT_TARGET_METHOD);
                        if (target != null) {
                            methods.add(target);
                        }
                    }
                }
            }
            ambiguous.forEach(groups::remove);
        }

        private Map<String, HostedMethod> resolve(String name) {
            var methods = new HashMap<String, HostedMethod>();
            var ambiguous = new HashSet<String>();
            for (var method : groups.get(name)) {
                String key = RoteCompilationResult.key(method);
                if (methods.putIfAbsent(key, method) != null) {
                    ambiguous.add(key);
                }
            }
            ambiguous.forEach(methods::remove);
            return Map.copyOf(methods);
        }

        @Override
        public HostedMethod get(Object key) {
            if (!(key instanceof String symbol)) {
                return null;
            }
            String name = owner(symbol);
            return groups.containsKey(name) ? resolved.computeIfAbsent(name, this::resolve).get(symbol) : null;
        }

        @Override
        public Set<Map.Entry<String, HostedMethod>> entrySet() {
            return groups.keySet().stream().flatMap(name -> resolved.computeIfAbsent(name, this::resolve).entrySet().stream()).collect(Collectors.toUnmodifiableSet());
        }
    }

    private RoteCompilationCache(Path output, boolean recording, String features, HostedUniverse universe) {
        paths = new RoteHeapPaths(universe);
        this.output = output;
        this.recording = recording;
        configuration = configuration() + "/" + features;
    }

    static boolean supportsCodeArchives() {
        return !ImageLayerBuildingSupport.buildingImageLayer() && SubstrateOptions.useLIRBackend() && !SubstrateOptions.useBitcodeBackend() && BOLTLayout.current() == null;
    }

    static RoteCompilationCache open(HostedUniverse universe, FeatureHandler featureHandler) {
        String write = System.getProperty(PROPERTY + ".write");
        String read = System.getProperty(PROPERTY + ".read");
        boolean explicit = write != null || read != null;
        if (!Boolean.parseBoolean(System.getProperty(PROPERTY, System.getProperty("svm.graphCache", Boolean.toString(explicit)))) || !supportsCodeArchives()) {
            return null;
        }
        Path home = Path.of(System.getProperty("java.home"));
        String profile = SVMHost.compilationProfile();
        String opt = SubstrateOptions.Optimize.getValue();
        String frame = SubstrateOptions.PreserveFramePointer.getValue() ? "-fp" : "";
        if (!explicit && profile.equals("-truffle") && !frame.isEmpty() && VMInspectionOptions.EnableMonitoringFeatures.getValue().values().contains("jfr")) {
            // The monitored embedding profile has different thread offsets and runtime CPU
            // checks. This only selects a candidate. The target and method keys must still match.
            frame += "-monitored";
        }
        Path archive = read == null ? home.resolve("lib/svm/rote/code-O" + opt + profile + frame + ".bin") : Path.of(read);
        if (!explicit && !Files.isRegularFile(archive)) {
            return null;
        }
        try {
            // Use the same ordered registrations as NativeImageGenerator's Graal phases,
            // plugins, foreign calls and lowerings. Application compiler extensions are
            // outside the SDK index. Public reachability features still run for every image.
            List<String> features = new ArrayList<>();
            featureHandler.forEachGraalFeature(feature -> {
                String name = HostModuleUtil.hostedBuilderClassName(feature.getClass(), home);
                if (name == null) {
                    throw new IllegalArgumentException("Compiler extension outside the SDK: " + feature.getClass().getName());
                }
                features.add(name);
            });
            String registrationOrder = Digest.digest(String.join("\0", features));
            RoteCompilationCache cache = new RoteCompilationCache(write == null ? null : Path.of(write), write != null && read == null, registrationOrder, universe);
            if (cache.recording) {
                if (DEPENDENCIES) {
                    cache.symbols = new MethodSymbols(universe);
                }
                return cache;
            }
            if (write != null && !cache.verify) {
                throw new IllegalArgumentException("Reading and writing a code archive requires verification");
            }
            if (!explicit) {
                PlatformGraphCache.validateInstalledArchive(home, archive);
            }
            cache.load(archive);
            cache.symbols = new MethodSymbols(universe);
            return cache;
        } catch (IOException | IllegalArgumentException e) {
            if (explicit) {
                throw new IllegalStateException("Cannot verify SDK machine code", e);
            }
            if (Boolean.getBoolean(PROPERTY + ".trace") || Boolean.getBoolean("svm.graphCache.trace")) {
                System.out.println("Rote code archive ignored (" + e.getMessage() + ")");
            }
            return null;
        }
    }

    private static String configuration() {
        var target = SubstrateTarget.singleton();
        var layout = ObjectLayout.singleton();
        var registers = ReservedRegisters.singleton();
        var compression = ImageSingletons.lookup(CompressEncoding.class);
        var header = Heap.getHeap().getObjectHeader();
        var arrayBases = new StringBuilder();
        for (JavaKind kind : JavaKind.values()) {
            if (kind != JavaKind.Void && kind != JavaKind.Illegal) {
                arrayBases.append('/').append(ObjectLayoutCompilerSupport.getArrayBaseOffset(layout, kind));
            }
        }
        // The backend emits these displacements after graph encoding.
        var threadData = new TreeMap<String, String>();
        for (var info : ImageSingletons.lookup(VMThreadLocalCollector.class).getSortedThreadLocalInfos()) {
            if (info.name.startsWith("ThreadLocalAllocation.") || info.name.startsWith("ShenandoahHeap.") || info.name.startsWith("G1Heap.") ||
                            info.name.startsWith("ContinuationShadowStack.") || info.name.startsWith("DeoptReturnStack.")) {
                threadData.put(info.name, info.offset + ":" + info.sizeInBytes);
            }
        }
        return Runtime.version() + "/" + System.getProperty("os.name") + "/" + target.arch.getName() + "/" + target.arch.getFeatures() +
                        "/" + target.getRuntimeCheckedCPUFeatures() + "/" + target.stackAlignment + "/" + target.implicitNullCheckLimit +
                        "/" + SubstrateOptions.optimizationLevel() + "/" + SubstrateOptions.SupportedGCs.getValue().values() + "/" + ShenandoahOptions.getGCMode() +
                        "/" + SubstrateOptions.SpawnIsolates.getValue() + "/" + SubstrateOptions.PreserveFramePointer.getValue() +
                        "/" + SubstrateOptions.StackOverflowCheckInPrologue.getValue() + "/" + SubstrateOptions.SafepointCheckInEpilogue.getValue() +
                        "/" + layout.getReferenceSize() + "/" + layout.getAlignment() + "/" + layout.getArrayLengthOffset() + "/" + layout.getFirstFieldOffset() +
                        // Profiling the builder can enable recurring callbacks via JFR without
                        // changing the method options. This changes the safepoint poll instruction.
                        "/" + VMThreadLocalOffsetProvider.getOffset(StackOverflowCheckImpl.stackBoundaryTL) + "/" + SafepointCheckCounter.getThreadLocalOffset() +
                        "/" + RecurringCallbackSupport.isEnabled() +
                        // Hub reads and materialized virtual allocations embed these values.
                        "/" + header.getReservedHubBitsMask() + "/" + header.constantHeaderSize() +
                        "/" + compression.getBase() + "/" + compression.getShift() + "/" + target.isMP + "/" + layout.getHubOffset() + "/" + layout.getHubSize() + arrayBases +
                        "/" + registers.getFrameRegister() + "/" + registers.getHeapBaseRegister() + "/" + registers.getCodeBaseRegister() + "/" + registers.getThreadRegister() +
                        "/" + SubstrateOptions.useClosedTypeWorldHubLayout() + "/" + ContinuationShadowStack.enabled() + "/" + SubstrateControlFlowIntegrity.enabled() +
                        "/" + SubstrateControlFlowIntegrity.singleton().getCFIMode() + "/" + SubstrateControlFlowIntegrity.useShadowStack() + "/" + threadData +
                        "/" + SubstrateOptions.useRelativeCodePointers() + "/" + SubstrateOptions.useCompressedReferences() +
                        "/" + RuntimeClassLoading.isSupported() + "/" + SVMHost.compilationProfile();
    }

    private static String scalar(Object value) {
        if (value instanceof Enum<?> choice) {
            return choice.name();
        }
        if (value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long || value instanceof Double || value instanceof Float) {
            return value.toString();
        }
        return null;
    }

    static String options(OptionValues options) {
        // Exclude resource packaging, reporting, link paths and settings already bound to
        // effective values by configuration() or prepare(). Keep compiler options including
        // method-specific overrides. Unknown values and profiles must miss.
        var values = new TreeMap<String, String>();
        var cursor = options.getMap().getEntries();
        while (cursor.advance()) {
            var key = cursor.getKey();
            if (key == FeatureHandler.Options.Features) {
                // The effective compiler features are already part of the target key.
                continue;
            }
            if (key == AnalysisReportsOptions.PrintMethodFlowProfile) {
                // This report observes compile tasks, including reuse. It supplies no profile
                // data to the compiler. Keep rejecting unknown profiles and PGO inputs below.
                continue;
            }
            if (key == SubstrateOptions.SharedArenaSupport && Boolean.TRUE.equals(cursor.getValue()) &&
                            SubstrateOptions.SharedArenaSupport.getDefaultValue() && SubstrateOptions.supportsSharedArenasByDefault()) {
                // GraalPy explicitly enables the native target's default. Keep overrides on
                // other platforms, explicit disabling and the foreign API setting distinct.
                continue;
            }
            if (key == SecurityServicesFeature.Options.AdditionalSecurityProviders) {
                // Provider discovery and registration always run for the current application.
                // Only methods with matching hosted graphs and bindings can be restored.
                continue;
            }
            if (key == SubstrateOptions.VMContinuationsWithRuntimeCompilation) {
                // Runtime compiler profiles verify both settings before installation. The
                // shadow stack, thread offsets and method graph must still match exactly.
                continue;
            }
            String name = key.getName();
            switch (name) {
                // Library builds change roots, JNI registration and linking. The shared-library
                // restriction on method dispatch checks on Darwin only affects indirect calls.
                // Both indirect calls and entry points are ineligible. Folded library options
                // must still match in the hosted graph. Bind addresses in the current image.
                case "SharedLibrary", "StaticLibrary", "GenerateBuildArtifactsFile", "IncludeSBOM", "Color", "CheckToolchain",
                                "UnlockExperimentalVMOptions", "ImageBuildID", "Name", "Path", "Class", "Method", "NumberOfThreads", "DriverWarningsCount", "BuildOutputJSONFile",
                                "CompilationNoProgressPeriod", "IncludeResourceBundles", "CLibraryPath", "ReachabilityMetadataResources",
                                "ReflectionConfigurationResources", "ResourceConfigurationResources", "TempDirectory", "GenerateEmbeddedResourcesFile",
                                "AbortOnTypeReachable", "AbortOnMethodReachable", "CopyLanguageResources", "IncludeLanguageResources", "ThrowLinkAtBuildTimeIOExceptions",
                                "AddExports", "AddOpens", "ReportUnsupportedElementsAtRuntime", "ReportExceptionStackTraces",
                                "ExcludeResources", "IncludeResources", "NativeLinkerOption", "NativeCompilerOptions", "CCompilerOption", "CCompilerPath",
                                "LinkAtBuildTime", "DeleteLocalSymbols", "BuildReport", "BuildOutputColor", "DiagnosticsMode" -> {
                    continue;
                }
                // These inputs select registrations, resources and validation during image
                // building. Always process them for the current application.
                case "ConfigurationFileDirectories", "EnableNativeAccess", "EnableURLProtocols",
                                "IncludeLocales", "ServiceLoaderFeatureExcludeServiceProviders", "TruffleCheckPreinitializedFiles" -> {
                    continue;
                }
                // Class initialization decisions are bound per type in the compilation graph.
                // The runtime compilation limit only constrains how many methods may be registered.
                case "ClassInitialization", "MaxRuntimeCompileMethods", "EnforceMaxRuntimeCompileMethods",
                                "SupportedGCs", "RuntimeClassLoading", "GraalJITCompileAtRuntime", "PreserveFramePointer", "RelativeCodePointers",
                                "UseCompressedReferences", "UseCompressedReferenceShift", "SpawnIsolates", "MicroArchitecture",
                                "ReduceImplicitExceptionStackTraceInformation", "ReduceImplicitExceptionStackTraceInformationIncludes",
                                "ReduceImplicitExceptionStackTraceInformationExcludes" -> {
                    continue;
                }
                default -> {
                    if (name.contains("PGO") || name.contains("Profile")) {
                        return null;
                    }
                }
            }
            Object value = cursor.getValue();
            String text;
            if (value instanceof MultiOptionValue<?> multi) {
                StringBuilder builder = new StringBuilder();
                for (Object v : multi.values()) {
                    String s = scalar(v);
                    if (s == null) {
                        return null;
                    }
                    builder.append(s.length()).append(':').append(s);
                }
                text = builder.toString();
            } else {
                text = scalar(value);
                if (text == null) {
                    return null;
                }
            }
            if (values.put(name, text.length() + ":" + text) != null) {
                return null;
            }
        }
        return values.toString();
    }

    private enum Stage {
        ORIGINAL("code"),
        PRIORITY("code_post_inline"),
        TRUFFLE("code_post_host_inline");

        final String recorded;
        final String verified;
        final String reused;
        final String ineligible;

        Stage(String prefix) {
            this.recorded = prefix + "_record";
            this.verified = prefix + "_verify";
            this.reused = prefix + "_reused";
            this.ineligible = prefix + "_ineligible";
        }
    }

    final class Request {
        private final HostedMethod method;
        private final String key;
        private final String input;
        private final Entry previous;
        private final boolean dependency;
        private final CompilationProfile.Sample sample;
        private final Stage stage;
        private final CompilationGraphFingerprint.Bindings bindings;
        private final long identityHashQueries;
        private final long typeCheckQueries;
        private boolean decoded;

        Request(HostedMethod method, String key, String input, Entry previous, boolean dependency, CompilationProfile.Sample sample, Stage stage,
                        CompilationGraphFingerprint.Bindings bindings) {
            this.method = method;
            this.key = key;
            this.input = input;
            this.previous = previous;
            this.dependency = dependency;
            this.sample = sample;
            this.stage = stage;
            this.bindings = bindings;
            this.typeCheckQueries = bindings.dynamicSubtype ? HostedConstantReflectionProvider.typeCheckQueries() : 0;
            this.identityHashQueries = bindings.identityHashes.isEmpty() ? 0 : HostedConstantReflectionProvider.identityHashQueries();
        }

        DebugCloseable observeFieldReads() {
            return bindings.heapObjects.observeFieldReads();
        }

        boolean restore(CompilationResult result) {
            if (previous == null) {
                return false;
            }
            if (!(result instanceof SharedCompilationResult shared)) {
                outcome(sample, "code_unsupported");
                return false;
            }
            try {
                RoteCompilationResult.decode(method, shared, previous.data, symbols, bindings);
                decoded = true;
                if (verify) {
                    // Discard this result. The queue now compiles the graph independently.
                    return false;
                }
                if (stage != Stage.ORIGINAL) {
                    postReused.increment();
                }
                outcome(sample, method.isDeoptTarget() ? "code_deopt_reused" : stage.reused);
                restored.increment();
                if (trace) {
                    // Count restored methods. A single result can exercise several bindings.
                    if (!bindings.methodLoads.isEmpty()) {
                        slotLoads.increment();
                    }
                    if (bindings.methodRelocation) {
                        methodReferences.increment();
                    }
                    if (bindings.copies != null) {
                        arrayCopies.increment();
                    }
                    if (bindings.copyOf) {
                        arrayCreations.increment();
                    }
                    if (bindings.heapObjects.hasSDKRoot()) {
                        sdkRoots.increment();
                    }
                }
                if (dependency) {
                    dependencyRestores.increment();
                }
                installedBytes.add(result.getTargetCodeSize());
                return true;
            } catch (IOException | IllegalArgumentException e) {
                outcome(sample, "code_decode");
                rejected.increment();
                return false;
            }
        }

        void capture(CompilationResult result) {
            if (previous != null && (!verify || !decoded)) {
                return;
            }
            // A late constant fold could bake a value from mutable state into the code.
            // The key identifies the object, but deliberately excludes its contents.
            if (bindings.heapObjects.readSymbolicField()) {
                outcome(sample, "code_heap_fold");
                rejected.increment();
                return;
            }
            // A dynamic subtype check can become a static check after unrolling. Its numeric
            // predicate was absent from the graph at the checkpoint. Exact tests compare
            // identities, so any resulting hub constant still requires a dictionary entry.
            if (bindings.dynamicSubtype && typeCheckQueries != HostedConstantReflectionProvider.typeCheckQueries()) {
                outcome(sample, "code_dynamic_fold");
                rejected.increment();
                return;
            }
            // Canonicalization can expose a class literal or an image object through a phi
            // after the checkpoint. Its identity hash is an unpatchable immediate in the code.
            if (!bindings.identityHashes.isEmpty() && identityHashQueries != HostedConstantReflectionProvider.identityHashQueries()) {
                outcome(sample, "code_identity_fold");
                rejected.increment();
                return;
            }
            try {
                byte[] bytes = RoteCompilationResult.encode(method, result, bindings);
                if (previous != null) {
                    if (!Arrays.equals(previous.data, bytes)) {
                        // Configuration and graph misses can precede verification. Keep
                        // differences in independently generated code visible in the trace.
                        changed.increment();
                        outcome(sample, "code_changed");
                        if (trace && changed.sum() <= 5) {
                            System.out.println("Rote compilation changed " + key);
                        }
                        rejected.increment();
                        return;
                    }
                    matched.increment();
                    if (dependency) {
                        dependencyMatches.increment();
                    }
                }
                if (bytes != null) {
                    accepted.put(key, new Entry(input, bytes, dependency, stage != Stage.ORIGINAL));
                    if (stage != Stage.ORIGINAL && previous != null) {
                        postVerified.increment();
                    }
                    if (method.isDeoptTarget()) {
                        outcome(sample, previous == null ? "code_deopt_record" : "code_deopt_verify");
                    } else {
                        outcome(sample, previous == null ? stage.recorded : stage.verified);
                    }
                } else {
                    outcome(sample, "code_unsupported");
                }
            } catch (IOException e) {
                outcome(sample, "code_unsupported");
                rejected.increment();
            }
        }
    }

    private static void outcome(CompilationProfile.Sample sample, String value) {
        if (sample != null) {
            sample.outcome(value);
        }
    }

    private String optionSuffix(HostedMethod method, StructuredGraph graph) {
        // CompileQueue can create distinct OptionValues for each method. Do not retain them.
        String values = options(graph.getOptions());
        return values == null || values.length() > 16000 ? null : (reduceExceptions.test(method) ? "+" : "-") + values;
    }

    Request prepare(HostedMethod method, StructuredGraph graph, CompilationProfile.Sample sample, RoteInliningContext inlining, Providers providers) {
        String key = null;
        Entry prior = null;
        if (!recording) {
            if (!owners.contains(owner(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass())))) {
                outcome(sample, "code_no_entry");
                return null;
            }
            key = RoteCompilationResult.key(method);
            prior = entries.get(key);
            if (prior == null) {
                outcome(sample, "code_no_entry");
                return null;
            }
            // Check the entire suffix before constructing a graph encoder or resolving symbols.
            String suffix = optionSuffix(method, graph);
            if (suffix == null || prior.input.length() != FINGERPRINT_CHARS + suffix.length() || !prior.input.endsWith(suffix)) {
                if (trace && shown.compareAndSet(false, true)) {
                    System.out.printf("Rote code miss %s graph=skipped options=false%n", key);
                }
                outcome(sample, "code_options");
                rejected.increment();
                return null;
            }
        }
        boolean dependency = false;
        if (DEPENDENCIES) {
            String origin = CompilationGraphFingerprint.origin(method.getDeclaringClass());
            if (origin == null) {
                outcome(sample, "code_missing_artifact");
                return null;
            }
            dependency = origin.startsWith("jar/");
        }
        if (!recording && !method.equals(symbols.get(key))) {
            outcome(sample, "code_symbols");
            return null;
        }
        long prefixStart = inlining == null || sample == null ? 0 : sample.now();
        var callees = inlining == null ? null : inlining.runPrefix(graph);
        if (inlining != null && sample != null) {
            sample.prefixSince(prefixStart);
        }
        boolean postInline = callees != null;
        Stage stage = Stage.ORIGINAL;
        if (postInline) {
            stage = inlining.hasHostCallee() ? Stage.TRUFFLE : Stage.PRIORITY;
            postCandidates.increment();
            // Only accept known targets, even if an earlier expansion has eliminated the
            // invocation. Ambiguous class loaders must miss.
            if (recording && !dependency && !method.equals(symbols.get(RoteCompilationResult.key(method)))) {
                outcome(sample, "code_post_inline_unbound");
                return null;
            }
            for (HostedMethod target : callees) {
                if (!target.equals(symbols.get(RoteCompilationResult.key(target)))) {
                    outcome(sample, "code_post_inline_unbound");
                    return null;
                }
            }
        }
        var bindings = new CompilationGraphFingerprint.Bindings(providers, paths);
        bindings.hasRemainingInliner = method.isDeoptTarget() && (inlining == null || inlining.hasInliner());
        var fingerprint = CompilationGraphFingerprint.compute(method, graph, callees, bindings);
        if (fingerprint.bytes() == null) {
            if (sample != null) {
                sample.outcome(fingerprint.rejection() == null ? stage.ineligible : stage.ineligible + "/" + fingerprint.rejection());
            }
            return null;
        }
        if (postInline) {
            postEligible.increment();
        }
        eligible.increment();
        if (prior == null) {
            assert recording;
            key = RoteCompilationResult.key(method);
            if (dependency && !method.equals(symbols.get(key))) {
                outcome(sample, "code_symbols");
                return null;
            }
            String suffix = optionSuffix(method, graph);
            if (suffix == null) {
                outcome(sample, "code_options");
                return null;
            }
            return new Request(method, key, HexFormat.of().formatHex(fingerprint.bytes()) + suffix, null, dependency, sample, stage, bindings);
        }
        String digest = HexFormat.of().formatHex(fingerprint.bytes());
        if (digest.length() != FINGERPRINT_CHARS || !prior.input.startsWith(digest)) {
            if (trace && shown.compareAndSet(false, true)) {
                System.out.printf("Rote code miss %s graph=false options=true%n", key);
            }
            outcome(sample, "code_graph");
            rejected.increment();
            return null;
        }
        return new Request(method, key, prior.input, prior, dependency, sample, stage, bindings);
    }

    private void load(Path archive) throws IOException {
        if (Files.size(archive) > MAX_BYTES) {
            throw new IOException("Oversized code archive");
        }
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            if (!FORMAT.equals(in.readUTF())) {
                throw new IOException("Incompatible SDK machine code format");
            }
            String expected = in.readUTF();
            if (!configuration.equals(expected)) {
                if (Boolean.getBoolean(PROPERTY + ".explain")) {
                    System.out.printf("Rote target mismatch%nrecorded %s%ncurrent  %s%n", expected, configuration);
                }
                throw new IOException("Incompatible SDK machine code target");
            }
            int count = in.readInt();
            if (count < 1 || count > MAX_METHODS) {
                throw new IOException("Invalid code archive length");
            }
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                String input = in.readUTF();
                int length = in.readInt();
                if (length < 1 || length > 1024 * 1024) {
                    throw new IOException("Invalid compilation length");
                }
                byte[] bytes = in.readNBytes(length);
                // Determine provenance from the live graph, never from an archive flag.
                if (bytes.length != length || entries.put(key, new Entry(input, bytes, false, false)) != null) {
                    throw new IOException("Invalid SDK method");
                }
                owners.add(owner(key));
            }
            if (in.read() != -1) {
                throw new IOException("Trailing bytes in code archive");
            }
        }
    }

    private static void writeEntryHeader(DataOutputStream out, String key, Entry entry) throws IOException {
        out.writeUTF(key);
        out.writeUTF(entry.input);
        out.writeInt(entry.data.length);
    }

    /**
     * Fit an explicit dependency recording to the reader's limits. Prefer the requested JARs,
     * then fill remaining space with SDK methods. Sorted keys make selection independent of
     * compiler task order. Measure the exact modified UTF size without copying machine code.
     */
    static void limitEntries(TreeMap<String, Entry> methods, int bytes, int slots) throws IOException {
        var metadata = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(metadata)) {
            for (boolean dependency : new boolean[]{true, false}) {
                var iterator = methods.entrySet().iterator();
                while (iterator.hasNext()) {
                    var item = iterator.next();
                    var entry = item.getValue();
                    if (entry.dependency != dependency) {
                        continue;
                    }
                    metadata.reset();
                    try {
                        writeEntryHeader(out, item.getKey(), entry);
                    } catch (UTFDataFormatException oversized) {
                        iterator.remove();
                        continue;
                    }
                    int length = metadata.size() + entry.data.length;
                    if (slots == 0 || length > bytes) {
                        iterator.remove();
                    } else {
                        bytes -= length;
                        slots--;
                    }
                }
            }
        }
    }

    void finish() {
        Map<String, Entry> published = accepted;
        if (output != null) {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
                out.writeUTF(FORMAT);
                out.writeUTF(configuration);
                var sorted = new TreeMap<>(accepted);
                if (recording && DEPENDENCIES && sorted.values().stream().anyMatch(Entry::dependency)) {
                    limitEntries(sorted, MAX_BYTES - out.size() - Integer.BYTES, MAX_METHODS);
                    if (sorted.size() < accepted.size()) {
                        System.out.printf("Rote code archive limit omitted %d methods%n", accepted.size() - sorted.size());
                    }
                }
                published = sorted;
                out.writeInt(sorted.size());
                for (var entry : sorted.entrySet()) {
                    writeEntryHeader(out, entry.getKey(), entry.getValue());
                    out.write(entry.getValue().data);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (trace || verify || recording) {
            System.out.printf("Rote machine code entries=%d eligible=%d captured=%d verified=%d reused=%d bytes=%d rejected=%d changed=%d%n",
                            entries.size(), eligible.sum(), published.size(), matched.sum(), restored.sum(), installedBytes.sum(), rejected.sum(), changed.sum());
            if (DEPENDENCIES) {
                if (trace) {
                    System.out.printf("Rote restored bindings method_load=%d method_reference=%d arraycopy=%d copy_of=%d sdk_root=%d%n",
                                    slotLoads.sum(), methodReferences.sum(), arrayCopies.sum(), arrayCreations.sum(), sdkRoots.sum());
                }
                long postCaptured = published.values().stream().filter(Entry::postInline).count();
                System.out.printf("Rote post-inlining candidates=%d eligible=%d captured=%d verified=%d reused=%d%n",
                                postCandidates.sum(), postEligible.sum(), postCaptured, postVerified.sum(), postReused.sum());
                long captured = published.values().stream().filter(Entry::dependency).count();
                System.out.printf("Rote dependency code captured=%d verified=%d reused=%d%n", captured, dependencyMatches.sum(), dependencyRestores.sum());
            }
        }
        CompilationGraphFingerprint.report();
        owners.clear();
        symbols = Map.of();
        accepted.clear();
        entries.clear();
    }
}
