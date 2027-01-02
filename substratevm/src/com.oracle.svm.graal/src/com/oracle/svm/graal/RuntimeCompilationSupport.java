/*
 * Copyright (c) 2015, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.graal;

import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature.BeforeHeapLayoutAccess;
import org.graalvm.nativeimage.hosted.Feature.FeatureAccess;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.core.compress.CompressedBlob;
import com.oracle.svm.core.compress.HeapBlobProfile;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.hosted.compress.BlobCompressor;
import com.oracle.svm.hosted.compress.OutlinedDataFeature;
import com.oracle.svm.shared.BuildPhaseProvider.AfterAnalysis;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.code.SubstrateBackendFactory;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SharedRuntimeMethod;
import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.guest.staging.core.heap.UnknownPrimitiveField;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.ApplicationLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.SubstrateUtil;

import jdk.graal.compiler.core.CompilationWrapper.ExceptionAction;
import jdk.graal.compiler.core.common.CompilationIdentifier;
import jdk.graal.compiler.core.common.PermanentBailoutException;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.debug.DebugContext.Builder;
import jdk.graal.compiler.debug.DebugContext.Description;
import jdk.graal.compiler.debug.DiagnosticsOutputDirectory;
import jdk.graal.compiler.debug.GlobalMetrics;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.lir.phases.LIRSuites;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.graphbuilderconf.InlineInvokePlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.FloatingGuardPhase;
import jdk.graal.compiler.phases.Speculative;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.PEGraphDecoder;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Holds data that is pre-computed during native image generation and accessed at run time during a
 * multi-tier based runtime compilation system.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = ApplicationLayerOnly.class)
public class RuntimeCompilationSupport {

    /** The application class initializer must not link the builder's heap scanner. */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static final class HostedScan {
        static final ScanReason REASON = new OtherReason("Manual rescan of Graal objects triggered from " + RuntimeCompilationSupport.class);
    }

    private RuntimeConfiguration runtimeConfig;

    private Suites fullOptimizationSuites;
    private Suites suitesWithoutSpeculation;
    private Suites suitesWithExplicitExceptions;

    private LIRSuites lirSuites;
    private Suites firstTierSuites;
    private LIRSuites firstTierLirSuites;
    private Providers firstTierProviders;

    private InvocationPlugins invocationPlugins;

    /*
     * The following four fields are set late in the image build process. To ensure their values are
     * not prematurely constant folded we must mark them as unknown fields.
     */

    @UnknownObjectField(availability = AfterAnalysis.class) private SubstrateMethod[] methodsToCompile;
    @UnknownObjectField(availability = AfterAnalysis.class) private byte[] graphEncoding;
    /**
     * The encoded graphs compressed in method-aligned chunks; when non-null, {@link #graphEncoding}
     * is null. Only active decoders need to keep their inflated chunks alive.
     */
    @UnknownObjectField(availability = AfterAnalysis.class, canBeNull = true) private CompressedBlob compressedGraphEncoding;
    private GraphChunk[] inflatedGraphChunks;
    @UnknownObjectField(availability = AfterAnalysis.class) private Object[] graphObjects;
    @UnknownObjectField(availability = AfterAnalysis.class) private NodeClassMap graphNodeTypes;
    @UnknownPrimitiveField(availability = AfterAnalysis.class) private int graphNodeTypesSize;

    protected Function<Providers, SubstrateBackend> runtimeBackendProvider;

    protected final GlobalMetrics metricValues = new GlobalMetrics();
    protected final DiagnosticsOutputDirectory outputDirectory = new DiagnosticsOutputDirectory(RuntimeOptionValues.singleton().get());
    /** Whether a debug context collected metrics into {@link #metricValues}. */
    volatile boolean metricsCollected;
    /** Whether {@link #outputDirectory} was handed out, so that it may have been created. */
    volatile boolean outputDirectoryUsed;
    protected final Map<ExceptionAction, Integer> compilationProblemsPerAction = new EnumMap<>(ExceptionAction.class);

    public DebugContext openDebugContext(OptionValues options, CompilationIdentifier compilationId, Object compilable, PrintStream logStream) {
        return openDebugContext(options, new Description(compilable, compilationId.toString(CompilationIdentifier.Verbosity.ID)), logStream);
    }

    public DebugContext openDebugContext(OptionValues options, Description description, PrintStream logStream) {
        DebugContext debug = new Builder(options, runtimeConfig.getDebugHandlersFactories()).globalMetrics(metricValues).description(description).logStream(logStream).build();
        if (debug.areMetricsEnabled()) {
            metricsCollected = true;
        }
        return debug;
    }

    public DiagnosticsOutputDirectory getDebugOutputDirectory() {
        outputDirectoryUsed = true;
        return outputDirectory;
    }

    public Map<ExceptionAction, Integer> getCompilationProblemsPerAction() {
        return compilationProblemsPerAction;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public RuntimeCompilationSupport() {
        /* By default the backend configuration is the same as for the native image. */
        runtimeBackendProvider = SubstrateBackendFactory.get()::newBackend;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public RuntimeCompilationSupport(RuntimeConfiguration runtimeConfig) {
        this.runtimeConfig = runtimeConfig;
        this.firstTierProviders = runtimeConfig.getBackendForNormalMethod().getProviders();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static void setRuntimeConfig(RuntimeConfiguration runtimeConfig, Suites suites, LIRSuites lirSuites, Suites firstTierSuites, LIRSuites firstTierLirSuites,
                    InvocationPlugins invocationPlugins) {
        RuntimeCompilationSupport support = forImageBuild();
        support.runtimeConfig = runtimeConfig;
        support.firstTierProviders = runtimeConfig.getBackendForNormalMethod().getProviders();
        support.installSuites(suites, lirSuites, firstTierSuites, firstTierLirSuites);
        support.invocationPlugins = invocationPlugins;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void installSuites(Suites suites, LIRSuites lir, Suites firstTier, LIRSuites firstTierLir) {
        fullOptimizationSuites = suites;
        suitesWithoutSpeculation = getWithoutSpeculative(suites);
        suitesWithExplicitExceptions = getWithExplicitExceptions(suites);
        lirSuites = lir;
        firstTierSuites = firstTier;
        firstTierLirSuites = firstTierLir;
    }

    private static Suites getWithoutSpeculative(Suites s) {
        Suites effectiveSuites = s.copy();
        effectiveSuites.getHighTier().removeSubTypePhases(Speculative.class);
        effectiveSuites.getMidTier().removeSubTypePhases(Speculative.class);
        effectiveSuites.getLowTier().removeSubTypePhases(Speculative.class);
        return effectiveSuites;
    }

    private static Suites getWithExplicitExceptions(Suites s) {
        Suites effectiveSuites = s.copy();
        effectiveSuites.getHighTier().removeSubTypePhases(FloatingGuardPhase.class);
        effectiveSuites.getMidTier().removeSubTypePhases(FloatingGuardPhase.class);
        effectiveSuites.getLowTier().removeSubTypePhases(FloatingGuardPhase.class);
        effectiveSuites.getHighTier().removeSubTypePhases(Speculative.class);
        effectiveSuites.getMidTier().removeSubTypePhases(Speculative.class);
        effectiveSuites.getLowTier().removeSubTypePhases(Speculative.class);
        return effectiveSuites;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static boolean setMethodsToCompile(DuringAnalysisAccessImpl config, SubstrateMethod[] methodsToCompile) {
        boolean result = false;
        RuntimeCompilationSupport support = forImageBuild();
        if (!Arrays.equals(support.methodsToCompile, methodsToCompile)) {
            support.methodsToCompile = methodsToCompile;
            RuntimeCompilationSupport.rescan(config, methodsToCompile);
            result = true;
        }
        return result;
    }

    public static Suites getFullOptSuites() {
        return get().fullOptimizationSuites;
    }

    public static Suites getWithoutSpeculativeSuites() {
        return get().suitesWithoutSpeculation;
    }

    public static Suites getExplicitExceptionSuites() {
        return get().suitesWithExplicitExceptions;
    }

    public static Suites getMatchingSuitesForGraph(StructuredGraph graph) {
        Suites s = getFullOptSuites();
        if (graph.getSpeculationLog() == null) {
            s = getWithoutSpeculativeSuites();
        }
        if (graph.getGraphState().isExplicitExceptionsNoDeopt()) {
            s = getExplicitExceptionSuites();
        }
        return s;
    }

    /** The isolated VM receives fully resolved tables, never references to the builder scanner. */
    @Platforms(Platform.HOSTED_ONLY.class)
    static void installGuestEncoding(byte[] encoding, Object[] objects, NodeClassMap types) {
        RuntimeCompilationSupport support = forImageBuild();
        support.graphEncoding = encoding;
        support.graphObjects = objects;
        support.graphNodeTypes = types;
        support.graphNodeTypesSize = types.size();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    static void installGuestMethods(SubstrateMethod[] methods) {
        forImageBuild().methodsToCompile = methods;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static boolean setGraphEncoding(FeatureAccess a, byte[] graphEncoding, Object[] graphObjects, NodeClassMap graphNodeTypes) {
        RuntimeCompilationSupport support = forImageBuild();
        if (support.graphObjects == null && graphObjects.length == 0) {
            assert graphEncoding.length == 0;
            return false;
        }
        boolean result = false;
        if (!Arrays.equals(support.graphEncoding, graphEncoding)) {
            support.graphEncoding = graphEncoding;
            result = true;
        }
        if (!Arrays.deepEquals(support.graphObjects, graphObjects)) {
            support.graphObjects = graphObjects;
            RuntimeCompilationSupport.rescan(a, graphObjects);
            result = true;
        }
        if (support.graphNodeTypesSize != graphNodeTypes.size() || support.graphNodeTypes != graphNodeTypes) {
            support.graphNodeTypesSize = graphNodeTypes.size();
            support.graphNodeTypes = graphNodeTypes;
            RuntimeCompilationSupport.rescan(a, graphNodeTypes);
            result = true;
        }
        return result;
    }

    /**
     * Installs the final graph encoding. {@code recordStarts} holds the start offset of every
     * method's encoding so that the blob can be compressed in method-aligned chunks; each chunk is
     * inflated independently at run time when one of its methods is compiled.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static void setFinalGraphEncoding(byte[] graphEncoding, int[] recordStarts, Object[] graphObjects, NodeClassMap graphNodeTypes) {
        setGraphEncoding(null, graphEncoding, graphObjects, graphNodeTypes);
        RuntimeCompilationSupport support = forImageBuild();
        if (recordStarts.length > 0 && BlobCompressor.shouldCompressBlob(graphEncoding.length, HeapBlobProfile.GRAPH_ENCODINGS)) {
            CompressedBlob blob = BlobCompressor.compressAligned(graphEncoding, recordStarts, HeapBlobProfile.GRAPH_ENCODINGS);
            if (blob != null) {
                /*
                 * Only needed from the first runtime compilation on, so stored outside the mapped
                 * image in the jit role: without it, runtime compilation is disabled.
                 */
                support.compressedGraphEncoding = OutlinedDataFeature.outline(blob, OutlinedData.ROLE_JIT, OutlinedData.KIND_GRAPH_ENCODINGS);
                support.graphEncoding = null;
            }
        }
    }

    /**
     * Maps the encoded graphs if they are outlined (chunks are verified when they are inflated).
     * Returns false if outlined graphs are unavailable, in which case nothing can be compiled at
     * run time. Must be called from interruptible code; cheap after the first call.
     */
    public static boolean isGraphEncodingAvailable() {
        if (SubstrateUtil.HOSTED) {
            /* During the image build (see ImageCodeInfo.ensureDeoptFrameInfoAvailable). */
            return true;
        }
        CompressedBlob blob = get().compressedGraphEncoding;
        return blob == null || blob.ensureMapped();
    }

    /**
     * Whether everything that runtime-compiled code needs is available, mapping it if it is
     * outlined: the encoded graphs, and the deoptimization-entry frames of the image code that
     * runtime-compiled code deoptimizes to. Returns false if any is unavailable, in which case
     * nothing must be compiled at run time. Must be called from interruptible code; cheap after the
     * first call.
     */
    public static boolean isRuntimeCompilationDataAvailable() {
        return isGraphEncodingAvailable() && ImageCodeInfo.ensureDeoptFrameInfoAvailable();
    }

    /** Why {@link #isRuntimeCompilationDataAvailable()} returned false. */
    public static String getRuntimeCompilationDataUnavailableReason() {
        return unavailableReason(isGraphEncodingAvailable() ? ImageCodeInfo.getDeoptFrameInfoRole() : OutlinedData.ROLE_JIT);
    }

    private static String unavailableReason(int role) {
        String what = role == OutlinedData.ROLE_JIT ? "the encoded graphs for runtime compilation" : "the deoptimization entry points of the image code";
        return what + " (" + OutlinedData.getSectionName(role) + ") are unavailable: " +
                        OutlinedData.getUnavailableReason(role);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static int getGraphEncodingSizeInImage() {
        RuntimeCompilationSupport support = forImageBuild();
        if (support.compressedGraphEncoding != null) {
            return support.compressedGraphEncoding.getImageHeapLength();
        }
        return support.graphEncoding == null ? 0 : support.graphEncoding.length;
    }

    private static void rescan(FeatureAccess a, Object object) {
        if (a instanceof DuringAnalysisAccessImpl access) {
            rescan(access.getUniverse(), object);
        }
    }

    /**
     * Rescan Graal objects during analysis. The fields that point to these objects are annotated
     * with {@link UnknownObjectField} so their value is not processed during analysis, only their
     * declared type is injected in the type flow graphs. Their eventual value becomes available
     * after analysis. Later when the field is read the lazy value supplier scans the final value
     * and patches the shadow heap.
     */
    public static void rescan(AnalysisUniverse universe, Object object) {
        universe.getHeapScanner().rescanObject(object, HostedScan.REASON);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static void registerImmutableObjects(BeforeHeapLayoutAccess access) {
        RuntimeCompilationSupport support = forImageBuild();
        if (support.compressedGraphEncoding != null) {
            support.compressedGraphEncoding.registerAsImmutable(access::registerAsImmutable);
        } else {
            access.registerAsImmutable(support.graphEncoding);
        }
        access.registerAsImmutable(support.graphObjects);
        access.registerAsImmutable(support.graphNodeTypes);
    }

    /** Keep hosted updates separate from the native generator's live JIT configuration. */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static RuntimeCompilationSupport forImageBuild() {
        return ImageSingletons.lookup(RuntimeCompilationSupport.class);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static RuntimeConfiguration getImageBuildRuntimeConfig() {
        return forImageBuild().runtimeConfig;
    }

    public static RuntimeCompilationSupport get() {
        return ImageSingletons.lookup(RuntimeCompilationSupport.class);
    }

    public static RuntimeConfiguration getRuntimeConfig() {
        return get().runtimeConfig;
    }

    public static LIRSuites getLIRSuites() {
        return get().lirSuites;
    }

    public static Suites getFirstTierSuites() {
        return get().firstTierSuites;
    }

    public static LIRSuites getFirstTierLirSuites() {
        return get().firstTierLirSuites;
    }

    public static Providers getFirstTierProviders() {
        return get().firstTierProviders;
    }

    public static SubstrateMethod[] getMethodsToCompile() {
        return get().methodsToCompile;
    }

    public static EncodedGraph encodedGraph(SharedRuntimeMethod method, boolean trackNodeSourcePosition) {
        int startOffset = method.getEncodedGraphStartOffset();
        if (startOffset == -1) {
            return null;
        }
        RuntimeCompilationSupport support = get();
        CompressedBlob blob = support.compressedGraphEncoding;
        if (blob == null) {
            /*
             * Direct compilations can bypass Truffle initialization. Even raw graphs may require
             * outlined deoptimization entries when the compiled code is installed.
             */
            ensureDeoptFrameInfo();
            return new EncodedGraph(support.graphEncoding, startOffset, support.graphObjects, support.graphNodeTypes, null, null, false, trackNodeSourcePosition);
        }
        int chunk = blob.getChunkIndex(startOffset);
        byte[] chunkBytes = support.inflatedGraphChunk(chunk);
        return new EncodedGraph(chunkBytes, startOffset - blob.getChunkStart(chunk), support.graphObjects, support.graphNodeTypes, null, null, false, trackNodeSourcePosition);
    }

    private static void ensureDeoptFrameInfo() {
        if (!ImageCodeInfo.ensureDeoptFrameInfoAvailable()) {
            throw new PermanentBailoutException("Runtime compilation is not possible: %s", getRuntimeCompilationDataUnavailableReason());
        }
    }

    private static final class GraphChunk extends WeakReference<byte[]> {
        final long profileHash;

        GraphChunk(byte[] bytes) {
            super(bytes);
            // A collection before profile emission must not lose the access record.
            profileHash = HeapBlobProfile.isSupported() ? HeapBlobProfile.hash(bytes, 0, bytes.length) : 0;
        }
    }

    /**
     * Returns the inflated chunk of the graph encoding, inflating on a cache miss. Each
     * EncodedGraph holds a strong reference for the duration of decoding. Other compilers can
     * share the chunk until the last user releases it and the garbage collector clears it.
     */
    private synchronized byte[] inflatedGraphChunk(int chunk) {
        if (inflatedGraphChunks == null) {
            inflatedGraphChunks = new GraphChunk[compressedGraphEncoding.getChunkCount()];
        }
        GraphChunk cached = inflatedGraphChunks[chunk];
        byte[] result = cached == null ? null : cached.get();
        if (result == null) {
            if (!compressedGraphEncoding.ensureChunkAvailable(chunk)) {
                throw new PermanentBailoutException("Runtime compilation is not possible: %s", unavailableReason(OutlinedData.ROLE_JIT));
            }
            ensureDeoptFrameInfo();
            result = compressedGraphEncoding.inflateChunk(chunk);
            inflatedGraphChunks[chunk] = new GraphChunk(result);
        }
        return result;
    }

    /** Reports the chunks of compressed graph encodings that the current run inflated. */
    public static final class HeapBlobProfileSource implements HeapBlobProfile.Source {
        @Override
        public void record(HeapBlobProfile.Recorder recorder) {
            get().recordInflatedGraphChunks(recorder);
        }
    }

    private synchronized void recordInflatedGraphChunks(HeapBlobProfile.Recorder recorder) {
        GraphChunk[] chunks = inflatedGraphChunks;
        for (int chunk = 0; chunks != null && chunk < chunks.length; chunk++) {
            if (chunks[chunk] != null) {
                recorder.chunk(HeapBlobProfile.GRAPH_ENCODINGS, chunk, chunks[chunk].profileHash);
            }
        }
    }

    public static StructuredGraph decodeGraph(DebugContext debug, String name, CompilationIdentifier compilationId, SharedRuntimeMethod method, StructuredGraph caller) {
        EncodedGraph encodedGraph = encodedGraph(method, false);
        if (encodedGraph == null) {
            return null;
        }

        boolean isSubstitution = method.isSnippet();
        StructuredGraph graph = new StructuredGraph.Builder(debug.getOptions(), debug)
                        .name(name)
                        .method(method)
                        .recordInlinedMethods(false)
                        .compilationId(compilationId)
                        .setIsSubstitution(isSubstitution)
                        .speculationLog((caller != null) ? caller.getSpeculationLog() : null)
                        .build();
        decodeGraphInto(graph, method, encodedGraph);
        return graph;
    }

    public static void decodeInlineGraph(StructuredGraph graph) {
        SharedRuntimeMethod method = (SharedRuntimeMethod) graph.method();
        EncodedGraph encoded = encodedGraph(method, graph.trackNodeSourcePosition());
        GraalError.guarantee(encoded != null, "Missing runtime compilation graph for %s", method);
        decodeGraphInto(graph, method, encoded);
    }

    private static void decodeGraphInto(StructuredGraph graph, SharedRuntimeMethod method, EncodedGraph encodedGraph) {
        PEGraphDecoder decoder = new PEGraphDecoder(SubstrateTarget.getArchitecture(), graph, get().runtimeConfig.getProviders(),
                        null, get().invocationPlugins, new InlineInvokePlugin[0], null, null,
                        null, new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), true, false) {
            @Override
            protected EncodedGraph lookupEncodedGraph(ResolvedJavaMethod lookupMethod) {
                GraalError.guarantee(method.equals(lookupMethod), lookupMethod.getName());
                return encodedGraph;
            }

            @Override
            protected LoopScope tryInline(PEMethodScope methodScope, LoopScope loopScope, InvokeData invokeData, MethodCallTargetNode callTarget) {
                // disable inlining in PEDecoder
                return null;
            }
        };
        decoder.decode(method);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static Function<Providers, SubstrateBackend> getRuntimeBackendProvider() {
        return forImageBuild().runtimeBackendProvider;
    }
}
