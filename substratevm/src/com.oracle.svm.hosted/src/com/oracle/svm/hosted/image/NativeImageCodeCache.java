/*
 * Copyright (c) 2012, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.image;

import static com.oracle.svm.core.MissingRegistrationUtils.throwMissingRegistrationErrors;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHere;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.hosted.compress.BlobCompressor;
import com.oracle.svm.hosted.compress.OutlinedDataFeature;
import org.graalvm.collections.EconomicSet;
import org.graalvm.collections.Pair;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.graal.pointsto.AbstractAnalysisEngine;
import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.infrastructure.WrappedElement;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.graal.pointsto.util.CompletionExecutor;
import com.oracle.objectfile.ObjectFile;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoEncoder;
import com.oracle.svm.core.code.CodeInfoQueryResult;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.FrameInfoDecoder;
import com.oracle.svm.core.code.FrameInfoDecoder.ConstantAccess;
import com.oracle.svm.core.code.FrameInfoEncoder;
import com.oracle.svm.core.code.FrameInfoQueryResult;
import com.oracle.svm.core.code.FrameSourceInfo;
import com.oracle.svm.core.code.GuestImageCodeInfo;
import com.oracle.svm.core.code.ImageCodeInfo.HostedImageCodeInfo;
import com.oracle.svm.core.configure.ConditionalRuntimeValue;
import com.oracle.svm.core.deopt.DeoptEntryInfopoint;
import com.oracle.svm.core.graal.code.SubstrateDataBuilder;
import com.oracle.svm.core.graal.nodes.TLABObjectHeaderConstant;
import com.oracle.svm.core.interpreter.InterpreterHostedSupport;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.core.meta.CompressedNullConstant;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.meta.SubstrateMethodPointerConstant;
import com.oracle.svm.core.sampler.CallStackFrameMethodInfo;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.util.Counter;
import com.oracle.svm.hosted.DeadlockWatchdog;
import com.oracle.svm.hosted.NativeImageOptions;
import com.oracle.svm.hosted.code.BOLTLayout;
import com.oracle.svm.hosted.code.CodeSectionLayouter;
import com.oracle.svm.hosted.code.DeoptimizationUtils;
import com.oracle.svm.hosted.code.FrameInfoRetention;
import com.oracle.svm.hosted.code.HostedImageHeapConstantPatch;
import com.oracle.svm.hosted.code.SortByMethodNameCodeSectionLayouter;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives.DeoptSourceFrameInfo;
import com.oracle.svm.hosted.image.NativeImage.NativeTextSectionImpl;
import com.oracle.svm.hosted.heap.PodSupport;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.reflect.ReflectionHostedSupport;
import com.oracle.svm.jvmci.shared.meta.SharedType;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.api.replacements.SnippetReflectionProvider;
import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.code.DataSection;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.debug.DebugOptions;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.util.EconomicHashMap;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.BytecodePosition;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.code.site.ConstantReference;
import jdk.vm.ci.code.site.DataPatch;
import jdk.vm.ci.code.site.DataSectionReference;
import jdk.vm.ci.code.site.Infopoint;
import jdk.vm.ci.meta.Constant;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.VMConstant;
import jdk.vm.ci.meta.annotation.Annotated;

public abstract class NativeImageCodeCache {

    private Map<Constant, Object> embeddedConstants = new EconomicHashMap<>();
    // An intermediate layer may contain only methods with no embedded object constants.
    private boolean embeddedConstantsComputed;

    public static class Options {
        @Option(help = "Verify that all possible deoptimization entry points have been properly compiled and registered in the metadata")//
        public static final HostedOptionKey<Boolean> VerifyDeoptimizationEntryPoints = new HostedOptionKey<>(false);

        @Option(help = "Verify that the deoptimization entry points needed by the frames of deoptimization sources (image code that can deoptimize, e.g., Truffle AOT tier code) " +
                        "have been properly compiled and registered in the metadata. Implied by VerifyDeoptimizationEntryPoints.")//
        public static final HostedOptionKey<Boolean> VerifyDeoptSourceEntryPoints = new HostedOptionKey<>(false);
    }

    private int codeAreaSize = -1;

    protected final NativeImageHeap imageHeap;

    /** The entirety of compilations in this code cache. */
    protected Map<HostedMethod, CompilationResult> compilationsMap;

    private List<Pair<HostedMethod, CompilationResult>> orderedCompilations;

    /**
     * Order in which compilation units should be traversed when adding constants to the
     * native-image heap. This traversal order affects the discovery order of non-root image-heap
     * objects.
     * <p>
     * To maximize determinism between builds in the order in which constants are added to the
     * native-image heap, although full determinism cannot be guaranteed, this list is sorted by
     * {@link HostedMethod} name. The name is expected to be stable across builds for semantically
     * equivalent compilation units.
     */
    private List<Pair<HostedMethod, CompilationResult>> deterministicCompilationUnitOrderForConstantLayout;

    protected final Platform targetPlatform;

    protected DataSection dataSection;

    private Map<Constant, Object> constantReasons = new HashMap<>();

    public NativeImageCodeCache(Map<HostedMethod, CompilationResult> compilationResultMap, NativeImageHeap imageHeap) {
        this(compilationResultMap, imageHeap, ImageSingletons.lookup(Platform.class));
    }

    public void purge() {
        VMError.guarantee(compilationsMap != null && orderedCompilations != null, "Code cache already purged.");
        /* addConstantsToHeap() releases this construction-only ordering before purge(). */
        assert deterministicCompilationUnitOrderForConstantLayout == null : "Constant layout state must be cleared after adding constants to the image heap";
        assert (embeddedConstants == null || requiresEmbeddedConstantsAfterHeapConstruction()) && constantReasons == null : "Embedded constant state must be cleared after its final consumer";
        embeddedConstants = null;
        compilationsMap = null;
        orderedCompilations = null;
        /* Constants and their relocations are already in the object-file sections. */
        dataSection = null;
    }

    @SuppressWarnings("this-escape")//
    public NativeImageCodeCache(Map<HostedMethod, CompilationResult> compilationsMap, NativeImageHeap imageHeap, Platform targetPlatform) {
        this.compilationsMap = compilationsMap;
        this.imageHeap = imageHeap;
        this.dataSection = new DataSection();
        this.targetPlatform = targetPlatform;
        this.orderedCompilations = layoutCompilations();
        if (deterministicCompilationUnitOrderForConstantLayout == null) {
            /* Custom layouters and subclasses can choose a different code order. */
            deterministicCompilationUnitOrderForConstantLayout = doLayoutCompilations(compilationsMap, new SortByMethodNameCodeSectionLayouter());
        }
    }

    public abstract int getCodeCacheSize();

    /**
     * Some code cache implementations emit their method code into a separate linker input. In that
     * case, the native image object file still needs a text section while it is being built, but
     * that section must not define the final code section boundary symbols.
     */
    public boolean definesTextSectionBoundarySymbols() {
        return true;
    }

    public NativeImageHeap getImageHeap() {
        return imageHeap;
    }

    public int getCodeAreaSize() {
        assert codeAreaSize >= 0;
        return codeAreaSize;
    }

    public int getCodeAreaCompilationCount() {
        return getCodeAreaCompilations().size();
    }

    public void setCodeAreaSize(int size) {
        assert size >= 0;
        assert codeAreaSize == -1;
        codeAreaSize = size;
    }

    public Pair<HostedMethod, CompilationResult> getFirstCompilation() {
        return orderedCompilations.getFirst();
    }

    public Pair<HostedMethod, CompilationResult> getLastCompilation() {
        return orderedCompilations.getLast();
    }

    protected List<Pair<HostedMethod, CompilationResult>> layoutCompilations() {
        HostedMethod invalid = getInvalidCodeAddressHandler(imageHeap.hMetaAccess);
        CodeSectionLayouter layouter = ImageSingletons.lookup(CodeSectionLayouter.class);
        if (layouter.getClass() == SortByMethodNameCodeSectionLayouter.class) {
            /*
             * The two orders start with the same stable sort. Share immutable pairs, but keep
             * the constant order independent of the offset-zero handler and BOLT feedback.
             */
            deterministicCompilationUnitOrderForConstantLayout = doLayoutCompilations(compilationsMap, layouter);
            var ordered = new ArrayList<>(deterministicCompilationUnitOrderForConstantLayout);
            if (invalid != null) {
                var first = Pair.create(invalid, compilationsMap.get(invalid));
                ordered.remove(first);
                ordered.addFirst(first);
                assert ordered.size() == compilationsMap.size();
            }
            return applyBOLTLayout(ordered, invalid);
        }
        return doLayoutCompilations(compilationsMap, layouter, invalid);
    }

    /**
     * Returns the ordered list of compilations from {@code compilationMap} using {@code layouter} as the ordering strategy.
     * If {@code invalidMethod} is not null it will be at index 0 in the returned ordered list.
     */
    protected static List<Pair<HostedMethod, CompilationResult>> doLayoutCompilations(Map<HostedMethod, CompilationResult> compilationMap, CodeSectionLayouter layouter, HostedMethod invalidMethod) {
        /*
         * Code compression calls this helper for its regular methods before building a separate
         * list of compressed clusters. Apply the plan here so the emitted order and the manifest
         * both describe the regular code section.
         */
        return applyBOLTLayout(orderCompilations(compilationMap, layouter, invalidMethod), invalidMethod);
    }

    private static List<Pair<HostedMethod, CompilationResult>> applyBOLTLayout(List<Pair<HostedMethod, CompilationResult>> ordered, HostedMethod invalidMethod) {
        BOLTLayout layout = BOLTLayout.current();
        if (layout != null) {
            layout.apply(ordered.subList(invalidMethod == null ? 0 : 1, ordered.size()));
        }
        return ordered;
    }

    private static List<Pair<HostedMethod, CompilationResult>> orderCompilations(Map<HostedMethod, CompilationResult> compilationMap, CodeSectionLayouter layouter, HostedMethod invalidMethod) {
        List<Pair<HostedMethod, CompilationResult>> orderedCompilations = new ArrayList<>(compilationMap.size());

        if (invalidMethod != null) {
            /*
             * We force this method to be at code offset 0 to make that offset and address invalid.
             */
            orderedCompilations.add(Pair.create(invalidMethod, compilationMap.get(invalidMethod)));
        }

        for (HostedMethod method : layouter.layout(compilationMap)) {
            if (!method.equals(invalidMethod)) {
                orderedCompilations.add(Pair.create(method, compilationMap.get(method)));
            }
        }

        assert orderedCompilations.size() == compilationMap.size();
        return orderedCompilations;
    }

    protected static List<Pair<HostedMethod, CompilationResult>> doLayoutCompilations(Map<HostedMethod, CompilationResult> compilationMap, CodeSectionLayouter layouter) {
        /* Keep constant layout deterministic and independent of profile feedback. */
        return orderCompilations(compilationMap, layouter, null);
    }

    protected static HostedMethod getInvalidCodeAddressHandler(HostedMetaAccess metaAccess) {
        Method invalidCodeMethod = MethodPointerInvalidHandlerFeature.getInvalidCodeAddressHandler();
        return (invalidCodeMethod == null) ? null : metaAccess.lookupJavaMethod(invalidCodeMethod);
    }

    public List<Pair<HostedMethod, CompilationResult>> getOrderedCompilations() {
        assert orderedCompilations != null;
        return orderedCompilations;
    }

    public List<Pair<HostedMethod, CompilationResult>> getCodeAreaCompilations() {
        return getOrderedCompilations();
    }

    /**
     * Builds the image-wide data section's emitted-item view for resolving
     * {@link DataSectionReference data-section references} after merging all per-compilation data
     * sections.
     */
    public DataSection.EmittedItems buildDataSectionEmittedItems() {
        return dataSection.buildEmittedItems(HostedOptionValues.singleton().get(), 1, SubstrateTarget.getArchitecture().getByteOrder());
    }

    /**
     * Returns those compilations for which the image should contain symbols.
     */
    public List<Pair<HostedMethod, CompilationResult>> getCompilationsWithSymbols() {
        return getCodeAreaCompilations();
    }

    public abstract int codeSizeFor(HostedMethod method);

    public CompilationResult compilationResultFor(HostedMethod method) {
        return compilationsMap.get(method);
    }

    public abstract void layoutMethods(DebugContext debug, BigBang bb);

    public void layoutConstants() {
        collectConstants(deterministicCompilationUnitOrderForConstantLayout, (_, compilation) -> dataSection.addAll(compilation.getDataSection()));
        closeDataSection(dataSection);
    }

    /**
     * Records constant origins before the callback merges each compilation's data and empties its data section.
     * The compression cache routes data to two sections through this single deterministic traversal.
     * This preserves the constant origins used during image-heap discovery.
     */
    protected final void collectConstants(List<Pair<HostedMethod, CompilationResult>> compilations, BiConsumer<HostedMethod, CompilationResult> collectData) {
        DeadlockWatchdog watchdog = ImageSingletons.lookup(DeadlockWatchdog.class);
        for (Pair<HostedMethod, CompilationResult> pair : compilations) {
            CompilationResult compilation = pair.getRight();
            recordConstantsForCompilation(compilation);
            collectData.accept(pair.getLeft(), compilation);
            watchdog.recordActivity();
        }
    }

    /** Request compilation reasons only for object data or constant-reference patches. */
    private void recordConstantsForCompilation(CompilationResult compilation) {
        ImageHeapReasonSupport reasonSupport = imageHeap.reasonSupport;

        for (DataSection.Data data : compilation.getDataSection()) {
            if (data instanceof SubstrateDataBuilder.ObjectData objectData) {
                constantReasons.put(objectData.getConstant(), reasonSupport.compilation(compilation));
            }
        }

        for (DataPatch patch : compilation.getDataPatches()) {
            if (patch.reference instanceof ConstantReference) {
                VMConstant constant = ((ConstantReference) patch.reference).getConstant();
                constantReasons.put(constant, reasonSupport.compilation(compilation));
            }
        }
    }

    protected static void closeDataSection(DataSection section) {
        section.close(HostedOptionValues.singleton().get(), 1);
    }

    protected final List<Pair<HostedMethod, CompilationResult>> getDeterministicCompilationUnitOrderForConstantLayout() {
        return deterministicCompilationUnitOrderForConstantLayout;
    }

    /** Get constants embedded in the data section and compilation results. */
    public Map<Constant, Object> initAndGetEmbeddedConstants() {
        VMError.guarantee(BuildPhaseProvider.isCompilationFinished(), "Code cache embedded constants are available only after compilation.");
        VMError.guarantee(embeddedConstants != null && !embeddedConstantsComputed, "Embedded constants are already computed or were released.");
        collectEmbeddedConstants(dataSection, deterministicCompilationUnitOrderForConstantLayout);
        embeddedConstantsComputed = true;
        return embeddedConstants;
    }

    protected static void collectDataSectionConstants(DataSection section, Map<Constant, Object> constants, Object reason) {
        for (DataSection.Data data : section) {
            if (data instanceof SubstrateDataBuilder.ObjectData objectData) {
                constants.putIfAbsent(objectData.getConstant(), reason);
            }
        }
    }

    private void collectEmbeddedConstants(DataSection section, List<Pair<HostedMethod, CompilationResult>> compilations) {
        collectDataSectionConstants(section, embeddedConstants, imageHeap.reasonSupport.dataSection());

        for (Pair<HostedMethod, CompilationResult> pair : compilations) {
            BytecodePosition position = AbstractAnalysisEngine.syntheticSourcePosition(pair.getLeft().getWrapped());
            CompilationResult compilationResult = pair.getRight();
            for (DataPatch patch : compilationResult.getDataPatches()) {
                if (patch.reference instanceof ConstantReference ref) {
                    if (ref.getConstant() instanceof JavaConstant jc) {
                        if (jc.getJavaKind() == JavaKind.Object) {
                            embeddedConstants.put(jc, position);
                        } else if (jc instanceof TLABObjectHeaderConstant ohc) {
                            embeddedConstants.put(ohc.hub(), position);
                        } else {
                            throw VMError.shouldNotReachHereUnexpectedInput(jc);
                        }
                    } else {
                        embeddedConstants.put(ref.getConstant(), position);
                    }
                }
            }
            for (CompilationResult.CodeAnnotation codeAnnotation : compilationResult.getCodeAnnotations()) {
                if (codeAnnotation instanceof HostedImageHeapConstantPatch patch) {
                    embeddedConstants.put(patch.constant, position);
                }
            }
        }
    }

    public Map<Constant, Object> getEmbeddedConstants() {
        VMError.guarantee(embeddedConstants != null && embeddedConstantsComputed, "Embedded constants should already be computed and not yet released.");
        return Collections.unmodifiableMap(embeddedConstants);
    }

    public void addConstantsToHeap() {
        ImageHeapReasonSupport reasonSupport = imageHeap.reasonSupport;
        Function<Constant, Object> keys = GuestAccess.get().isFullyIsolated() ? new EmbeddedConstantOrder.GuestKeys() : this::embeddedObject;
        EmbeddedConstantOrder.forEach(getEmbeddedConstants(), keys, (constant, reason) -> {
            Object addReason = reason instanceof BytecodePosition position
                            ? reasonSupport.bytecodePosition(position)
                            : reason;
            addConstantToHeap(constant, addReason);
        });
        /*
         * Once all embedded constants have been added to the image heap, constantReasons and the
         * deterministic traversal order are no longer queried. Native code emission resolves
         * constants through NativeImageHeap, but some backends retain the embeddedConstants map,
         * including its reason values. The separate constantReasons map is always released.
         */
        if (!requiresEmbeddedConstantsAfterHeapConstruction()) {
            embeddedConstants = null;
        }
        constantReasons = null;
        deterministicCompilationUnitOrderForConstantLayout = null;
    }

    /**
     * Whether the backend still needs to distinguish embedded roots from other heap objects during
     * code generation. Overrides must retain the map until their last consumer has finished.
     */
    protected boolean requiresEmbeddedConstantsAfterHeapConstruction() {
        return false;
    }

    private Object embeddedObject(Constant constant) {
        if (constant instanceof JavaConstant object) {
            return imageHeap.hUniverse.getSnippetReflection().asObject(Object.class, CompressibleConstant.uncompress(object));
        }
        return null;
    }

    private void addConstantToHeap(Constant constant, Object reason) {
        if (constant instanceof SubstrateMethodPointerConstant) {
            /*
             * This constant represents a pointer to a method, and as such, should not be added to
             * the heap
             */
            return;
        }

        HostedType hostedType = imageHeap.hMetaAccess.lookupJavaType((JavaConstant) constant);
        if (!hostedType.isInstantiated()) {
            throw shouldNotReachHere("Non-instantiated type referenced by a compiled method: " + hostedType.getName() + "." +
                            (reason != null ? " Method: " + reason : ""));
        }
        imageHeap.addConstant((JavaConstant) constant, false, reason != null ? reason : constantReasons.get(constant));
    }

    public int getAlignedConstantsSize() {
        return ObjectLayout.singleton().alignUp(dataSection.getSectionSize());
    }

    public void buildRuntimeMetadata(DebugContext debug, SnippetReflectionProvider snippetReflectionProvider) {
        if (ImageInfo.inImageRuntimeCode()) {
            // The native builder has an isolated guest and a single code section. Keep the
            // start symbolic and publish the heap tables directly in the guest. A hosted
            // CodeInfoImpl cannot be constructed here because it is a machine word.
            VMError.guarantee(!Options.VerifyDeoptimizationEntryPoints.getValue(), "Deoptimization entry verification requires a hosted CodeInfo");
            RuntimeMetadata metadata = prepareRuntimeMetadata(snippetReflectionProvider);
            CodeInfoEncoder encoder = metadata.codeInfoEncoder();
            var tables = encoder.encodeAll(metadata.watchdog()::recordActivity);
            metadata.runtimeMetadataEncoder().encodeAllAndInstall();
            JavaConstant firstMethod = MethodRefSupport.createGuestMethodPointer(getFirstCompilation().getLeft());
            GuestImageCodeInfo.install(tables, encoder.getEncoders().getEncodedClasses(), firstMethod, getCodeAreaSize(),
                            encoder.getFrameInfoEncoder().getDeoptOnlyStart(), NativeImageCodeCache::guestCodeConstant);
            finishRuntimeMetadata(encoder.getEncoders());
            return;
        }
        buildRuntimeMetadata(debug, snippetReflectionProvider, MethodRefSupport.createMethodPointer(getFirstCompilation().getLeft(), false), Word.signed(getCodeAreaSize()));
    }

    static class HostedConstantAccess extends ConstantAccess {
        private final SnippetReflectionProvider snippetReflection;

        HostedConstantAccess(SnippetReflectionProvider snippetReflection) {
            this.snippetReflection = snippetReflection;
        }

        @Override
        public JavaConstant forObject(Object object, boolean isCompressedReference) {
            if (object == null) {
                return isCompressedReference ? CompressedNullConstant.COMPRESSED_NULL : JavaConstant.NULL_POINTER;
            }
            JavaConstant constant = (object instanceof UnbackedObjectConstants.Placeholder placeholder) ? placeholder.constant()
                            : object instanceof JavaConstant value && GuestAccess.get().isFullyIsolated() ? value : snippetReflection.forObject(object);
            if (constant instanceof CompressibleConstant compressible && isCompressedReference != compressible.isCompressed()) {
                return isCompressedReference ? compressible.compress() : compressible.uncompress();
            }
            return constant;
        }

        @Override
        public Object asObject(JavaConstant constant) {
            return snippetReflection.asObject(Object.class, constant);
        }
    }

    private static <K, V> void forEachMember(Iterable<Map<K, V>> groups, Comparator<K> order, BiConsumer<K, V> action) {
        List<Entry<K, V>> members = new ArrayList<>();
        for (Map<K, V> group : groups) {
            members.addAll(group.entrySet());
        }
        members.sort(Entry.comparingByKey(order));
        for (Entry<K, V> entry : members) {
            action.accept(entry.getKey(), entry.getValue());
        }
    }

    private record RuntimeMetadata(CodeInfoEncoder codeInfoEncoder, RuntimeMetadataEncoder runtimeMetadataEncoder, HostedConstantAccess hostedConstantAccess, DeadlockWatchdog watchdog) {
    }

    private RuntimeMetadata prepareRuntimeMetadata(SnippetReflectionProvider snippetReflection) {
        // Build run-time metadata.
        HostedFrameInfoCustomization frameInfoCustomization = new HostedFrameInfoCustomization();
        Map<ResolvedJavaType, HostedType> classTypes = new HashMap<>();
        CodeInfoEncoder.Encoders encoders = new CodeInfoEncoder.Encoders(true, clazz -> {
            if (clazz != null) {
                AnalysisType analysisType = imageHeap.aUniverse.optionalLookup(clazz);
                VMError.guarantee(analysisType != null && imageHeap.hUniverse.optionalLookup(analysisType) != null,
                                "Type added to the runtime metadata without being seen by the analysis: %s", clazz);
                classTypes.put(clazz, imageHeap.hUniverse.lookup(analysisType));
                VMError.guarantee(analysisType.isReachable(), "Type added to the runtime metadata was seen by the analysis, but not marked as reachable: %s", clazz);
            }
        }, false, Comparator.comparingInt(clazz -> classTypes.get(clazz).getTypeID()));
        HostedConstantAccess hostedConstantAccess = new HostedConstantAccess(snippetReflection);
        CodeInfoEncoder codeInfoEncoder = new CodeInfoEncoder(frameInfoCustomization, encoders, hostedConstantAccess);
        DeadlockWatchdog watchdog = ImageSingletons.lookup(DeadlockWatchdog.class);
        for (Pair<HostedMethod, CompilationResult> pair : getOrderedCompilations()) {
            encodeMethod(codeInfoEncoder, pair);
            watchdog.recordActivity();
        }

        HostedUniverse hUniverse = imageHeap.hUniverse;
        HostedMetaAccess hMetaAccess = imageHeap.hMetaAccess;
        RuntimeMetadataEncoder runtimeMetadataEncoder = ImageSingletons.lookup(ReflectionMetadataEncoderFactory.class).create(hUniverse.getSnippetReflection(), encoders, hMetaAccess);
        ReflectionHostedSupport reflectionSupport = ImageSingletons.lookup(ReflectionHostedSupport.class);

        Map<ResolvedJavaType, Set<ResolvedJavaType>> innerClasses = reflectionSupport.getReflectionInnerClasses();
        List<HostedType> metadataTypes = hUniverse.getTypes().stream()
                        .filter(type -> type.getWrapped().isReachable() && reflectionSupport.hasHeapDynamicHub(type.getWrapped())).toList();
        runtimeMetadataEncoder.addClassesMetadata(metadataTypes, type -> {
            ResolvedJavaType[] typeInnerClasses = innerClasses.getOrDefault(OriginalClassProvider.getOriginalType(type), Collections.emptySet()).toArray(new ResolvedJavaType[0]);
            // ReflectionDataBuilder collects nested classes in sets. Encode them in binary name order.
            Arrays.sort(typeInnerClasses, Comparator.comparing(ResolvedJavaType::getName));
            return typeInnerClasses;
        });

        reflectionSupport.getClassLookupErrors().forEach((clazz, error) -> {
            HostedType type = hUniverse.lookup(clazz);
            runtimeMetadataEncoder.addClassLookupError(type, error);
        });

        Map<AnalysisType, Throwable> declaredFieldLookupErrors = reflectionSupport.getDeclaredFieldLookupErrors();
        Map<AnalysisType, Throwable> publicFieldLookupErrors = reflectionSupport.getPublicFieldLookupErrors();
        Set<AnalysisType> fieldLookupErrorClasses = new HashSet<>(declaredFieldLookupErrors.keySet());
        fieldLookupErrorClasses.addAll(publicFieldLookupErrors.keySet());
        fieldLookupErrorClasses.forEach(clazz -> {
            HostedType type = hUniverse.lookup(clazz);
            runtimeMetadataEncoder.addFieldLookupErrors(type, declaredFieldLookupErrors.get(clazz), publicFieldLookupErrors.get(clazz));
        });

        Map<AnalysisType, Throwable> declaredMethodLookupErrors = reflectionSupport.getDeclaredMethodLookupErrors();
        Map<AnalysisType, Throwable> publicMethodLookupErrors = reflectionSupport.getPublicMethodLookupErrors();
        Set<AnalysisType> methodLookupErrorClasses = new HashSet<>(declaredMethodLookupErrors.keySet());
        methodLookupErrorClasses.addAll(publicMethodLookupErrors.keySet());
        methodLookupErrorClasses.forEach(clazz -> {
            HostedType type = hUniverse.lookup(clazz);
            runtimeMetadataEncoder.addMethodLookupErrors(type, declaredMethodLookupErrors.get(clazz), publicMethodLookupErrors.get(clazz));
        });

        Map<AnalysisType, Throwable> declaredConstructorLookupErrors = reflectionSupport.getDeclaredConstructorLookupErrors();
        Map<AnalysisType, Throwable> publicConstructorLookupErrors = reflectionSupport.getPublicConstructorLookupErrors();
        Set<AnalysisType> constructorLookupErrorClasses = new HashSet<>(declaredConstructorLookupErrors.keySet());
        constructorLookupErrorClasses.addAll(publicConstructorLookupErrors.keySet());
        constructorLookupErrorClasses.forEach(clazz -> {
            HostedType type = hUniverse.lookup(clazz);
            runtimeMetadataEncoder.addConstructorLookupErrors(type, declaredConstructorLookupErrors.get(clazz), publicConstructorLookupErrors.get(clazz));
        });

        reflectionSupport.getRecordComponentLookupErrors().forEach((clazz, error) -> {
            HostedType type = hUniverse.lookup(clazz);
            runtimeMetadataEncoder.addRecordComponentsLookupError(type, error);
        });

        EconomicSet<AnalysisField> includedFields = EconomicSet.create();
        EconomicSet<AnalysisMethod> includedMethods = EconomicSet.create();
        Map<AnalysisType, Map<AnalysisField, ConditionalRuntimeValue<ResolvedJavaField>>> configurationFields = reflectionSupport.getReflectionFields();
        Map<AnalysisType, Map<AnalysisMethod, ConditionalRuntimeValue<ResolvedJavaMethod>>> configurationExecutables = reflectionSupport.getReflectionExecutables();

        /*
         * Registration order breaks frequency ties in the object constant pool. Preserve the
         * precedence of objects already in the heap over configured entries, but visit members
         * in hosted signature order within each group.
         */
        Comparator<AnalysisMethod> methodOrder = Comparator.comparing(hUniverse::lookup, HostedUniverse.METHOD_COMPARATOR);
        Comparator<AnalysisField> fieldOrder = Comparator.comparing((AnalysisField f) -> hUniverse.lookup(f.getDeclaringClass()), HostedUniverse.TYPE_COMPARATOR)
                        .thenComparing(AnalysisField::getName)
                        .thenComparing(f -> f.getType().getName());
        forEachMember(List.of(reflectionSupport.getHeapReflectionFields()), fieldOrder, (analysisField, reflectField) -> {
            if (includedFields.add(analysisField)) {
                HostedField hostedField = hUniverse.lookup(analysisField);
                runtimeMetadataEncoder.addHeapAccessibleObjectMetadata(hostedField, reflectField,
                                configurationFields.getOrDefault(analysisField.getDeclaringClass(), Collections.emptyMap()).containsKey(analysisField));
            }
        });

        forEachMember(List.of(reflectionSupport.getHeapReflectionExecutables()), methodOrder, (analysisMethod, reflectMethod) -> {
            if (includedMethods.add(analysisMethod)) {
                HostedMethod hostedMethod = hUniverse.lookup(analysisMethod);
                runtimeMetadataEncoder.addHeapAccessibleObjectMetadata(hostedMethod, reflectMethod,
                                configurationExecutables.getOrDefault(analysisMethod.getDeclaringClass(), Collections.emptyMap()).containsKey(analysisMethod));
            }
        });

        forEachMember(configurationFields.values(), fieldOrder, (analysisField, reflectField) -> {
            if (includedFields.add(analysisField)) {
                HostedField hostedField = hUniverse.lookup(analysisField);
                runtimeMetadataEncoder.addReflectionFieldMetadata(hostedField, reflectField);
            }
        });

        forEachMember(configurationExecutables.values(), methodOrder, (analysisMethod, reflectMethod) -> {
            if (includedMethods.add(analysisMethod)) {
                HostedMethod method = hUniverse.lookup(analysisMethod);
                JavaConstant accessor = reflectionSupport.getAccessor(analysisMethod);
                runtimeMetadataEncoder.addReflectionExecutableMetadata(method, reflectMethod, accessor);
            }
        });

        var hidingFields = reflectionSupport.getHidingReflectionFields().stream().map(AnalysisField.class::cast).sorted(fieldOrder).toList();
        for (AnalysisField analysisField : hidingFields) {
            if (includedFields.add(analysisField)) {
                HostedType declaringType = hUniverse.lookup(analysisField.getDeclaringClass());
                String name = analysisField.getName();
                HostedType type = hUniverse.lookup(analysisField.getType());
                int modifiers = analysisField.getModifiers();
                runtimeMetadataEncoder.addHidingFieldMetadata(analysisField, declaringType, name, type, modifiers);
            }
        }

        var hidingMethods = reflectionSupport.getHidingReflectionMethods().stream().map(AnalysisMethod.class::cast).sorted(methodOrder).toList();
        for (AnalysisMethod analysisMethod : hidingMethods) {
            if (includedMethods.add(analysisMethod)) {
                HostedType declaringType = hUniverse.lookup(analysisMethod.getDeclaringClass());
                String name = analysisMethod.getName();
                HostedType[] parameterTypes = analysisMethod.getSignature().toParameterList(null).stream() //
                                .map(hUniverse::lookup) //
                                .toArray(HostedType[]::new);
                int modifiers = analysisMethod.getModifiers();
                HostedType returnType = hUniverse.lookup(analysisMethod.getSignature().getReturnType());
                runtimeMetadataEncoder.addHidingMethodMetadata(analysisMethod, declaringType, name, parameterTypes, modifiers, returnType);
            }
        }

        watchdog.recordActivity();

        if (SubstrateOptions.IncludeMethodData.getValue()) {
            for (HostedField field : hUniverse.getFields()) {
                if (field.isAccessed() && !includedFields.contains(field.getWrapped())) {
                    runtimeMetadataEncoder.addReachableFieldMetadata(field);
                }
            }

            for (HostedMethod method : hUniverse.getMethods()) {
                if (method.getWrapped().isReachable() && !method.getWrapped().isIntrinsicMethod() && !includedMethods.contains(method.getWrapped())) {
                    runtimeMetadataEncoder.addReachableExecutableMetadata(method);
                }
            }
        }

        if (throwMissingRegistrationErrors()) {
            reflectionSupport.getNegativeFieldQueries().forEach((analysisType, fields) -> {
                HostedType hostedType = hUniverse.optionalLookup(analysisType);
                if (hostedType != null) {
                    for (String field : fields) {
                        runtimeMetadataEncoder.addNegativeFieldQueryMetadata(hostedType, field);
                    }
                }
            });

            reflectionSupport.getNegativeMethodQueries().forEach((analysisType, methodSignatures) -> {
                HostedType hostedType = hUniverse.optionalLookup(analysisType);
                if (hostedType != null) {
                    for (AnalysisMethod.Signature methodSignature : methodSignatures) {
                        HostedType[] parameterTypes = hUniverse.optionalLookup(methodSignature.parameterTypes());
                        if (parameterTypes != null) {
                            runtimeMetadataEncoder.addNegativeMethodQueryMetadata(hostedType, methodSignature.name(), parameterTypes);
                        }
                    }
                }
            });

            reflectionSupport.getNegativeConstructorQueries().forEach((analysisType, constructorSignatures) -> {
                HostedType hostedType = hUniverse.optionalLookup(analysisType);
                if (hostedType != null) {
                    for (AnalysisType[] analysisParameterTypes : constructorSignatures) {
                        HostedType[] parameterTypes = hUniverse.optionalLookup(analysisParameterTypes);
                        if (parameterTypes != null) {
                            runtimeMetadataEncoder.addNegativeConstructorQueryMetadata(hostedType, parameterTypes);
                        }
                    }
                }
            });
        }

        if (NativeImageOptions.PrintMethodHistogram.getValue()) {
            System.out.println("encoded deopt entry points                 ; " + frameInfoCustomization.numDeoptEntryPoints);
            System.out.println("encoded during call entry points           ; " + frameInfoCustomization.numDuringCallEntryPoints);
        }

        return new RuntimeMetadata(codeInfoEncoder, runtimeMetadataEncoder, hostedConstantAccess, watchdog);
    }

    private void finishRuntimeMetadata(CodeInfoEncoder.Encoders encoders) {
        if (ImageSingletons.contains(CallStackFrameMethodInfo.class)) {
            ImageSingletons.lookup(CallStackFrameMethodInfo.class).initialize(encoders, imageHeap.hMetaAccess);
        }

        if (InterpreterSupport.isEnabled()) {
            // Required to precisely obtain the associated interpreter method from a compiled stack
            // frame.
            InterpreterHostedSupport.singleton().buildMethodIdMapping(encoders.getEncodedMethods());
        }

        if (CodeInfoEncoder.Options.CodeInfoEncoderCounters.getValue()) {
            System.out.println("****Start Code Info Encoder Counters****");
            for (Counter counter : ImageSingletons.lookup(CodeInfoEncoder.Counters.class).group.getCounters()) {
                System.out.println(counter.getName() + " ; " + counter.getValue());
            }
            System.out.println("****End Code Info Encoder Counters****");
        }
    }

    protected void buildRuntimeMetadata(DebugContext debug, SnippetReflectionProvider snippetReflection, CFunctionPointer firstMethod, UnsignedWord codeSize) {
        RuntimeMetadata metadata = prepareRuntimeMetadata(snippetReflection);
        CodeInfoEncoder codeInfoEncoder = metadata.codeInfoEncoder();
        HostedConstantAccess hostedConstantAccess = metadata.hostedConstantAccess();
        HostedImageCodeInfo imageCodeInfo = installCodeInfo(snippetReflection, firstMethod, codeSize, codeInfoEncoder, metadata.runtimeMetadataEncoder(), metadata.watchdog());
        finishRuntimeMetadata(codeInfoEncoder.getEncoders());

        if (Options.VerifyDeoptimizationEntryPoints.getValue()) {
            /*
             * Missing deoptimization entry points lead to hard-to-debug transient failures, so we
             * want the verification on all the time and not just when assertions are on.
             */
            verifyDeoptEntries(imageCodeInfo, hostedConstantAccess, SubstrateCompilationDirectives.singleton().getDeoptEntries());
        } else if (Options.VerifyDeoptSourceEntryPoints.getValue()) {
            verifyDeoptEntries(imageCodeInfo, hostedConstantAccess, SubstrateCompilationDirectives.singleton().getDeoptSourceEntries());
        }

        assert verifyMethods(debug, imageHeap.hUniverse, codeInfoEncoder, imageCodeInfo, hostedConstantAccess);
    }

    /**
     * Releases debug payload after all {@code afterCompilation} feature callbacks have consumed
     * it. Runtime code info has already been encoded by this point. Reconstructing standard
     * infopoints adds some allocation work, and this cleanup makes {@code afterCompilation} the
     * final supported consumer boundary unless native debug-info generation or compiler dumps need
     * the payload later.
     */
    public void clearCompilationDebugInfo() {
        if (SubstrateOptions.useDebugInfoGeneration()) {
            return;
        }
        /*
         * The post-patching dump can disassemble code and read infopoint debug annotations. Retain
         * them whenever dumping is configured: the filter may only enable a later scope, and CFG
         * dumps can be requested without PrintBackendCFG through CodeGen/CodeInstall filters.
         */
        if (DebugOptions.Dump.getValue(HostedOptionValues.singleton().get()) != null) {
            return;
        }
        for (Pair<HostedMethod, CompilationResult> pair : getOrderedCompilations()) {
            pair.getRight().clearInfopointDebugInfo();
        }
    }

    protected HostedImageCodeInfo installCodeInfo(SnippetReflectionProvider snippetReflection, CFunctionPointer firstMethod, UnsignedWord codeSize, CodeInfoEncoder codeInfoEncoder,
                    RuntimeMetadataEncoder runtimeMetadataEncoder, DeadlockWatchdog watchdog) {
        HostedImageCodeInfo imageCodeInfo = CodeInfoTable.getCurrentLayerImageCodeCache().getHostedImageCodeInfo();
        if (BlobCompressor.profile().hasFrames()) {
            codeInfoEncoder.getFrameInfoEncoder().setFrameProfile(BlobCompressor.profile());
        }
        codeInfoEncoder.encodeAllAndInstall(imageCodeInfo, new HostedInstantReferenceAdjuster(snippetReflection), watchdog::recordActivity);
        FrameInfoEncoder frameInfo = codeInfoEncoder.getFrameInfoEncoder();
        imageCodeInfo.compressFrameInfo(frameInfo.getMaxSliceBytes(), frameInfo.getCompactEnd(), frameInfo.getDeoptOnlyStart());
        int firstDeoptOnlyChunk = imageCodeInfo.getFirstDeoptOnlyFrameInfoChunk();
        if (firstDeoptOnlyChunk >= 0) {
            /* Deoptimization-entry frames are read only when deoptimizing to AOT code. */
            imageCodeInfo.setFrameInfoBlob(OutlinedDataFeature.outline(imageCodeInfo.getFrameInfoBlob(), firstDeoptOnlyChunk, OutlinedData.ROLE_DEOPT, OutlinedData.KIND_DEOPT_FRAME_INFO));
        }
        runtimeMetadataEncoder.encodeAllAndInstall();
        CodeInfoTable.getCurrentLayerImageCodeCache().setCodeLocation(firstMethod, codeSize.rawValue());
        if (GuestAccess.get().isFullyIsolated()) {
            GuestImageCodeInfo.install(codeInfoEncoder.getEncoders().getEncodedClasses(), NativeImageCodeCache::guestCodeConstant);
        }
        return imageCodeInfo;
    }

    private static JavaConstant guestCodeConstant(JavaConstant value) {
        if (value == null || value.isNull()) {
            return JavaConstant.NULL_POINTER;
        }
        if (value instanceof ImageHeapConstant constant) {
            return constant.isBackedByHostedObject() ? constant.getHostedObject() : UnbackedObjectConstants.guestPlaceholderFor(constant);
        }
        return value;
    }

    protected void encodeMethod(CodeInfoEncoder codeInfoEncoder, Pair<HostedMethod, CompilationResult> pair) {
        final HostedMethod method = pair.getLeft();
        final CompilationResult compilation = pair.getRight();
        codeInfoEncoder.addMethod(method, compilation, method.getCodeAddressOffset(), codeSizeFor(method));
    }

    private void verifyDeoptEntries(CodeInfo codeInfo, ConstantAccess constantAccess, Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> entries) {
        boolean hasError = false;
        List<Entry<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>>> deoptEntries = new ArrayList<>(entries.entrySet());
        deoptEntries.sort(Comparator.comparing(e -> e.getKey().format("%H.%n(%p)")));

        for (Entry<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> entry : deoptEntries) {
            HostedMethod method = imageHeap.hUniverse.lookup(entry.getKey().getMethodVariant(MethodVariant.ORIGINAL_METHOD));

            if (method.hasCalleeSavedRegisters()) {
                System.out.println("DeoptEntry has callee saved registers: " + method.format("%H.%n(%p)"));
                hasError = true;
            }

            List<Entry<Long, DeoptSourceFrameInfo>> sourceFrameInfos = new ArrayList<>(entry.getValue().entrySet());
            sourceFrameInfos.sort(Comparator.comparingLong(Entry::getKey));

            for (Entry<Long, DeoptSourceFrameInfo> sourceFrameInfo : sourceFrameInfos) {
                hasError = verifyDeoptEntry(codeInfo, method, sourceFrameInfo, constantAccess) || hasError;
            }
        }
        if (hasError) {
            VMError.shouldNotReachHere("Verification of deoptimization entry points failed");
        }
    }

    private static boolean verifyDeoptEntry(CodeInfo codeInfo, HostedMethod method, Entry<Long, DeoptSourceFrameInfo> sourceFrameInfo, ConstantAccess constantAccess) {
        int deoptOffsetInImage = method.getImageCodeDeoptOffset();
        long encodedBci = sourceFrameInfo.getKey();

        if (sourceFrameInfo.getValue() == DeoptSourceFrameInfo.INVALID_DEOPT_SOURCE_FRAME) {
            return error(method, encodedBci, "Incompatible source frames; multiple frames with different sizes of locals, locks, and/or stack values exist");
        }

        if (deoptOffsetInImage <= 0) {
            return error(method, encodedBci, "entry point method not compiled");
        }

        CodeInfoQueryResult result = new CodeInfoQueryResult();
        long relativeIP = CodeInfoAccess.lookupDeoptimizationEntrypoint(codeInfo, deoptOffsetInImage, encodedBci, result, constantAccess);
        if (relativeIP < 0) {
            return error(method, encodedBci, "entry point not found");
        }
        FrameInfoQueryResult targetFrame = result.getFrameInfo();
        if (targetFrame == null || !targetFrame.isDeoptEntry() || targetFrame.getEncodedBci() != encodedBci) {
            return error(method, encodedBci, "entry point found, but wrong property");
        }

        /*
         * All DeoptEntries not corresponding to exception objects must have an exception handler.
         */
        boolean hasExceptionHandler = result.getExceptionOffset() != 0;
        switch (targetFrame.getStackState()) {
            case BeforePop:
            case AfterPop:
                if (!hasExceptionHandler) {
                    return error(method, encodedBci, "no exception handler registered for deopt entry");
                }
                break;
            case Rethrow:
                if (hasExceptionHandler) {
                    return error(method, encodedBci, "exception handler registered for rethrowException");
                }
                break;
            default:
                return error(method, encodedBci, "invalid encoded bci");
        }

        /*
         * Validating the sizes of the source and target frames match.
         */

        DeoptSourceFrameInfo sourceFrame = sourceFrameInfo.getValue();
        FrameInfoQueryResult.ValueInfo[] targetValues = targetFrame.getValueInfos();
        List<JavaKind> sourceKinds = Arrays.asList(sourceFrame.expectedKinds);
        if (targetFrame.getNumLocals() != sourceFrame.numLocals || targetFrame.getNumStack() != sourceFrame.numStack || targetFrame.getNumLocks() != sourceFrame.numLocks) {
            StringBuilder errorMessage = new StringBuilder();
            errorMessage.append("Mismatch between number of expected values in target and source.").append(System.lineSeparator());
            errorMessage.append(String.format("Target: locals-%d, stack-%d, locks-%d.%n", targetFrame.getNumLocals(), targetFrame.getNumStack(), targetFrame.getNumLocks()));
            appendFrameInfo(errorMessage, true, Arrays.stream(targetValues).map(FrameInfoQueryResult.ValueInfo::getKind).collect(Collectors.toList()));
            errorMessage.append(String.format("Source: locals-%d, stack-%d, locks-%d.%n", sourceFrame.numLocals, sourceFrame.numStack, sourceFrame.numLocks));
            appendFrameInfo(errorMessage, false, sourceKinds);
            return error(method, encodedBci, errorMessage.toString());
        }

        /*
         * Validating the value kinds expected by the target frame is a subset of the source frame.
         */

        boolean validTarget = true;
        for (int i = 0; i < targetValues.length; i++) {
            JavaKind targetKind = targetValues[i].getKind();
            if (targetKind != JavaKind.Illegal) {
                if (targetKind != sourceKinds.get(i)) {
                    validTarget = false;
                    break;
                }
            }
        }

        if (!validTarget) {
            StringBuilder errorMessage = new StringBuilder();
            errorMessage.append(String.format("Deoptimization source frame is not a superset of the target frame.%n"));
            appendFrameInfo(errorMessage, true, Arrays.stream(targetValues).map(FrameInfoQueryResult.ValueInfo::getKind).collect(Collectors.toList()));
            appendFrameInfo(errorMessage, false, sourceKinds);
            return error(method, encodedBci, errorMessage.toString());
        }
        return false;
    }

    private static void appendFrameInfo(StringBuilder builder, boolean isTarget, List<JavaKind> javaKinds) {
        builder.append(String.format("***%s Frame***%n", isTarget ? "Target" : "Source"));
        for (int i = 0; i < javaKinds.size(); i++) {
            builder.append(String.format("index %d: %s%n", i, javaKinds.get(i)));
        }
    }

    private static boolean error(HostedMethod method, long encodedBci, String msg) {
        System.out.println(method.format("%H.%n(%p)") + ", encodedBci " + encodedBci + " (bci " + FrameInfoDecoder.readableBci(encodedBci) + "):" + System.lineSeparator() + msg);
        return true;
    }

    protected boolean verifyMethods(DebugContext debug, HostedUniverse hUniverse, CodeInfoEncoder codeInfoEncoder, CodeInfo codeInfo, ConstantAccess constantAccess) {
        /*
         * Run method verification in parallel to reduce computation time.
         */
        BigBang bb = hUniverse.getBigBang();
        CompletionExecutor executor = new CompletionExecutor(debug, bb);
        try {
            executor.init();
            executor.start();
            for (Pair<HostedMethod, CompilationResult> pair : getOrderedCompilations()) {
                HostedMethod method = pair.getLeft();
                executor.execute(_ -> CodeInfoEncoder.verifyMethod(method, pair.getRight(), method.getCodeAddressOffset(), codeSizeFor(method), codeInfo, constantAccess));
            }
            executor.complete();
        } catch (InterruptedException e) {
            throw VMError.shouldNotReachHere("Failed to verify methods");
        }
        codeInfoEncoder.verifyFrameInfo(codeInfo);
        return true;
    }

    /**
     * Patches and writes code, optionally releasing code-emission state. Callers may request release
     * only when no later consumers such as debug-info generation or platform unwind metadata remain.
     * Backends may release each compilation immediately after writing it, while relocations are
     * accumulating, or retain their own patching and writing phases internally.
     */
    public abstract void patchAndWriteCode(DebugContext debug, RelocatableBuffer buffer, ObjectFile objectFile, boolean releaseCodeEmissionState);

    /**
     * Clears per-compilation state after all target code bytes and relocation records have been
     * emitted. Callers must first exclude later consumers such as debug-info generation and
     * platform unwind metadata.
     */
    protected static void clearCodeEmissionState(List<Pair<HostedMethod, CompilationResult>> compilations) {
        for (Pair<HostedMethod, CompilationResult> pair : compilations) {
            pair.getRight().clearCodeEmissionState();
        }
    }

    public void writeConstants(NativeImageHeapWriter writer, RelocatableBuffer buffer) {
        dataSection.buildDataSection(buffer.getByteBuffer(), (position, constant) -> {
            if (constant instanceof TLABObjectHeaderConstant objectHeaderConstant) {
                writeTLABObjectHeader(buffer, position, objectHeaderConstant);
            } else {
                writer.writeReference(buffer, position, (JavaConstant) constant, "VMConstant: " + constant);
            }
        });
    }

    protected final void writeTLABObjectHeader(RelocatableBuffer buffer, int position, TLABObjectHeaderConstant constant) {
        JavaConstant hub = constant.hub();
        long hubOffsetFromHeapBase = imageHeap.getConstantInfo(hub).getOffset();
        VMError.guarantee(hubOffsetFromHeapBase != 0, "hub must be non-null: %s", hub);
        long targetValue = Heap.getHeap().getObjectHeader().encodeAsTLABObjectHeader(hubOffsetFromHeapBase);
        if (constant.getJavaKind() == JavaKind.Long) {
            buffer.getByteBuffer().putLong(position, targetValue);
        } else {
            buffer.getByteBuffer().putInt(position, NumUtil.safeToUInt(targetValue));
        }
    }

    public abstract NativeTextSectionImpl getTextSectionImpl(RelocatableBuffer buffer, ObjectFile objectFile, NativeImageCodeCache codeCache);

    public Path[] getCCInputFiles(Path tempDirectory, String imageName) {
        return new Path[]{tempDirectory.resolve(imageName + ObjectFile.getFilenameSuffix())};
    }

    public abstract List<ObjectFile.Symbol> getSymbols(ObjectFile objectFile);

    public void printCompilationResults() {
        String reportsPath = SubstrateOptions.reportsPath();
        ReportUtils.report("compilation results", reportsPath, "universe_compilation", "txt", this::printCompilationResults);
    }

    private void printCompilationResults(PrintWriter writer) {

        writer.println("--- compiled methods");
        for (Pair<HostedMethod, CompilationResult> pair : getOrderedCompilations()) {
            HostedMethod method = pair.getLeft();
            CompilationResult result = pair.getRight();
            writer.format("%8d %5d %s: frame %d%n", method.getCodeAddressOffset(), result.getTargetCodeSize(), method.getQualifiedName(), result.getTotalFrameSize());
        }
        writer.println("--- vtables:");
        for (HostedType type : imageHeap.hUniverse.getTypes()) {
            HostedMethod[] vtable = type.getVTable();
            for (int i = 0; i < vtable.length; i++) {
                HostedMethod method = vtable[i];
                if (method != null) {
                    CompilationResult comp = compilationResultFor(vtable[i]);
                    if (comp != null) {
                        writer.format("%d %s @ %d: %s = 0x%x%n", type.getTypeID(), type.toJavaName(false), i, method.format("%r %n(%p)"), method.getCodeAddressOffset());
                    }
                }
            }
        }

    }

    private static final class HostedFrameInfoCustomization extends FrameInfoEncoder.SourceFieldsFromMethod {
        int numDeoptEntryPoints;
        int numDuringCallEntryPoints;

        @Override
        protected JavaConstant virtualObjectHub(SharedType type, ConstantAccess access) {
            HostedType hostedType = (HostedType) type;
            return hostedType.getWrapped().getUniverse().lookup(hostedType.getHubConstant());
        }

        @Override
        protected boolean isPodInstanceClass(SharedType type) {
            return PodSupport.isPresent() && PodSupport.singleton().isPodClass(type);
        }

        @Override
        protected int computeSourceMethodFlags(ResolvedJavaMethod method, boolean isHidden, boolean isLambdaFormCompiled) {
            return FrameSourceInfo.MethodFlags.computeSourceMethodFlags(method.getModifiers(), isHidden, isLambdaFormCompiled, isInterpreterBytecodeHandlerStub(method));
        }

        private static boolean isInterpreterBytecodeHandlerStub(ResolvedJavaMethod method) {
            return InterpreterSupport.isEnabled() && InterpreterHostedSupport.singleton().isInterpreterBytecodeHandlerStub(method);
        }

        @Override
        protected boolean storeDeoptTargetMethod() {
            return false;
        }

        @Override
        protected void recordFrame(ResolvedJavaMethod method, Infopoint infopoint, boolean isDeoptEntry) {
            super.recordFrame(method, infopoint, isDeoptEntry);

            if (isDeoptEntry) {
                /* Collect number of entry points for later printing of statistics. */
                if (infopoint instanceof DeoptEntryInfopoint) {
                    numDeoptEntryPoints++;
                } else if (infopoint instanceof Call) {
                    numDuringCallEntryPoints++;
                } else {
                    throw shouldNotReachHereUnexpectedInput(infopoint); // ExcludeFromJacocoGeneratedReport
                }
            }
        }

        @Override
        protected boolean includeLocalValues(ResolvedJavaMethod method, Infopoint infopoint, boolean isDeoptEntry) {
            if (isDeoptEntry || ((HostedMethod) method).compilationInfo.canDeoptForTesting() || isInterpreterBytecodeHandlerStub(method)) {
                /*
                 * Need to restore locals from deoptimization source, or preserve the threaded
                 * handler arguments used by stack walking.
                 */
                return true;
            }

            BytecodeFrame topFrame = infopoint.debugInfo.frame();
            for (BytecodeFrame frame = topFrame; frame != null; frame = frame.caller()) {
                if (SubstrateCompilationDirectives.singleton().isFrameInformationRequired(frame.getMethod()) || isInterpreterBytecodeHandlerStub(frame.getMethod())) {
                    /*
                     * Somewhere in the inlining hierarchy is a method for which frame information
                     * was explicitly requested, or a threaded handler stub whose inlined Java
                     * handler owns the BCI needed during stack walking. For simplicity, we output
                     * frame information for all methods in the inlining chain.
                     *
                     * We require frame information, for example, for frames that must be visible to
                     * SubstrateStackIntrospection.
                     */
                    return true;
                }
            }

            return false;
        }

        @Override
        protected boolean isReadOnlyWhenDeoptimizing(ResolvedJavaMethod method, boolean isDeoptEntry) {
            /*
             * Deoptimization entries exist only in deoptimization targets, whose code runs only
             * after a deoptimization to them. Methods that deoptimize for testing deoptimize from
             * AOT code, without runtime compilation that would make the frames available first.
             */
            HostedMethod hostedMethod = (HostedMethod) method;
            return isDeoptEntry && hostedMethod.isDeoptTarget() && !hostedMethod.getMethodVariant(MethodVariant.ORIGINAL_METHOD).compilationInfo.canDeoptForTesting();
        }

        @Override
        protected FrameInfoEncoder.ValueRetentionPolicy getValueRetentionPolicy(ResolvedJavaMethod method, Infopoint infopoint, boolean isDeoptEntry) {
            return FrameInfoRetention.getValueRetentionPolicy((HostedMethod) method, isDeoptEntry, infopoint.debugInfo.frame());
        }

        @Override
        protected boolean isDeoptEntry(ResolvedJavaMethod method, CompilationResult compilation, Infopoint infopoint) {
            return DeoptimizationUtils.isDeoptEntry((HostedMethod) method, compilation, infopoint);
        }
    }

    public interface RuntimeMetadataEncoder {
        default void addClassesMetadata(List<HostedType> types, Function<HostedType, ResolvedJavaType[]> innerClasses) {
            for (HostedType type : types) {
                addClassMetadata(type, innerClasses.apply(type));
            }
        }

        void addClassMetadata(HostedType type, ResolvedJavaType[] reflectionClasses);

        void addReflectionFieldMetadata(HostedField sharedField, ConditionalRuntimeValue<ResolvedJavaField> reflectField);

        void addReflectionExecutableMetadata(HostedMethod sharedMethod, ConditionalRuntimeValue<ResolvedJavaMethod> reflectMethod, JavaConstant accessor);

        void addHeapAccessibleObjectMetadata(WrappedElement hostedElement, Annotated object, boolean registered);

        void addHidingFieldMetadata(AnalysisField analysisField, HostedType declType, String name, HostedType type, int modifiers);

        void addHidingMethodMetadata(AnalysisMethod analysisMethod, HostedType declType, String name, HostedType[] paramTypes, int modifiers, HostedType returnType);

        void addReachableFieldMetadata(HostedField field);

        void addReachableExecutableMetadata(HostedMethod method);

        void addNegativeFieldQueryMetadata(HostedType declaringClass, String fieldName);

        void addNegativeMethodQueryMetadata(HostedType declaringClass, String methodName, HostedType[] parameterTypes);

        void addNegativeConstructorQueryMetadata(HostedType declaringClass, HostedType[] parameterTypes);

        void addClassLookupError(HostedType declaringClass, Throwable exception);

        void addFieldLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException);

        void addMethodLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException);

        void addConstructorLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException);

        void addRecordComponentsLookupError(HostedType declaringClass, Throwable exception);

        void encodeAllAndInstall();
    }

    public interface ReflectionMetadataEncoderFactory {
        RuntimeMetadataEncoder create(SnippetReflectionProvider snippetReflection, CodeInfoEncoder.Encoders encoders, HostedMetaAccess hMetaAccess);
    }
}
