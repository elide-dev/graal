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

import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.function.RelocatedPointer;
import org.graalvm.word.WordBase;

import com.oracle.graal.pointsto.heap.HostedValuesProvider;
import com.oracle.graal.pointsto.heap.ImageHeapArray;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.heap.ImageHeapInstance;
import com.oracle.graal.pointsto.heap.ImageHeapPrimitiveArray;
import com.oracle.graal.pointsto.heap.ImageHeapRelocatableConstant;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.guest.staging.core.heap.FillerObject;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.DynamicHubCompanion;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.hosted.DynamicHubSupportFeature;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.hub.DynamicHubExtension;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.image.ImageHeap;
import com.oracle.svm.core.image.ImageHeapLayoutInfo;
import com.oracle.svm.core.image.ImageHeapLayouter;
import com.oracle.svm.core.image.ImageHeapObject;
import com.oracle.svm.core.image.ImageHeapPartition;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.strings.StringInternSupport;
import com.oracle.svm.guest.staging.meta.MethodOffset;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.util.HostedStringDeduplication;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.DeadlockWatchdog;
import com.oracle.svm.hosted.HostedConfiguration;
import com.oracle.svm.hosted.NativeImageOptions;
import com.oracle.svm.hosted.ameta.SVMHostedValueProvider;
import com.oracle.svm.hosted.config.DynamicHubLayout;
import com.oracle.svm.hosted.config.HybridLayout;
import com.oracle.svm.hosted.heap.ImageHeapObjectAdder;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.hosted.imagelayer.LayeredFieldValueTransformerSupport;
import com.oracle.svm.hosted.meta.HostedArrayClass;
import com.oracle.svm.hosted.meta.HostedClass;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedInstanceClass;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.meta.MaterializedConstantFields;
import com.oracle.svm.hosted.meta.PatchedWordConstant;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.graal.compiler.debug.DebugOptions;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * This class keeps track of all objects that should be part of the native image heap. It should not
 * make any assumptions about the final layout of the image heap.
 */
public final class NativeImageHeap implements ImageHeap {
    /** A pseudo-partition for base layer objects, see {@link BaseLayerPartition}. */
    private static final ImageHeapPartition BASE_LAYER_PARTITION = new BaseLayerPartition();

    /** Deterministic field order: by declaring class name, then field name. */
    private static final Comparator<HostedField> DETERMINISTIC_FIELD_COMPARATOR = Comparator.comparing((HostedField field) -> field.getDeclaringClass().toJavaName(true))
                    .thenComparing(HostedField::getName);

    public final AnalysisUniverse aUniverse;
    public final HostedUniverse hUniverse;
    public final HostedMetaAccess hMetaAccess;
    public final HostedConstantReflectionProvider hConstantReflection;
    public final ObjectLayout objectLayout;
    public final DynamicHubLayout dynamicHubLayout;
    public final ImageHeapReasonSupport reasonSupport = ImageHeapReasonSupport.singleton();

    private final ImageHeapLayouter heapLayouter;
    private final int minInstanceSize;
    private final int minArraySize;
    private final int fillerArrayBaseOffset;

    private final boolean layeredBuild = ImageLayerBuildingSupport.buildingImageLayer();
    private final boolean initialLayerBuild = layeredBuild && ImageLayerBuildingSupport.buildingInitialLayer();
    private final LayeredFieldValueTransformerSupport layeredFieldValueTransformerSupport = layeredBuild ? LayeredFieldValueTransformerSupport.singleton() : null;

    /**
     * Constant IDs are unique within the image build and shared by the compressed and uncompressed
     * views of each constant. Index by ID so traversing an edge does not have to materialize an
     * uncompressed constant or hash its backing hosted object. Allocate pages on demand because
     * analysis creates constants that never enter this heap. Keep traversal in insertion order,
     * independently of the order in which parallel analysis allocated IDs.
     */
    private static final class ObjectInfos {
        private static final int PAGE_BITS = 10;
        private static final int PAGE_SIZE = 1 << PAGE_BITS;
        private final List<ObjectInfo[]> pages = new ArrayList<>();
        private final List<ObjectInfo> ordered = new ArrayList<>();

        ObjectInfo get(ImageHeapConstant constant) {
            int id = ImageHeapConstant.getConstantID(constant);
            int index = id >>> PAGE_BITS;
            ObjectInfo[] page = index < pages.size() ? pages.get(index) : null;
            ObjectInfo info = page == null ? null : page[id & (PAGE_SIZE - 1)];
            assert info == null || info.constant.getConstantData() == constant.getConstantData();
            return info;
        }

        void add(ObjectInfo info) {
            int id = ImageHeapConstant.getConstantID(info.constant);
            int index = id >>> PAGE_BITS;
            while (index >= pages.size()) {
                pages.add(null);
            }
            ObjectInfo[] page = pages.get(index);
            if (page == null) {
                page = new ObjectInfo[PAGE_SIZE];
                pages.set(index, page);
            }
            int slot = id & (PAGE_SIZE - 1);
            VMError.guarantee(page[slot] == null, "Found an existing object info associated to constant %s", info.constant);
            page[slot] = info;
            ordered.add(info);
        }
    }

    private ObjectInfos objects = new ObjectInfos();
    private int objectCountAfterRelease = -1;

    /** Objects that must not be written to the native image heap. */
    private Set<JavaConstant> blacklist = new HashSet<>();

    /** A map from hosted classes to classes that have hybrid layouts in the native image heap. */
    private Map<HostedClass, HybridLayout> hybridLayouts = new HashMap<>();

    /** Preserve the original guest references, including identity with string literals. */
    private Map<String, JavaConstant> internedStrings = new HashMap<>();
    private final ResolvedJavaMethod intern = GuestAccess.get().lookupMethod(GuestAccess.elements().java_lang_String, "intern");

    // The compiled builder's DynamicHub.class literal already denotes java.lang.Class.
    private final ResolvedJavaType guestHubType = DynamicHubUtils.guestType();
    private final ResolvedJavaMethod getInitializationInfo = GuestAccess.get().lookupMethod(guestHubType, "getClassInitializationInfo");

    // Phase variables.
    private final Phase addObjectsPhase = Phase.factory();
    private final Phase internStringsPhase = Phase.factory();

    /** A queue of objects that need to be added to the native image heap, to avoid recursion. */
    private Deque<AddObjectData> addObjectWorklist = new ArrayDeque<>();

    /**
     * Actually adding an object to the image heap can be delayed until later, e.g., to add certain
     * objects together to improve their access locality. In this case, the reason associated with
     * the late constant must be added to the {@link ObjectReachabilityInfo} after the object's
     * {@link ObjectInfo} has been added. This work list stores such pending operations. This is
     * currently used for interned strings, which are all added late to improve locality.
     */
    private List<AddLateToObjectReachabilityInfoData> addLateToObjectReachabilityInfoWorklist = new ArrayList<>();

    /** Constants for objects that are known to be immutable in the image heap. */
    private Set<ImageHeapConstant> knownImmutableObjects = new HashSet<>();

    /** For diagnostic purpose only. */
    Map<ObjectInfo, ObjectReachabilityInfo> objectReachabilityInfo = null;

    /**
     * The {@code String.hash} field if strings can be written without an identity hash code slot,
     * see {@link ImageHeapValueIdentityHashCodes}; null otherwise.
     */
    private final HostedField stringHashField;

    /**
     * True if immutable byte arrays can be written without an identity hash code slot, see
     * {@link ImageHeapValueIdentityHashCodes}.
     */
    private final boolean valueIdentityHashCodes;

    public NativeImageHeap(AnalysisUniverse aUniverse, HostedUniverse hUniverse, HostedMetaAccess hMetaAccess, HostedConstantReflectionProvider hConstantReflection, ImageHeapLayouter heapLayouter) {
        this.aUniverse = aUniverse;
        this.hUniverse = hUniverse;
        this.hMetaAccess = hMetaAccess;
        this.hConstantReflection = hConstantReflection;

        this.objectLayout = ObjectLayout.singleton();
        this.heapLayouter = heapLayouter;

        this.minInstanceSize = objectLayout.getMinImageHeapInstanceSize();
        this.minArraySize = objectLayout.getMinImageHeapArraySize();
        this.fillerArrayBaseOffset = ObjectLayoutCompilerSupport.getArrayBaseOffset(objectLayout, JavaKind.Int);
        assert assertFillerObjectSizes();

        dynamicHubLayout = DynamicHubLayout.singleton();

        if (ImageHeapConnectedComponentsFeature.Options.PrintImageHeapConnectedComponents.getValue()) {
            this.objectReachabilityInfo = new IdentityHashMap<>();
        }

        this.valueIdentityHashCodes = ImageHeapValueIdentityHashCodes.isEnabled();
        this.stringHashField = valueIdentityHashCodes ? lookupStringHashField(hMetaAccess) : null;
    }

    private static HostedField lookupStringHashField(HostedMetaAccess metaAccess) {
        HostedType stringType = metaAccess.lookupJavaType(String.class);
        if (stringType.isInstantiated()) {
            for (HostedField field : stringType.getInstanceFields(true)) {
                /* The value must be written to the image heap, and it is read at run time. */
                if (field.getName().equals("hash") && field.getJavaKind() == JavaKind.Int && field.isRead() && field.hasLocation()) {
                    return field;
                }
            }
        }
        return null;
    }

    /**
     * Returns true if the string can be written without an identity hash code slot, see
     * {@link ImageHeapValueIdentityHashCodes}.
     */
    private boolean hasIdentityHashCodeFromValue(JavaConstant constant, HostedClass clazz, int identityHashCode) {
        if (stringHashField == null || !clazz.equals(stringHashField.getDeclaringClass())) {
            return false;
        }
        int stringHash = hConstantReflection.readConstantField(stringHashField, constant).asInt();
        return ImageHeapValueIdentityHashCodes.canDeriveFromValue(stringHash, identityHashCode);
    }

    /**
     * Returns true if the array can be written without an identity hash code slot, see
     * {@link ImageHeapValueIdentityHashCodes}. Only immutable byte arrays qualify: they are placed in
     * a read-only partition, so the contents from which the identity hash code is derived never
     * change at run time.
     */
    private boolean hasIdentityHashCodeFromValue(JavaConstant constant, HostedArrayClass clazz, boolean immutable, int identityHashCode) {
        if (!valueIdentityHashCodes || !immutable || clazz.getComponentType().getStorageKind() != JavaKind.Byte || !(constant instanceof ImageHeapPrimitiveArray array)) {
            return false;
        }
        byte[] contents = hUniverse.getSnippetReflection().asObject(byte[].class, array.getArray());
        return contents != null && ImageHeapValueIdentityHashCodes.canDeriveFromValue(contents, identityHashCode);
    }

    @Override
    public Iterable<ObjectInfo> getObjects() {
        return requireObjectInfos().ordered;
    }

    public Stream<ObjectInfo> streamObjects() {
        return requireObjectInfos().ordered.stream();
    }

    public int getObjectCount() {
        return objects != null ? objects.ordered.size() : objectCountAfterRelease;
    }

    private Stream<ObjectInfo> getCurrentLayerObjects() {
        return streamObjects().filter(o -> !o.constant.isWrittenInPreviousLayer());
    }

    public int getCurrentLayerObjectCount() {
        /* The object map is only released for non-layered images, where every object is local. */
        return objects != null ? (int) getCurrentLayerObjects().count() : objectCountAfterRelease;
    }

    public ObjectInfo getObjectInfo(Object obj) {
        JavaConstant constant = hUniverse.getSnippetReflection().forObject(obj);
        VMError.guarantee(constant instanceof ImageHeapConstant, "Expected an ImageHeapConstant, found %s", constant);
        return requireObjectInfos().get((ImageHeapConstant) constant);
    }

    /**
     * Like {@link #getObjectInfo}, but returns {@code null} if the object is not represented by an
     * image heap constant, e.g., because an object replacer replaces it with {@code null}.
     */
    public ObjectInfo getObjectInfoIfPresent(Object obj) {
        JavaConstant constant = hUniverse.getSnippetReflection().forObject(obj);
        return constant instanceof ImageHeapConstant imageConstant ? requireObjectInfos().get(imageConstant) : null;
    }

    public ObjectInfo getConstantInfo(JavaConstant constant) {
        VMError.guarantee(constant instanceof ImageHeapConstant, "Expected an ImageHeapConstant, found %s", constant);
        return requireObjectInfos().get((ImageHeapConstant) constant);
    }

    private ObjectInfos requireObjectInfos() {
        VMError.guarantee(objects != null, "Image heap object metadata was released after image writing preparation.");
        return objects;
    }

    protected HybridLayout getHybridLayout(HostedClass clazz) {
        VMError.guarantee(hybridLayouts != null, "Hybrid layouts were released after heap writing.");
        return hybridLayouts.get(clazz);
    }

    protected boolean isBlacklisted(ImageHeapConstant obj) {
        VMError.guarantee(blacklist != null, "Heap blacklist was released after heap writing.");
        return obj.isBackedByHostedObject() && blacklist.contains(obj.getHostedObject());
    }

    public ImageHeapLayouter getLayouter() {
        return heapLayouter;
    }

    public boolean hasDuplicateObjects() {
        return streamObjects().distinct().count() != getObjectCount();
    }

    /**
     * Determines how references are represented in the serialized image heap. Normal native
     * images use a nonzero base and can store heap-base-relative offsets directly. Web Image uses
     * a zero-base encoding and places its heap at a nonzero address in linear memory, so
     * {@link NativeImageHeapWriter} must instead emit relocations that Web Image resolves after
     * choosing the heap address.
     */
    @Fold
    static boolean usesHeapBase() {
        return ImageSingletons.lookup(CompressEncoding.class).hasBase();
    }

    public void addInitialObjects() {
        addObjectsPhase.allow();
        internStringsPhase.allow();

        if (ImageSingletons.contains(ImageHeapObjectAdder.class)) {
            ImageSingletons.lookup(ImageHeapObjectAdder.class).addInitialObjects(this, hUniverse);
        }

        addStaticFields();
    }

    public void addTrailingObjects() {
        // Process any remaining objects on the worklist, especially that might intern strings.
        processAddObjectWorklist();

        HostedField hostedField = hUniverse.optionalLookup(StringInternSupport.getInternedStringsField(hMetaAccess.getWrapped()));
        boolean usesInternedStrings = hostedField != null && hostedField.isReachable();
        if (usesInternedStrings) {
            /*
             * Ensure that the hubs of the classes used for the interned strings are written and
             * process any objects that were transitively added to the heap.
             */
            StringInternSupport.forEachContainerClass(clazz -> {
                addConstant(hConstantReflection.asJavaClass(hMetaAccess.lookupJavaType(clazz)), false, reasonSupport.internedStringsTable());
            });
            processAddObjectWorklist();
            /*
             * We are no longer allowed to add new interned strings, because that would modify the
             * table we are about to write.
             */
            internStringsPhase.disallow();
            /*
             * By now, all interned Strings have been added to our internal interning table.
             * Populate the VM configuration with this table, and ensure it is part of the heap.
             */
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                var internSupport = ImageSingletons.lookup(StringInternSupport.class);
                internSupport.layeredSetImageInternedStrings(internedStrings.keySet());
                if (ImageLayerBuildingSupport.buildingSharedLayer()) {
                    HostedImageLayerBuildingSupport.singleton().getWriter().setInternedStringsIdentityMap(internSupport.getInternedStringsIdentityMap());
                }
            } else {
                GuestAccess guest = GuestAccess.get();
                /*
                 * Sort the host keys we already have. Sorting in the guest would interpret every
                 * comparison. Only the original guest strings belong in the image's lookup table.
                 */
                JavaConstant[] sorted = internedStrings.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).toArray(JavaConstant[]::new);
                JavaConstant strings = guest.asArrayConstant(guest.elements.java_lang_String, sorted);
                var support = guest.lookupType(StringInternSupport.class);
                guest.invokeStatic(guest.lookupMethod(support, "setSortedImageInternedStrings", String[].class), strings);
            }
            /* Manually snapshot the interned strings storage. */
            GuestAccess guest = GuestAccess.get();
            JavaConstant storage = guest.invokeStatic(guest.lookupMethod(guest.lookupType(StringInternSupport.class), "getContainerObjects"));
            guest.asGuestArrayElements(storage, guest.elements.java_lang_Object).forEach(obj -> {
                ImageHeapScanner scanner = aUniverse.getHeapScanner();
                scanner.rescanConstant(obj, ImageHeapScanner.LATE_SCAN);
                addConstant(scanner.createImageHeapConstant(obj, ImageHeapScanner.LATE_SCAN), true, reasonSupport.internedStringsTable());
            });
            /*
             * Transitively add interned strings to the image heap. Interned strings are added after
             * their container objects to improve locality in the final heap layout, relying on the
             * order in which they are discovered.
             */
            processAddObjectWorklist();
        } else {
            internStringsPhase.disallow();
        }

        processAddLateToObjectReachabilityInfoWorklist();
        addObjectsPhase.disallow();
        assert addObjectWorklist.isEmpty() : "Heap model finalized with pending objects: " + addObjectWorklist.size();
        assert addLateToObjectReachabilityInfoWorklist.isEmpty() : "Heap model finalized with pending late constants: " + addLateToObjectReachabilityInfoWorklist.size();
        /*
         * Object discovery is closed here. The remaining heap-layout and heap-write phases use the
         * ObjectInfo entries in objects; discovery worklists and construction-only caches are no
         * longer consulted.
         */
        clearAddObjectsState();
    }

    private void clearAddObjectsState() {
        /* Discovery is closed: unlike reusable collections, these fields have no later readers. */
        addObjectWorklist = null;
        addLateToObjectReachabilityInfoWorklist = null;
        internedStrings = null;
        knownImmutableObjects = null;
    }

    void clearWriteHeapState() {
        /*
         * The writer still consults the blacklist assertion and hybrid layouts while emitting object
         * contents. Once the heap contents have been written, this state is no longer needed.
         * Diagnostics may retain inclusion reasons without retaining these write-only caches.
         */
        VMError.guarantee(blacklist != null && hybridLayouts != null, "Heap-write state was already released.");
        clearObjectInclusionReasonsAfterHeapWrite();
        blacklist = null;
        hybridLayouts = null;
    }

    /**
     * Clears diagnostic object-inclusion chains after the heap writer has emitted all object and
     * static-field contents. Image layers, heap diagnostics and native-debug logging continue to
     * consume these chains.
     */
    private void clearObjectInclusionReasonsAfterHeapWrite() {
        /*
         * NativeImageDebugInfoProvider logs provenance in beforeImageWrite. Conservatively keep
         * reasons for native-debug logging, without extending their lifetime for ordinary -g builds.
         */
        if (ImageLayerBuildingSupport.buildingImageLayer() ||
                        NativeImageOptions.PrintHeapHistogram.getValue() ||
                        ImageHeapConnectedComponentsFeature.Options.PrintImageHeapConnectedComponents.getValue() ||
                        (SubstrateOptions.useDebugInfoGeneration() && DebugOptions.Log.getValue(HostedOptionValues.singleton().get()) != null)) {
            return;
        }
        DeadlockWatchdog watchdog = DeadlockWatchdog.singleton();
        int visited = 0;
        for (ObjectInfo info : requireObjectInfos().ordered) {
            if ((visited++ & 1023) == 0) {
                watchdog.recordActivity();
            }
            info.clearMainReason();
        }
    }

    /**
     * Releases the complete image-heap model once all consumers that inspect heap contents have
     * finished. The object-file writer and linker only consume the already-written object-file
     * sections, so they do not need {@link ObjectInfo} or its construction metadata.
     * <p>
     * Image layers persist heap metadata after image creation, and connected-components reporting
     * traverses the model in {@code afterImageWrite}; both therefore retain the model.
     * Object counts and scalar partition metadata remain available after release. Once released,
     * object lookups, iteration, and a second release are invalid.
     */
    void releaseAfterImageWritePreparation() {
        if (ImageLayerBuildingSupport.buildingImageLayer() || ImageHeapConnectedComponentsFeature.Options.PrintImageHeapConnectedComponents.getValue()) {
            return;
        }

        VMError.guarantee(objectReachabilityInfo == null, "Heap reachability data is only retained for connected-components reporting.");
        VMError.guarantee(objects != null, "Image heap object metadata was already released.");

        objectCountAfterRelease = objects.ordered.size();
        reasonSupport.releaseObjectReferences();
        heapLayouter.releaseObjectReferences();
        objects = null;
    }

    /**
     * Bypass shadow heap reading for inlined fields. These fields are not actually present in the
     * image (their value is inlined) and are not present in the shadow heap either.
     */
    public JavaConstant readInlinedFieldAsConstant(HostedField field, JavaConstant receiver) {
        VMError.guarantee(HostedConfiguration.isInlinedField(field), "Expected an inlined field, found %s", field);
        JavaConstant hostedReceiver = ((ImageHeapInstance) receiver).getHostedObject();
        /* Use the HostedValuesProvider to get direct access to hosted values. */
        HostedValuesProvider hostedValuesProvider = aUniverse.getHostedValuesProvider();
        return hostedValuesProvider.readFieldValueWithReplacement(field.getWrapped(), hostedReceiver);
    }

    /** {@link #readInlinedFieldAsConstant}, extracting the object from the {@link JavaConstant}. */
    public Object readInlinedField(HostedField field, JavaConstant receiver) {
        JavaConstant constant = readInlinedFieldAsConstant(field, receiver);
        return hUniverse.getSnippetReflection().asObject(Object.class, constant);
    }

    private void addStaticFields() {
        addConstant(hUniverse.getStaticFieldsBase(false), false, reasonSupport.staticObjectFields());
        addConstant(hUniverse.getStaticFieldsBase(true), false, reasonSupport.staticPrimitiveFields());

        /*
         * We only have empty holder arrays for the static fields, so we need to add static object
         * fields manually.
         */
        List<HostedField> deterministicFieldOrderForConstantLayout = new ArrayList<>(hUniverse.getFields());
        deterministicFieldOrderForConstantLayout.sort(DETERMINISTIC_FIELD_COMPARATOR);
        for (HostedField field : deterministicFieldOrderForConstantLayout) {
            if (field.getWrapped().installableInLayer() && Modifier.isStatic(field.getModifiers()) && field.hasLocation() && field.getType().getStorageKind() == JavaKind.Object && field.isRead()) {
                assert field.isWritten() || !field.isValueAvailable(null) || MaterializedConstantFields.singleton().contains(field.wrapped);
                /* GR-56699 currently static fields cannot be ImageHeapRelocatableConstants. */
                addConstant(hConstantReflection.readConstantField(field, null), false, reasonSupport.staticField(field));
            }
        }
    }

    /** Registers {@code object} as immutable. */
    public void registerAsImmutable(ImageHeapConstant object) {
        VMError.guarantee(addObjectsPhase.isBefore(), "Registering immutable object after heap construction started: %s", addObjectsPhase);
        AnalysisError.guarantee(object != null && object.isBackedByHostedObject(), "Cannot register a null or unbacked image heap constant as immutable: %s", object);
        registerImageHeapConstantAsImmutable(object);
    }

    /** Records an image-heap constant as immutable. */
    private void registerImageHeapConstantAsImmutable(ImageHeapConstant object) {
        knownImmutableObjects.add((ImageHeapConstant) CompressibleConstant.uncompress(object));
    }

    /**
     * Registers {@code root} and the transitively included objects reachable through its fields and
     * array elements as immutable.
     */
    public void registerAsImmutable(ImageHeapConstant root, Predicate<ImageHeapConstant> includeObject) {
        VMError.guarantee(addObjectsPhase.isBefore(), "Registering immutable object after heap construction started: %s", addObjectsPhase);
        AnalysisError.guarantee(root != null && root.isBackedByHostedObject(), "Cannot register a null or unbacked image heap constant as immutable: %s", root);
        Deque<ImageHeapConstant> worklist = new ArrayDeque<>();
        Set<ImageHeapConstant> registeredObjects = new HashSet<>();

        ImageHeapConstant uncompressedRoot = (ImageHeapConstant) CompressibleConstant.uncompress(root);
        registeredObjects.add(uncompressedRoot);
        worklist.push(uncompressedRoot);
        while (!worklist.isEmpty()) {
            ImageHeapConstant current = worklist.pop();
            registerImageHeapConstantAsImmutable(current);
            current.ensureReaderInstalled();

            AnalysisType currentType = current.getType();
            if (current instanceof ImageHeapArray array) {
                if (!currentType.getComponentType().getJavaKind().isPrimitive()) {
                    for (int index = 0; index < array.getLength(); index++) {
                        addToWorklist(array.readElementValue(index), includeObject, worklist, registeredObjects);
                    }
                }
            } else if (current instanceof ImageHeapInstance instance) {
                for (ResolvedJavaField javaField : currentType.getInstanceFields(true)) {
                    AnalysisField field = (AnalysisField) javaField;
                    if (field.isAccessed() && field.getStorageKind() == JavaKind.Object) {
                        addToWorklist(instance.readFieldValue(field), includeObject, worklist, registeredObjects);
                    }
                }
            } else {
                throw VMError.shouldNotReachHere("Unexpected image heap constant: " + current);
            }
        }
    }

    private void addToWorklist(JavaConstant constant, Predicate<ImageHeapConstant> includeObject, Deque<ImageHeapConstant> worklist, Set<ImageHeapConstant> registeredObjects) {
        if (!(constant instanceof ImageHeapConstant imageHeapConstant) || !imageHeapConstant.isBackedByHostedObject()) {
            return;
        }
        imageHeapConstant = (ImageHeapConstant) CompressibleConstant.uncompress(imageHeapConstant);
        if (registeredObjects.contains(imageHeapConstant)) {
            return;
        }
        AnalysisType type = imageHeapConstant.getType();
        if (GuestAccess.elements().java_lang_Class.isAssignableFrom(type) || hConstantReflection.asJavaType(imageHeapConstant) != null ||
                        guestHubType.isAssignableFrom(OriginalClassProvider.getOriginalType(type))) {
            /* Classes are handled specially, some fields of them are immutable and some are not. */
            return;
        }
        if (includeObject.test(imageHeapConstant)) {
            registeredObjects.add(imageHeapConstant);
            worklist.push(imageHeapConstant);
        }
    }

    /**
     * If necessary, add an object to the model of the native image heap.
     *
     * Various transformations are done from objects in the hosted heap to the native image heap.
     * Not every object is added to the heap, for various reasons.
     */
    public void addObject(final Object original, boolean immutableFromParent, final Object reason) {
        addConstant(hUniverse.getSnippetReflection().forObject(original), immutableFromParent, reason);
    }

    public void addConstant(final JavaConstant constant, boolean immutableFromParent, final Object reason) {
        VMError.guarantee(addObjectsPhase.isAllowed(), "Objects can only be added during heap construction. Phase: %s, reason: %s", addObjectsPhase, reason);
        VMError.guarantee(!(constant instanceof ImageHeapRelocatableConstant), "ImageHeapRelocatableConstants cannot be added to the image heap: %s", constant);

        if (constant.getJavaKind().isPrimitive() || constant.isNull() || hMetaAccess.isInstanceOf(constant, WordBase.class)) {
            return;
        }

        /* Check hubs and compute identity hashes once per object, retaining every incoming edge. */
        JavaConstant uncompressed = CompressibleConstant.uncompress(constant);
        ObjectInfo existing = getConstantInfo(uncompressed);
        if (existing != null) {
            addToObjectReachabilityInfo(existing, reason);
            return;
        }

        if (hMetaAccess.isInstanceOf(uncompressed, Class.class)) {
            JavaConstant hub = ((ImageHeapConstant) uncompressed).getHostedObject();
            if (GuestAccess.get().invoke(getInitializationInfo, hub).isNull()) {
                /*
                 * All DynamicHub instances written into the image heap must have a
                 * ClassInitializationInfo, otherwise we can get a NullPointerException at run time.
                 * When this check fails, then the DynamicHub has not been seen during static
                 * analysis. Since many other objects are reachable from the DynamicHub
                 * (annotations, enum values, ...) this can also mean that types are used in the
                 * image that the static analysis has not seen - so this check actually protects
                 * against much more than just missing class initialization information.
                 */
                AnalysisType representedType = hUniverse.hostVM().lookupType(hub);
                throw reportIllegalType(representedType, reason, "Missing class initialization info for " + representedType.toJavaName() + " type.");
            }
        }

        int identityHashCode = computeIdentityHashCode(uncompressed);
        VMError.guarantee(identityHashCode != 0, "0 is used as a marker value for 'hash code not yet computed'");

        if (uncompressed instanceof ImageHeapConstant image && image.isBackedByHostedObject()) {
            aUniverse.getHeapScanner().maybeForceHashCodeComputation(uncompressed);
            if (hMetaAccess.isInstanceOf(uncompressed, String.class)) {
                boolean interned = handleImageString(image.getHostedObject());
                if (interned && !isPreviousLayerConstant(constant)) {
                    assert internStringsPhase.isAllowed() : "Current-layer interned strings cannot be added to the image heap at stage " + internStringsPhase;
                    addLateToObjectReachabilityInfo(constant, reason);
                    return;
                }
            }
        }

        addObjectToImageHeap(uncompressed, immutableFromParent, identityHashCode, reason);
    }

    private void addLateToObjectReachabilityInfo(JavaConstant constant, Object reason) {
        if (objectReachabilityInfo != null) {
            addLateToObjectReachabilityInfoWorklist.add(new AddLateToObjectReachabilityInfoData(constant, reason));
        }
    }

    private void addToObjectReachabilityInfo(ObjectInfo existing, Object reason) {
        if (objectReachabilityInfo != null) {
            objectReachabilityInfo.get(existing).addReason(reachabilityReason(reason));
        }
    }

    private Object referenceReason(ObjectInfo source, Object inclusionReason) {
        return objectReachabilityInfo == null ? inclusionReason : new ObjectReferenceReason(source, inclusionReason);
    }

    private static Object inclusionReason(Object reason) {
        return reason instanceof ObjectReferenceReason reference ? reference.inclusionReason() : reason;
    }

    private static Object reachabilityReason(Object reason) {
        return reason instanceof ObjectReferenceReason reference ? reference.source() : reason;
    }

    private int computeIdentityHashCode(JavaConstant constant) {
        return hConstantReflection.identityHashCode(constant);
    }

    @Override
    public int countPatchAndVerifyDynamicHubs() {
        JavaConstant refMap = aUniverse.getHeapScanner().getImageHeapConstant(DynamicHubSupportFeature.referenceMapEncoding());
        ObjectInfo refMapInfo = getConstantInfo(refMap);
        GuestAccess guest = GuestAccess.get();
        var initializeOffset = guest.lookupMethod(guestHubType, "initializeReferenceMapCompressedOffset", long.class);
        long currentLayerRefMapDataStart = refMapInfo.getOffset() + ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), JavaKind.Byte);

        ObjectHeader objHeader = Heap.getHeap().getObjectHeader();
        int count = 0;
        for (ObjectInfo o : getObjects()) {
            if (!o.constant.isWrittenInPreviousLayer() && o.isDynamicHub()) {
                guest.invoke(initializeOffset, o.constant.getHostedObject(), JavaConstant.forLong(currentLayerRefMapDataStart));

                objHeader.verifyDynamicHubOffset(o.getOffset());
                count++;
            }
        }
        return count;
    }

    /**
     * Adds an object to the image heap that tries to span {@code size} bytes. Note that there is no
     * guarantee that the created object will exactly span {@code size} bytes. If it is not possible
     * to create an object with {@code size} bytes, the next smaller object that can be allocated is
     * added to the image heap instead. If {@code size} is smaller than the smallest possible
     * object, no object is added to the image heap and null is returned.
     */
    @Override
    public ObjectInfo addFillerObject(int size) {
        if (size >= minArraySize) {
            int elementSize = ObjectLayoutCompilerSupport.getArrayIndexScale(objectLayout, JavaKind.Int);
            assert fillerArrayBaseOffset % elementSize == 0;
            int arrayLength = (size - fillerArrayBaseOffset) / elementSize;
            assert ObjectLayoutCompilerSupport.getArraySize(objectLayout, JavaKind.Int, arrayLength, true) == size;
            return addLateFiller(GuestAccess.get().createPrimitiveArray(JavaKind.Int, arrayLength), size);
        } else if (size >= minInstanceSize) {
            return addLateFiller(JVMCIReflectionUtil.newInstance(GuestAccess.get().lookupType(FillerObject.class)), minInstanceSize);
        } else {
            return null;
        }
    }

    /* Fillers have no outgoing references and their exact layout is known at allocation time. */
    private ObjectInfo addLateFiller(JavaConstant filler, int size) {
        JavaConstant constant = scanLateObject(filler);
        HostedClass type = (HostedClass) hMetaAccess.lookupJavaType(constant);
        return addToImageHeap(constant, type, size, computeIdentityHashCode(constant), reasonSupport.fillerObject());
    }

    /** Like a filler, a primitive array added during layout has no outgoing references. */
    public ObjectInfo addLatePrimitiveArray(JavaConstant array, Object reason) {
        ImageHeapPrimitiveArray constant = (ImageHeapPrimitiveArray) scanLateObject(array);
        HostedArrayClass type = (HostedArrayClass) hMetaAccess.lookupJavaType(constant);
        long size = ObjectLayoutCompilerSupport.getArraySize(objectLayout, type.getComponentType().getStorageKind(), constant.getLength(), true);
        return addToImageHeap(constant, type, size, computeIdentityHashCode(constant), reason);
    }

    private JavaConstant scanLateObject(JavaConstant object) {
        ImageHeapScanner scanner = aUniverse.getHeapScanner();
        scanner.rescanConstant(object, ImageHeapScanner.LATE_SCAN);
        return scanner.createImageHeapConstant(object, ImageHeapScanner.LATE_SCAN);
    }

    private boolean assertFillerObjectSizes() {
        assert minArraySize == ObjectLayoutCompilerSupport.getArraySize(objectLayout, JavaKind.Int, 0, true);

        HostedInstanceClass filler = (HostedInstanceClass) hMetaAccess.lookupJavaType(FillerObject.class);
        assert pureInstanceSize(filler) == minInstanceSize;

        assert minInstanceSize * 2 >= minArraySize : "otherwise, we might need more than one non-array object";

        return true;
    }

    private boolean handleImageString(JavaConstant string) {
        if (!internStringsPhase.isAllowed()) {
            return false;
        }
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            /* Intern a copy so that previously uninterned strings remain distinguishable. */
            JavaConstant copy = guest.invoke(guest.elements.java_lang_String_init_String, null, string);
            if (!guest.invoke(intern, copy).equals(string)) {
                return false;
            }
        } else if (!HostedStringDeduplication.isInternedString(guest.asHostString(string))) {
            return false;
        }
        internedStrings.put(guest.asHostString(string), string);
        return true;
    }

    /**
     * It has been determined that an object should be added to the model of the native image heap.
     * This is the mechanics of recursively adding the object and all its fields and array elements
     * to the model of the native image heap.
     */
    private void addObjectToImageHeap(final JavaConstant constant, boolean immutableFromParent, final int identityHashCode, final Object reason) {

        final HostedType type = hMetaAccess.lookupJavaType(constant);
        final JavaConstant hub = hConstantReflection.asJavaClass(type);
        final ObjectInfo info;

        boolean immutable = immutableFromParent || isKnownImmutableConstant(constant);
        boolean written = false;
        boolean references = false;
        boolean relocatable = false;
        boolean patched = false; /* always false when !layeredBuild */

        if (!type.isInstantiated()) {
            StringBuilder msg = new StringBuilder();
            msg.append("Image heap writing found an object whose type was not marked as instantiated by the static analysis: ");
            msg.append(type.toJavaName(true)).append("  (").append(type).append(")");
            msg.append(System.lineSeparator()).append("  reachable through:").append(System.lineSeparator());
            reasonSupport.fillReasonStack(msg, inclusionReason(reason));
            VMError.shouldNotReachHere(msg.toString());
        }

        if (type.isInstanceClass()) {
            final HostedInstanceClass clazz = (HostedInstanceClass) type;
            // If the type has a monitor field, it has a reference field that is written.
            if (clazz.getMonitorFieldOffset() >= 0) {
                written = true;
                references = true;
                // also not immutable: users of registerAsImmutable() must take precautions
            }

            Set<HostedField> ignoredFields;
            JavaConstant hybridArray;
            final long size;
            boolean identityHashCodeFromValue = false;

            if (dynamicHubLayout.isDynamicHub(clazz)) {
                /*
                 * DynamicHubs' typeIdSlots and vTable fields are written within the object. They
                 * can never be duplicated, i.e. written as a separate object. We use the blacklist
                 * to check this.
                 */
                if (SubstrateOptions.useClosedTypeWorldHubLayout()) {
                    JavaConstant typeIDSlots = readInlinedFieldAsConstant(dynamicHubLayout.closedTypeWorldTypeCheckSlotsField, constant);
                    assert typeIDSlots.isNonNull() : "Cannot read value for field " + dynamicHubLayout.closedTypeWorldTypeCheckSlotsField.format("%H.%n");
                    blacklist.add(typeIDSlots);
                } else {
                    if (SubstrateUtil.assertionsEnabled()) {
                        JavaConstant typeIDSlots = readInlinedFieldAsConstant(dynamicHubLayout.closedTypeWorldTypeCheckSlotsField, constant);
                        assert typeIDSlots.isNull() : typeIDSlots;
                    }
                }

                JavaConstant vTable = readInlinedFieldAsConstant(dynamicHubLayout.vTableField, constant);
                hybridArray = vTable;
                assert vTable.isNonNull() : "Cannot read value for field " + dynamicHubLayout.vTableField.format("%H.%n");
                blacklist.add(vTable);

                size = dynamicHubLayout.getTotalSize(aUniverse.getHostedValuesProvider().readArrayLength(vTable));
                ignoredFields = dynamicHubLayout.getIgnoredFields();

            } else if (HybridLayout.isHybrid(clazz)) {
                HybridLayout hybridLayout = hybridLayouts.get(clazz);
                if (hybridLayout == null) {
                    hybridLayout = new HybridLayout(clazz, objectLayout, hMetaAccess);
                    hybridLayouts.put(clazz, hybridLayout);
                }

                /*
                 * The hybrid array is written within the hybrid object, so ensure that it is not
                 * also written as a separate object.
                 */
                HostedField hybridArrayField = hybridLayout.getArrayField();
                hybridArray = readInlinedFieldAsConstant(hybridArrayField, constant);
                ignoredFields = Set.of(hybridArrayField);
                if (hybridArray.isNonNull()) {
                    blacklist.add(hybridArray);
                    written = true;
                }

                assert hybridArray.isNonNull() : "Cannot read value for field " + hybridArrayField.format("%H.%n");
                size = hybridLayout.getTotalSize(aUniverse.getHostedValuesProvider().readArrayLength(hybridArray), true);
            } else {
                ignoredFields = Set.of();
                hybridArray = JavaConstant.NULL_POINTER;
                long sizeWithSlot = pureInstanceSize(clazz);
                long sizeWithoutSlot = LayoutEncoding.getPureInstanceSize(objectLayout, clazz.getInstanceSize(), clazz.getIdentityHashOffset(), false);
                if (sizeWithoutSlot < sizeWithSlot && hasIdentityHashCodeFromValue(constant, clazz, identityHashCode)) {
                    identityHashCodeFromValue = true;
                    size = sizeWithoutSlot;
                } else {
                    size = sizeWithSlot;
                }
            }

            info = addToImageHeap(constant, clazz, size, identityHashCode, reason);
            info.identityHashCodeFromValue = identityHashCodeFromValue;
            Object addReason = reasonSupport.reasonForInfo(info);
            if (processBaseLayerConstant(constant, info)) {
                return;
            }
            try {
                recursiveAddConstant(hub, false, referenceReason(info, addReason));
                // Recursively add all the fields of the object.
                final boolean fieldsAreImmutable = hMetaAccess.isInstanceOf(constant, String.class);
                for (HostedField field : clazz.getInstanceFields(true)) {
                    boolean fieldPatchable = false;
                    if (layeredFieldValueTransformerSupport != null) {
                        fieldPatchable = layeredFieldValueTransformerSupport.isFieldValueUpdatable(field, constant);
                    }
                    boolean fieldRelocatable = false;
                    /*
                     * Fields that are only available after heap layout, such as
                     * ImageInternedStrings.internedStringTable and all ImageHeapInfo fields will
                     * not be processed.
                     */
                    if (field.isRead() && field.isValueAvailable(constant) && !ignoredFields.contains(field)) {
                        /*
                         * We will only patch read fields. Hence, we only need to assign objects to
                         * the patchable partition when the field value is part of the image heap.
                         */
                        patched = patched || fieldPatchable;

                        if (field.getJavaKind() == JavaKind.Object) {
                            assert field.hasLocation();
                            JavaConstant fieldValueConstant = hConstantReflection.readConstantField(field, constant);
                            if (fieldValueConstant.getJavaKind() == JavaKind.Object) {
                                if (usesHeapBase()) {
                                    fieldRelocatable = isRelocatableConstant(fieldValueConstant);
                                }
                                if (fieldValueConstant instanceof ImageHeapRelocatableConstant) {
                                    VMError.guarantee(layeredBuild);
                                    /*
                                     * This value will need to be patched during startup.
                                     */
                                    patched = true;
                                } else {
                                    Object fieldReason = reasonSupport.fieldAccess(addReason, field);
                                    recursiveAddConstant(fieldValueConstant, fieldsAreImmutable, referenceReason(info, fieldReason));
                                }
                                references = true;
                            }
                        }
                        /*
                         * The analysis considers relocatable pointers to be written because their
                         * eventual value is assigned at runtime by the dynamic linker and it cannot
                         * be inlined. Relocatable pointers are read-only for our purposes, however.
                         */
                        relocatable = relocatable || fieldRelocatable;
                    }
                    written = written || ((field.isWritten() || !field.isValueAvailable(constant)) && !field.isFinal() && !fieldRelocatable);
                }
                if (hybridArray.isNonNull() && GuestAccess.get().lookupType(Object[].class).isInstance(hybridArray)) {
                    relocatable = addInlinedArrayElements(hybridArray, relocatable, addReason, info);
                    references = true;
                }
            } catch (AnalysisError.TypeNotFoundError ex) {
                throw reportIllegalType(ex.getType(), info);
            }

        } else if (type.isArray()) {
            HostedArrayClass clazz = (HostedArrayClass) type;
            int length = hConstantReflection.readArrayLength(constant);
            JavaKind storageKind = type.getComponentType().getStorageKind();
            long sizeWithSlot = ObjectLayoutCompilerSupport.getArraySize(objectLayout, storageKind, length, true);
            long sizeWithoutSlot = ObjectLayoutCompilerSupport.getArraySize(objectLayout, storageKind, length, false);
            /* An immutable primitive array is never patched, so it is placed in a read-only partition. */
            boolean identityHashCodeFromValue = sizeWithoutSlot < sizeWithSlot && hasIdentityHashCodeFromValue(constant, clazz, immutable, identityHashCode);
            final long size = identityHashCodeFromValue ? sizeWithoutSlot : sizeWithSlot;
            info = addToImageHeap(constant, clazz, size, identityHashCode, reason);
            info.identityHashCodeFromValue = identityHashCodeFromValue;
            Object addReason = reasonSupport.reasonForInfo(info);
            if (processBaseLayerConstant(constant, info)) {
                return;
            }
            try {
                recursiveAddConstant(hub, false, referenceReason(info, addReason));
                if (hMetaAccess.isInstanceOf(constant, Object[].class)) {
                    VMError.guarantee(constant instanceof ImageHeapConstant, "Expected an ImageHeapConstant, found %s", constant);
                    var result = addConstantArrayElements(constant, length, false, addReason, info);
                    references = true;
                    relocatable = result.relocatable();
                    patched = result.patched();
                }
                written = true; /* How to know if any of the array elements are written? */
            } catch (AnalysisError.TypeNotFoundError ex) {
                throw reportIllegalType(ex.getType(), info);
            }

        } else {
            throw shouldNotReachHereUnexpectedInput(type); // ExcludeFromJacocoGeneratedReport
        }

        if (relocatable && !isKnownImmutableConstant(constant)) {
            VMError.shouldNotReachHere("Object with relocatable pointers must be explicitly immutable: " + constant);
        }
        heapLayouter.assignObjectToPartition(info, !written || immutable, references, relocatable, patched);
        if (info.identityHashCodeFromValue && type.isArray()) {
            /* The identity hash code is derived from the contents, which must never change. */
            VMError.guarantee(!info.getPartition().isWritable(), "Array with a value-derived identity hash code must be read-only: %s", info);
        }
    }

    private boolean isRelocatableConstant(JavaConstant constant) {
        return constant instanceof PatchedWordConstant pwc && isRelocatableValue(pwc.getRelocation());
    }

    /** @see NativeImageHeapWriter#writeConstant */
    private boolean isRelocatableValue(Object value) {
        if (value instanceof PatchedWordConstant.Symbol) {
            // A single image's method offsets are invariant under relocation of its code section.
            return !(value instanceof PatchedWordConstant.CodeOffset);
        }
        if (ImageInfo.inImageRuntimeCode()) {
            return false;
        }
        if (value instanceof RelocatedPointer) {
            return true;
        }
        /*
         * In the initial layer, method offsets don't need to be adjusted because they are relative
         * to that layer's text section (the code base). In other layers, we need to adjust the code
         * offsets at runtime so that they reflect the displacement between the code base and the
         * text sections of layers in memory.
         */
        if (layeredBuild && value instanceof MethodOffset methodOffset) {
            if (!initialLayerBuild) {
                // Need to adjust to reflect displacement between code base and layer's text section
                return true;
            }
            ResolvedJavaMethod method = MethodRefSupport.getMethod(methodOffset);
            HostedMethod hMethod = (method instanceof HostedMethod) ? (HostedMethod) method : hUniverse.lookup(method);
            if (NativeImage.isInjectedNotCompiled(hMethod)) {
                // References code in another (maybe future) layer, which must be patched at runtime
                return true;
            }
        }
        return false;
    }

    /**
     * For base layer constants reuse the base layer absolute offset and assign the object to a
     * pseudo-partition. We do not process this object recursively, i.e., following fields and array
     * elements, we only want the JavaConstant -> ObjectInfo mapping for base layer constants that
     * are reachable from regular constants in this layer.
     */
    private static boolean processBaseLayerConstant(JavaConstant constant, ObjectInfo info) {
        if (isPreviousLayerConstant(constant)) {
            info.setOffsetInPartition(HostedImageLayerBuildingSupport.singleton().getLoader().getObjectOffset(constant));
            info.setHeapPartition(BASE_LAYER_PARTITION);
            return true;
        }
        return false;
    }

    private static boolean isPreviousLayerConstant(JavaConstant constant) {
        return ((ImageHeapConstant) constant).isWrittenInPreviousLayer();
    }

    private HostedType requireType(Optional<HostedType> optionalType, Object object, Object reason) {
        if (optionalType.isEmpty()) {
            throw reportIllegalType(object, reason, "Analysis type is missing for hosted object of " + object.getClass().getTypeName() + " class.");
        }
        HostedType hostedType = optionalType.get();
        if (!hostedType.isInstantiated()) {
            throw reportIllegalType(object, reason, "Type " + hostedType.toJavaName() + " was not marked instantiated.");
        }
        return hostedType;
    }

    public RuntimeException reportIllegalType(Object object, Object reason) {
        throw reportIllegalType(object, reason, "");
    }

    RuntimeException reportIllegalType(Object object, Object reason, String problem) {
        StringBuilder msg = new StringBuilder();
        msg.append("Problem during heap layout: ").append(problem).append(" ");
        msg.append("The static analysis may have missed a type. ");
        msg.append("Did a static field or an object referenced from a static field change during native image generation? ");
        msg.append("For example, a lazily initialized cache could have been initialized during image generation, in which case ");
        msg.append("you need to force eager initialization of the cache before static analysis or reset the cache using a field ");
        msg.append("value recomputation.").append(System.lineSeparator()).append("    ");
        if (object instanceof DynamicHub) {
            msg.append("class: ").append(((DynamicHub) object).getName());
        } else if (object instanceof ResolvedJavaType) {
            msg.append("class: ").append(((ResolvedJavaType) object).toJavaName(true));
        } else {
            msg.append("object: ").append(object).append("  of class: ").append(object.getClass().getTypeName());
        }
        msg.append(System.lineSeparator()).append("  reachable through:").append(System.lineSeparator());
        reasonSupport.fillReasonStack(msg, inclusionReason(reason));
        throw UserError.abort("%s", msg);
    }

    /**
     * Determine if a constant will be immutable in the native image heap.
     */
    private boolean isKnownImmutableConstant(JavaConstant constant) {
        if (!(constant instanceof ImageHeapConstant imageHeapConstant) || !imageHeapConstant.isBackedByHostedObject()) {
            /* Only image-heap constants backed by hosted objects can be recognized as immutable. */
            return false;
        }
        if (knownImmutableObjects.contains(CompressibleConstant.uncompress(imageHeapConstant))) {
            return true;
        }
        return hUniverse.isKnownImmutableType(imageHeapConstant.getType());
    }

    /** Add an object to the model of the native image heap. */
    private ObjectInfo addToImageHeap(Object object, HostedClass clazz, long size, int identityHashCode, Object reason) {
        return addToImageHeap(hUniverse.getSnippetReflection().forObject(object), clazz, size, identityHashCode, reason);
    }

    private ObjectInfo addToImageHeap(JavaConstant add, HostedClass clazz, long size, int identityHashCode, Object reason) {
        VMError.guarantee(add instanceof ImageHeapConstant, "Expected an ImageHeapConstant, found %s", add);
        VMError.guarantee(!CompressibleConstant.isCompressed(add), "Constants added to the image heap must be uncompressed.");
        ObjectInfo info = new ObjectInfo((ImageHeapConstant) add, size, clazz, identityHashCode, reason);
        requireObjectInfos().add(info);
        return info;
    }

    /**
     * This method allows adding objects to the image heap at a point in time when the image heap is
     * already considered as complete. Only the given object is added to the image heap. Referenced
     * objects are not processed recursively. Use this method with care.
     */
    @Override
    public ObjectInfo addLateToImageHeap(Object object, Object reason) {
        assert !(object instanceof DynamicHub) : "needs a different identity hashcode";
        assert !(object instanceof String) : "needs String interning";
        aUniverse.getHeapScanner().rescanObject(object, ImageHeapScanner.LATE_SCAN);

        final Optional<HostedType> optionalType = hMetaAccess.optionalLookupJavaType(object.getClass());
        HostedType type = requireType(optionalType, object, reason);
        return addToImageHeap(object, (HostedClass) type, getSize(object, type), System.identityHashCode(object), reason);
    }

    public void dumpMetadata(ImageHeapLayoutInfo heapLayout) {
        /* Earlier layers have no partition or relative offset in this layer's heap layout. */
        reasonSupport.dumpMetadata(heapLayout, () -> getCurrentLayerObjects().iterator());
    }

    private long getSize(Object object, HostedType type) {
        if (type.isInstanceClass()) {
            HostedInstanceClass clazz = (HostedInstanceClass) type;
            assert !HostedConfiguration.isArrayLikeLayout(clazz) : type;
            return pureInstanceSize(clazz);
        } else if (type.isArray()) {
            return ObjectLayoutCompilerSupport.getArraySize(objectLayout, type.getComponentType().getStorageKind(), Array.getLength(object), true);
        } else {
            throw shouldNotReachHereUnexpectedInput(type); // ExcludeFromJacocoGeneratedReport
        }
    }

    private long pureInstanceSize(HostedInstanceClass clazz) {
        return LayoutEncoding.getPureInstanceSize(objectLayout, clazz.getInstanceSize(), clazz.getIdentityHashOffset(), true);
    }

    /* Inlined arrays such as vtables have no separate image heap snapshot. */
    private boolean addInlinedArrayElements(JavaConstant array, boolean otherFieldsRelocatable, Object reason, ObjectInfo source) {
        HostedValuesProvider values = aUniverse.getHostedValuesProvider();
        boolean relocatable = otherFieldsRelocatable;
        int length = values.readArrayLength(array);
        for (int idx = 0; idx < length; idx++) {
            JavaConstant element = values.readArrayElement(array, idx);
            JavaConstant value = aUniverse.replaceConstantWithOrdinaryReplacers(element);
            if (usesHeapBase()) {
                relocatable = relocatable || isRelocatableConstant(value);
            }
            if (value.isNonNull() && !(value instanceof PatchedWordConstant)) {
                JavaConstant snapshot = aUniverse.getHeapScanner().createImageHeapConstant(value, ImageHeapScanner.LATE_SCAN);
                Object elementReason = reasonSupport.arrayAccess(reason, idx);
                recursiveAddConstant(snapshot, false, referenceReason(source, elementReason));
            }
        }
        return relocatable;
    }

    record AddConstantArrayResult(boolean relocatable, boolean patched) {

    }

    private AddConstantArrayResult addConstantArrayElements(JavaConstant array, int length, boolean otherFieldsRelocatable, Object reason, ObjectInfo source) {
        boolean relocatable = otherFieldsRelocatable;
        boolean patched = false;
        for (int idx = 0; idx < length; idx++) {
            JavaConstant value = hConstantReflection.readArrayElement(array, idx);
            /* Object replacement is done as part as constant refection. */
            if (usesHeapBase()) {
                relocatable = relocatable || isRelocatableConstant(value);
            }
            if (value instanceof ImageHeapRelocatableConstant) {
                patched = true;
            } else {
                Object elementReason = reasonSupport.arrayAccess(reason, idx);
                recursiveAddConstant(value, false, referenceReason(source, elementReason));
            }
        }
        return new AddConstantArrayResult(relocatable, patched);
    }

    /*
     * Break recursion using a worklist, to support large object graphs that would lead to a stack
     * overflow.
     */
    private void recursiveAddConstant(JavaConstant constant, boolean immutableFromParent, Object reason) {
        if (constant.isNonNull()) {
            addObjectWorklist.push(new AddObjectData(constant, immutableFromParent, reason));
        }
    }

    private void processAddObjectWorklist() {
        /* Keep the guest entered while reading the hubs and fields of this batch of objects. */
        try (var _ = GuestAccess.get().enterGuestScope()) {
            while (!addObjectWorklist.isEmpty()) {
                AddObjectData data = addObjectWorklist.pop();
                addConstant(data.original, data.immutableFromParent, data.reason);
            }
        }
    }

    private void processAddLateToObjectReachabilityInfoWorklist() {
        for (AddLateToObjectReachabilityInfoData data : addLateToObjectReachabilityInfoWorklist) {
            ObjectInfo info = getConstantInfo(data.original);
            VMError.guarantee(info != null, "Late constant must be associated with an ObjectInfo.");
            addToObjectReachabilityInfo(info, data.reason);
        }
        addLateToObjectReachabilityInfoWorklist.clear();
    }

    static class AddObjectData {

        AddObjectData(JavaConstant original, boolean immutableFromParent, Object reason) {
            this.original = original;
            this.immutableFromParent = immutableFromParent;
            this.reason = reason;
            VMError.guarantee(!(original instanceof ImageHeapRelocatableConstant));
        }

        final JavaConstant original;
        final boolean immutableFromParent;
        final Object reason;
    }

    private record AddLateToObjectReachabilityInfoData(JavaConstant original, Object reason) {
        AddLateToObjectReachabilityInfoData(JavaConstant original, Object reason) {
            this.original = original;
            this.reason = reason;
            VMError.guarantee(!(original instanceof ImageHeapRelocatableConstant));
        }
    }

    public final class ObjectInfo implements ImageHeapObject {
        private static final Object RELEASED_REASON = new Object();

        private final ImageHeapConstant constant;
        private final HostedClass clazz;
        private final long size;
        private final int identityHashCode;
        /** See {@link ImageHeapObject#isIdentityHashCodeFromValue()}. */
        private boolean identityHashCodeFromValue;
        private ImageHeapPartition partition;
        private long offsetInPartition;
        /**
         * For debugging only: the reason why this object is in the native image heap.
         *
         * @see ImageHeapReasonSupport
         */
        private Object reason;

        ObjectInfo(ImageHeapConstant constant, long size, HostedClass clazz, int identityHashCode, Object reason) {
            assert !(constant instanceof ImageHeapRelocatableConstant) : constant;

            this.constant = constant;
            this.clazz = clazz;
            this.partition = null;
            this.offsetInPartition = -1L;
            this.size = size;
            this.identityHashCode = identityHashCode;

            this.reason = reasonSupport.objectInclusionReason(this, inclusionReason(reason), hMetaAccess, hConstantReflection);
            if (objectReachabilityInfo != null) {
                objectReachabilityInfo.put(this, new ObjectReachabilityInfo(this, reachabilityReason(reason)));
            }
        }

        @Override
        public Object getObject() {
            return hUniverse.getSnippetReflection().asObject(Object.class, constant);
        }

        @Override
        public boolean isDynamicHub() {
            return dynamicHubLayout.isDynamicHub(clazz);
        }

        private boolean hasType(Class<?> type) {
            return clazz.equals(hMetaAccess.lookupJavaType(type));
        }

        @Override
        public HostedType getObjectType() {
            return clazz;
        }

        /** The type represented by a hub constant belongs to the hosted universe. */
        public ResolvedJavaType getRepresentedType() {
            return isDynamicHub() ? hConstantReflection.asJavaType(constant) : null;
        }

        public ImageHeapConstant getConstant() {
            return constant;
        }

        public HostedClass getClazz() {
            return clazz;
        }

        @Override
        public long getOffset() {
            assert offsetInPartition >= 0;
            assert partition != null;
            return partition.getStartOffset() + offsetInPartition;
        }

        @Override
        public void setOffsetInPartition(long value) {
            assert this.offsetInPartition == -1L && value >= 0;
            this.offsetInPartition = value;
        }

        @Override
        public ImageHeapPartition getPartition() {
            return partition;
        }

        @Override
        public void setHeapPartition(ImageHeapPartition value) {
            assert this.partition == null;
            this.partition = value;
        }

        @Override
        public long getSize() {
            return size;
        }

        /**
         * The image builder references heap objects via {@link ImageHeapConstant}, i.e., a build
         * time representation of an object that permits hosted constants which may or may not be
         * backed by a raw hosted object. For example the class initializer simulation will produce
         * simulated objects, not present in the underlying VM. The {@link ImageHeapConstant} can be
         * referenced directly from raw objects and the constant reflection provider knows that this
         * is a build time value, and it will not wrap it again in a {@link JavaConstant} when
         * reading it (see {@link SVMHostedValueProvider#interceptHosted(JavaConstant)}). This is
         * useful for example when encoding the heap partitions limits: we simply use the constant
         * representation regardless of whether the constant is backed by an object of the host VM
         * or not. This case is not different from normal objects referencing simulated objects. The
         * {@link NativeImageHeapWriter} will recursively unwrap the {@link ImageHeapConstant} all
         * the way to primitive values, so there's no risk of it leaking into the runtime.
         */
        @Override
        public Object getWrapped() {
            return getConstant();
        }

        public int getIdentityHashCode() {
            return identityHashCode;
        }

        @Override
        public boolean isIdentityHashCodeFromValue() {
            return identityHashCodeFromValue;
        }

        public Object getMainReason() {
            VMError.guarantee(reason != RELEASED_REASON, "Object inclusion reason was released.");
            return this.reason;
        }

        private void clearMainReason() {
            /* A sentinel avoids adding a lifecycle field to every image heap object. */
            VMError.guarantee(reason != RELEASED_REASON, "Object inclusion reason was already released.");
            reason = RELEASED_REASON;
        }

        @Override
        public String toString() {
            StringBuilder result = new StringBuilder(constant.getType().toJavaName(true)).append(":").append(identityHashCode).append(" -> ");
            Object cur = getMainReason();
            Object prev = null;
            boolean skipped = false;
            while (reasonSupport.isObject(cur)) {
                skipped = prev != null;
                prev = cur;
                cur = reasonSupport.getObject(cur).getMainReason();
            }
            if (skipped) {
                result.append("... -> ");
            }
            if (prev != null) {
                result.append(prev);
            } else {
                result.append(cur);
            }
            return result.toString();
        }

    }

    protected static final class Phase {
        public static Phase factory() {
            return new Phase();
        }

        public boolean isBefore() {
            return (value == PhaseValue.BEFORE);
        }

        public void allow() {
            assert (value == PhaseValue.BEFORE) : "Can not allow while in phase " + value.toString();
            value = PhaseValue.ALLOWED;
        }

        void disallow() {
            assert (value == PhaseValue.ALLOWED) : "Can not disallow while in phase " + value.toString();
            value = PhaseValue.AFTER;
        }

        public boolean isAllowed() {
            return (value == PhaseValue.ALLOWED);
        }

        @Override
        public String toString() {
            return value.toString();
        }

        protected Phase() {
            value = PhaseValue.BEFORE;
        }

        private PhaseValue value;

        private enum PhaseValue {
            BEFORE,
            ALLOWED,
            AFTER
        }
    }

    final class ObjectReachabilityInfo {
        private final LinkedHashSet<Object> allReasons;
        private int objectReachabilityGroup;

        ObjectReachabilityInfo(ObjectInfo info, Object firstReason) {
            this.allReasons = new LinkedHashSet<>();
            this.allReasons.add(firstReason);
            this.objectReachabilityGroup = ObjectReachabilityGroup.getFlagForObjectInfo(info, firstReason, objectReachabilityInfo, reasonSupport);
        }

        void addReason(Object additionalReason) {
            this.allReasons.add(additionalReason);
            this.objectReachabilityGroup |= ObjectReachabilityGroup.getByReason(additionalReason, objectReachabilityInfo, reasonSupport);
        }

        Set<Object> getAllReasons() {
            return this.allReasons;
        }

        int getObjectReachabilityGroup() {
            return objectReachabilityGroup;
        }

        boolean objectReachableFrom(ObjectReachabilityGroup other) {
            return (this.objectReachabilityGroup & other.flag) != 0;
        }
    }

    /**
     * For diagnostic purposes only when
     * {@link ImageHeapConnectedComponentsFeature.Options#PrintImageHeapConnectedComponents} is
     * enabled.
     */
    enum ObjectReachabilityGroup {
        Resources(1 << 1, "Resources byte arrays", "resources"),
        InternedStringsTable(1 << 2, "Interned strings table", "internedStringsTable"),
        DynamicHubs(1 << 3, "Class data", "classData"),
        ImageCodeInfo(1 << 4, "Code metadata", "codeMetadata"),
        MethodOrStaticField(1 << 5, "Connected components accessed from method or a static field", "connectedComponents"),
        Other(1 << 6, "Other", "other");

        public final int flag;
        public final String description;
        public final String name;

        ObjectReachabilityGroup(int flag, String description, String name) {
            this.flag = flag;
            this.description = description;
            this.name = name;
        }

        static int getFlagForObjectInfo(ObjectInfo object, Object firstReason, Map<ObjectInfo, ObjectReachabilityInfo> additionalReasonInfoHashMap, ImageHeapReasonSupport reasonSupport) {
            int result = 0;
            if (object.hasType(ImageCodeInfo.class)) {
                result |= ImageCodeInfo.flag;
            }
            if (object.isDynamicHub() || object.hasType(DynamicHubCompanion.class) || object.hasType(DynamicHubExtension.class)) {
                result |= DynamicHubs.flag;
            }
            result |= getByReason(firstReason, additionalReasonInfoHashMap, reasonSupport);
            return result;
        }

        static int getByReason(Object reason, Map<ObjectInfo, ObjectReachabilityInfo> additionalReasonInfoHashMap, ImageHeapReasonSupport reasonSupport) {
            if (reason.equals(reasonSupport.internedStringsTable())) {
                return ObjectReachabilityGroup.InternedStringsTable.flag;
            } else if (reason.equals(reasonSupport.resource())) {
                return ObjectReachabilityGroup.Resources.flag;
            } else if (reason instanceof ObjectInfo r) {
                return additionalReasonInfoHashMap.get(r).getObjectReachabilityGroup();
            } else if (reasonSupport.isStaticField(reason) || reasonSupport.isMethod(reason)) {
                return ObjectReachabilityGroup.MethodOrStaticField.flag;
            }
            return ObjectReachabilityGroup.Other.flag;
        }
    }

    /*
     * Profiling paths may aggregate several objects. Connected-components diagnostics need the
     * actual source of each edge instead. Allocate this wrapper only while those diagnostics run;
     * the worklist unwraps it into the existing per-object reachability information.
     */
    private record ObjectReferenceReason(ObjectInfo source, Object inclusionReason) {
    }
}

/**
 * A pseudo-partition necessary for {@link ImageHeapObject}s that refer to base layer constants,
 * i.e., they are not actually written in current layer's heap. Their offset is absolute (not
 * relative to a partition start offset) and is serialized from the base layer.
 */
final class BaseLayerPartition implements ImageHeapPartition {
    /** Zero so that the partition-relative offsets are always absolute. */
    @Override
    public long getStartOffset() {
        return 0;
    }

    @Override
    public String getName() {
        throw VMError.shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public boolean isWritable() {
        return false;
    }

    @Override
    public long getSize() {
        throw VMError.shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
    }
}
