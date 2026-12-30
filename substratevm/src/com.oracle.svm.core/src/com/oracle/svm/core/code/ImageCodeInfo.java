/*
 * Copyright (c) 2015, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.code;

import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.ComparableWord;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.c.NonmovableArray;
import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.core.compress.CompressedBlob;
import com.oracle.svm.core.compress.HeapBlobCompression;
import com.oracle.svm.core.compress.HeapBlobProfile;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.guest.staging.core.c.NonmovableObjectArray;
import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.guest.staging.core.heap.UnknownPrimitiveField;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.code.CodeInfoImpl;
import com.oracle.svm.guest.staging.core.code.InstalledCodeObserverHandle;
import com.oracle.svm.shared.BuildPhaseProvider.AfterCompilation;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.MultiLayer;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = MultiLayer.class)
public class ImageCodeInfo {
    public static final String CODE_INFO_NAME = "image code";

    // The adapter implements a word interface. Construct it only when encoding metadata,
    // so feature setup can create ImageCodeInfo in an AOT-compiled builder.
    @Platforms(Platform.HOSTED_ONLY.class) private HostedImageCodeInfo hostedImageCodeInfo;

    @UnknownPrimitiveField(availability = AfterCompilation.class) private CodePointer codeStart;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord entryPointOffset;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord codeSize;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord dataOffset;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord dataSize;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord codeAndDataMemorySize;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private UnsignedWord relativeIPOffset;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private int methodTableFirstId;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private int methodTableEntryCount;
    @UnknownPrimitiveField(availability = AfterCompilation.class) private int codeInfoIndexEntriesPerBlock = 1;

    private final Object[] objectFields;
    @UnknownObjectField(availability = AfterCompilation.class) byte[] codeInfoIndex;
    @UnknownObjectField(availability = AfterCompilation.class) byte[] codeInfoEncodings;
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) byte[] codeInfoDefaultFrameInfoIndexes;
    @UnknownObjectField(availability = AfterCompilation.class) byte[] referenceMapEncoding;
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) byte[] frameInfoEncodings;
    /** Compressed frame information; when set, {@link #frameInfoEncodings} is null in the image. */
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) CompressedBlob frameInfoBlob;
    @Platforms(Platform.HOSTED_ONLY.class) CompressedBlob.GuestCopies guestFrameInfo;
    /** One sampled slice offset plus one per 4 KiB of metadata, only in profiling images. */
    static final int SAMPLE_SHIFT = 12;
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) int[] frameSamples;

    /**
     * Where the deoptimization-entry frames start in the frame information: everything before is
     * read by ordinary stack walks, everything from here on only when deoptimizing to an AOT
     * deoptimization target. The chunks that lie entirely in that tail may be outlined into the
     * {@code deopt} role (see {@link HostedImageCodeInfo#getFirstDeoptOnlyFrameInfoChunk}).
     */
    @UnknownPrimitiveField(availability = AfterCompilation.class) int frameInfoDeoptStart;
    /** Slices starting before this byte offset contain no deoptimization method addresses. */
    @UnknownPrimitiveField(availability = AfterCompilation.class) int frameInfoCompactEnd;
    @UnknownPrimitiveField(availability = AfterCompilation.class) int frameInfoMaxSliceBytes;
    @UnknownObjectField(availability = AfterCompilation.class) Object[] objectConstants;
    @UnknownObjectField(availability = AfterCompilation.class) Class<?>[] classes;
    @UnknownObjectField(availability = AfterCompilation.class) String[] memberNames;
    @UnknownObjectField(availability = AfterCompilation.class) String[] otherStrings;
    @UnknownObjectField(availability = AfterCompilation.class) byte[] methodTable;

    @Platforms(Platform.HOSTED_ONLY.class)
    protected ImageCodeInfo() {
        objectFields = new Object[CodeInfoImpl.OBJFIELDS_COUNT];
        objectFields[CodeInfoImpl.NAME_OBJFIELD] = CODE_INFO_NAME;
        // The image code info is never invalidated, so we consider it as always tethered.
        objectFields[CodeInfoImpl.TETHER_OBJFIELD] = new CodeInfoTether(true);
    }

    /** Initialize the image code location in the VM that owns the runtime metadata. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public void setCodeLocation(CodePointer start, long size) {
        codeStart = start;
        codeSize = Word.unsigned(size);
        dataOffset = codeSize;
        dataSize = Word.zero();
        codeAndDataMemorySize = codeSize;
        relativeIPOffset = Word.zero();
    }

    @Uninterruptible(reason = "Executes during isolate creation.")
    static CodeInfo prepareCodeInfo() {
        ImageCodeInfo[] imageCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfo.class);
        ImageCodeInfoStorage[] runtimeCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfoStorage.class);
        int size = imageCodeInfos.length;
        for (int i = 0; i < size; i++) {
            ImageCodeInfo imageCodeInfo = imageCodeInfos[i];
            CodeInfoImpl codeInfoImpl = runtimeCodeInfos[i].getCodeInfo();
            CodeInfoImpl nextCodeInfoImpl = i + 1 < size ? runtimeCodeInfos[i + 1].getCodeInfo() : Word.nullPointer();

            ImageCodeInfo.prepareCodeInfo0(imageCodeInfo, codeInfoImpl, nextCodeInfoImpl);
        }
        return runtimeCodeInfos[0].getCodeInfo();
    }

    /**
     * Releases the memory that {@link #prepareCodeInfo} allocated for the image code infos of the
     * current isolate.
     */
    @Uninterruptible(reason = "Executes during isolate teardown.")
    static void tearDown() {
        ImageCodeInfo[] imageCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfo.class);
        ImageCodeInfoStorage[] runtimeCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfoStorage.class);
        for (int i = 0; i < imageCodeInfos.length; i++) {
            CompressedBlob frameInfoBlob = imageCodeInfos[i].frameInfoBlob;
            if (frameInfoBlob != null) {
                CodeInfoAccess.releaseCompressedFrameInfo(runtimeCodeInfos[i].getCodeInfo(), frameInfoBlob);
            }
        }
    }

    /** Finds the image code metadata for this layer, or null for runtime code. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    static ImageCodeInfo forCodeInfo(CodeInfo info) {
        ImageCodeInfo[] imageCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfo.class);
        ImageCodeInfoStorage[] runtimeCodeInfos = MultiLayeredImageSingleton.getAllLayers(ImageCodeInfoStorage.class);
        for (int i = 0; i < imageCodeInfos.length; i++) {
            if (runtimeCodeInfos[i].getCodeInfo().equal(info)) {
                return imageCodeInfos[i];
            }
        }
        /*
         * The code info of runtime-decompressed image code is not a layer of its own. It reads the
         * compressed frame information of the layer whose encodings it shares, see shareFrameInfo.
         */
        NonmovableArray<Integer> states = ((CodeInfoImpl) info).getFrameInfoChunkStates();
        if (states.isNonNull()) {
            for (int i = 0; i < imageCodeInfos.length; i++) {
                if (runtimeCodeInfos[i].getCodeInfo().getFrameInfoChunkStates().equal(states)) {
                    return imageCodeInfos[i];
                }
            }
        }
        return null;
    }

    /**
     * Lets {@code target}, which was prepared from an {@link ImageCodeInfo} created with
     * {@link #setSharedEncodingFrom}, read the frame information of {@code source}. When the frame
     * information of the image is compressed, the shared {@link ImageCodeInfo} has neither the
     * blob nor an uncompressed array, so {@code target} must use the lazily inflated array and the
     * chunk states of {@code source}. Both then inflate each chunk at most once.
     * {@link #tearDown} releases that memory through {@code source} only.
     */
    @Uninterruptible(reason = "Executes during isolate creation.")
    protected static void shareFrameInfo(CodeInfoImpl target, CodeInfo source) {
        CodeInfoImpl sourceImpl = (CodeInfoImpl) source;
        if (sourceImpl.getFrameInfoChunkStates().isNonNull()) {
            target.setFrameInfoChunkStates(sourceImpl.getFrameInfoChunkStates());
            target.setFrameInfoEncodings(sourceImpl.getFrameInfoEncodings());
        }
    }

    /**
     * Makes the outlined deoptimization-entry frames of the image code available, if any: maps
     * their role. Must be called from interruptible code before anything can deoptimize to an AOT
     * deoptimization target, i.e., before runtime-compiled code is installed. Returns false if they
     * are unavailable (and their role is optional), in which case nothing must be compiled at run
     * time.
     */
    public static boolean ensureDeoptFrameInfoAvailable() {
        if (SubstrateUtil.HOSTED) {
            /*
             * During the image build, e.g., when a context pre-initialized at build time makes a
             * call target hot: nothing is outlined or mapped yet, and the layers are run-time only.
             */
            return true;
        }
        for (ImageCodeInfo imageCodeInfo : MultiLayeredImageSingleton.getAllLayers(ImageCodeInfo.class)) {
            if (imageCodeInfo.frameInfoBlob != null && !imageCodeInfo.frameInfoBlob.ensureMapped()) {
                return false;
            }
        }
        return true;
    }

    /** The outlined-data role of the outlined deoptimization-entry frames; -1 if none are outlined. */
    public static int getDeoptFrameInfoRole() {
        if (SubstrateUtil.HOSTED) {
            return -1;
        }
        for (ImageCodeInfo imageCodeInfo : MultiLayeredImageSingleton.getAllLayers(ImageCodeInfo.class)) {
            if (imageCodeInfo.frameInfoBlob != null && imageCodeInfo.frameInfoBlob.isOutlined()) {
                return imageCodeInfo.frameInfoBlob.getOutlinedRole();
            }
        }
        return -1;
    }

    /** Reports the chunks of compressed frame information that the current run inflated. */
    public static final class HeapBlobProfileSource implements HeapBlobProfile.Source {
        @Override
        public void record(HeapBlobProfile.Recorder recorder) {
            CodeInfo info = CodeInfoTable.getFirstImageCodeInfo();
            ImageCodeInfo image = forCodeInfo(info);
            if (image != null && image.frameInfoBlob != null) {
                CodeInfoAccess.recordInflatedFrameInfoChunks(info, image, recorder);
            }
        }
    }

    @Uninterruptible(reason = "Executes during isolate creation.")
    protected static void prepareCodeInfo0(ImageCodeInfo imageCodeInfo, CodeInfoImpl infoImpl, CodeInfo next) {
        assert infoImpl.getCodeStart().isNull() : "already initialized";
        infoImpl.setObjectFields(NonmovableArrays.fromImageHeap(imageCodeInfo.objectFields));
        infoImpl.setCodeStart(imageCodeInfo.codeStart);
        infoImpl.setCodeSize(imageCodeInfo.codeSize);
        infoImpl.setDataOffset(imageCodeInfo.dataOffset);
        infoImpl.setDataSize(imageCodeInfo.dataSize);
        infoImpl.setCodeAndDataMemorySize(imageCodeInfo.codeAndDataMemorySize);
        infoImpl.setRelativeIPOffset(imageCodeInfo.relativeIPOffset);
        infoImpl.setCodeInfoIndex(NonmovableArrays.fromImageHeap(imageCodeInfo.codeInfoIndex));
        infoImpl.setCodeInfoEncodings(NonmovableArrays.fromImageHeap(imageCodeInfo.codeInfoEncodings));
        infoImpl.setCodeInfoIndexEntriesPerBlock(imageCodeInfo.codeInfoIndexEntriesPerBlock);
        infoImpl.setCodeInfoDefaultFrameInfoIndexes(NonmovableArrays.fromImageHeap(imageCodeInfo.codeInfoDefaultFrameInfoIndexes));
        infoImpl.setStackReferenceMapEncoding(NonmovableArrays.fromImageHeap(imageCodeInfo.referenceMapEncoding));
        if (imageCodeInfo.frameInfoBlob != null) {
            CodeInfoAccess.setCompressedFrameInfo(infoImpl, imageCodeInfo.frameInfoBlob);
        } else {
            infoImpl.setFrameInfoEncodings(NonmovableArrays.fromImageHeap(imageCodeInfo.frameInfoEncodings));
        }
        infoImpl.setObjectConstants(NonmovableArrays.fromImageHeap(imageCodeInfo.objectConstants));
        infoImpl.setClasses(NonmovableArrays.fromImageHeap(imageCodeInfo.classes));
        infoImpl.setMemberNames(NonmovableArrays.fromImageHeap(imageCodeInfo.memberNames));
        infoImpl.setOtherStrings(NonmovableArrays.fromImageHeap(imageCodeInfo.otherStrings));
        infoImpl.setMethodTable(NonmovableArrays.fromImageHeap(imageCodeInfo.methodTable));
        infoImpl.setMethodTableFirstId(imageCodeInfo.methodTableFirstId);
        infoImpl.setMethodCount(imageCodeInfo.methodTableEntryCount);
        infoImpl.setIsAOTImageCode(true);
        infoImpl.setNextImageCodeInfo(next);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void setSharedEncodingFrom(ImageCodeInfo source) {
        assert codeInfoIndex == null : "already initialized";
        codeInfoIndex = source.codeInfoIndex;
        codeInfoEncodings = source.codeInfoEncodings;
        codeInfoIndexEntriesPerBlock = source.codeInfoIndexEntriesPerBlock;
        codeInfoDefaultFrameInfoIndexes = source.codeInfoDefaultFrameInfoIndexes;
        referenceMapEncoding = source.referenceMapEncoding;
        frameInfoEncodings = source.frameInfoEncodings;
        objectConstants = source.objectConstants;
        classes = source.classes;
        memberNames = source.memberNames;
        otherStrings = source.otherStrings;
        methodTable = source.methodTable;
        methodTableFirstId = source.methodTableFirstId;
        methodTableEntryCount = source.methodTableEntryCount;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void registerAsImmutable(Feature.AfterCompilationAccess config) {
        config.registerAsImmutable(this);
        config.registerAsImmutable(codeInfoIndex);
        config.registerAsImmutable(codeInfoEncodings);
        if (codeInfoDefaultFrameInfoIndexes != null) {
            config.registerAsImmutable(codeInfoDefaultFrameInfoIndexes);
        }
        config.registerAsImmutable(referenceMapEncoding);
        if (frameInfoBlob != null) {
            frameInfoBlob.registerAsImmutable(config::registerAsImmutable);
        } else {
            config.registerAsImmutable(frameInfoEncodings);
        }
        config.registerAsImmutable(objectConstants);
        config.registerAsImmutable(classes);
        config.registerAsImmutable(memberNames);
        config.registerAsImmutable(otherStrings);
        config.registerAsImmutable(methodTable);
    }

    /**
     * Use {@link CodeInfoTable#getImageCodeInfo} and {@link CodeInfoAccess#getCodeStart} instead.
     * This method is intended only for VM-internal usage.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public CodePointer getCodeStart() {
        return codeStart;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public synchronized HostedImageCodeInfo getHostedImageCodeInfo() {
        if (hostedImageCodeInfo == null) {
            hostedImageCodeInfo = new HostedImageCodeInfo();
        }
        return hostedImageCodeInfo;
    }

    public List<Integer> getTotalByteArrayLengths() {
        List<Integer> lengths = new ArrayList<>(6);
        addByteArrayLength(lengths, codeInfoIndex);
        addByteArrayLength(lengths, codeInfoEncodings);
        addByteArrayLength(lengths, codeInfoDefaultFrameInfoIndexes);
        addByteArrayLength(lengths, referenceMapEncoding);
        if (frameInfoBlob != null) {
            frameInfoBlob.forEachImageHeapArray(array -> addByteArrayLength(lengths, array));
            if (frameInfoBlob.getDictionary() != null) {
                frameInfoBlob.getDictionary().forEachImageHeapArray(array -> addByteArrayLength(lengths, array));
            }
        } else {
            addByteArrayLength(lengths, frameInfoEncodings);
        }
        addByteArrayLength(lengths, methodTable);
        return lengths;
    }

    private static void addByteArrayLength(List<Integer> lengths, byte[] array) {
        if (array != null) {
            lengths.add(array.length);
        }
    }

    /**
     * Pure-hosted {@link CodeInfo} to collect and persist image code metadata in
     * {@link ImageCodeInfo} and provide accesses during image generation.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public class HostedImageCodeInfo implements CodeInfoImpl {
        @Override
        public CodePointer getCodeStart() {
            return codeStart;
        }

        @Override
        public UnsignedWord getCodeSize() {
            return codeSize;
        }

        @Override
        public UnsignedWord getDataOffset() {
            return dataOffset;
        }

        @Override
        public UnsignedWord getDataSize() {
            return dataSize;
        }

        @Override
        public UnsignedWord getCodeAndDataMemorySize() {
            return codeAndDataMemorySize;
        }

        @Override
        public NonmovableArray<Byte> getStackReferenceMapEncoding() {
            return NonmovableArrays.fromImageHeap(referenceMapEncoding);
        }

        @Override
        public void setCodeStart(CodePointer value) {
            codeStart = value;
        }

        @Override
        public UnsignedWord getCodeEntryPointOffset() {
            return entryPointOffset;
        }

        @Override
        public void setCodeSize(UnsignedWord value) {
            codeSize = value;
        }

        @Override
        public void setCodeEntryPointOffset(UnsignedWord offset) {
            entryPointOffset = offset;
        }

        @Override
        public void setDataOffset(UnsignedWord value) {
            dataOffset = value;
        }

        @Override
        public void setDataSize(UnsignedWord value) {
            dataSize = value;
        }

        @Override
        public void setCodeAndDataMemorySize(UnsignedWord value) {
            codeAndDataMemorySize = value;
        }

        @Override
        public void setRelativeIPOffset(UnsignedWord offset) {
            relativeIPOffset = offset;
        }

        @Override
        public UnsignedWord getRelativeIPOffset() {
            return relativeIPOffset;
        }

        @Override
        public NonmovableArray<Byte> getCodeInfoIndex() {
            return NonmovableArrays.fromImageHeap(codeInfoIndex);
        }

        @Override
        public void setCodeInfoIndex(NonmovableArray<Byte> array) {
            codeInfoIndex = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableArray<Byte> getCodeInfoEncodings() {
            return NonmovableArrays.fromImageHeap(codeInfoEncodings);
        }

        @Override
        public void setCodeInfoEncodings(NonmovableArray<Byte> array) {
            codeInfoEncodings = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public int getCodeInfoIndexEntriesPerBlock() {
            return codeInfoIndexEntriesPerBlock;
        }

        @Override
        public void setCodeInfoIndexEntriesPerBlock(int entriesPerBlock) {
            codeInfoIndexEntriesPerBlock = entriesPerBlock;
        }

        @Override
        public NonmovableArray<Byte> getCodeInfoDefaultFrameInfoIndexes() {
            return NonmovableArrays.fromImageHeap(codeInfoDefaultFrameInfoIndexes);
        }

        @Override
        public void setCodeInfoDefaultFrameInfoIndexes(NonmovableArray<Byte> array) {
            codeInfoDefaultFrameInfoIndexes = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public void setStackReferenceMapEncoding(NonmovableArray<Byte> array) {
            referenceMapEncoding = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableArray<Integer> getFrameInfoChunkStates() {
            /* Frame information is always readable at build time. */
            return NonmovableArrays.nullArray();
        }

        @Override
        public void setFrameInfoChunkStates(NonmovableArray<Integer> states) {
            throw VMError.shouldNotReachHere("Chunk states exist only for compressed frame information at run time");
        }

        /** The uncompressed frame information, for build-time verification and persistence. */
        private byte[] hostedFrameInfoEncodings;

        @Override
        public NonmovableArray<Byte> getFrameInfoEncodings() {
            return NonmovableArrays.fromImageHeap(hostedFrameInfoEncodings);
        }

        @Override
        public void setFrameInfoEncodings(NonmovableArray<Byte> array) {
            byte[] encodings = NonmovableArrays.getHostedArray(array);
            hostedFrameInfoEncodings = encodings;
            frameInfoEncodings = encodings;
            frameInfoBlob = null;
        }

        /**
         * Stores the frame information compressed in chunks that are inflated on first use at run
         * time. {@code maxSliceBytes} is the largest contiguous frame slice encoding; chunked
         * compression is only used when every slice fits into one chunk, because the decoder
         * inflates at most two chunks per read.
         */
        public void compressFrameInfo(int maxSliceBytes, int compactEnd, int deoptStart) {
            assert 0 <= compactEnd && compactEnd <= deoptStart;
            frameInfoDeoptStart = deoptStart;
            byte[] encodings = hostedFrameInfoEncodings;
            String kind = HeapBlobProfile.FRAME_INFORMATION;
            if (encodings == null || !HeapBlobCompression.isAvailable() || !ImageLayerBuildingSupport.lastImageBuild() || !HeapBlobCompression.singleton().shouldCompress(encodings.length, kind)) {
                return;
            }
            CompressedBlob blob = HeapBlobCompression.singleton().compressUniform(encodings, kind);
            if (blob != null && maxSliceBytes > 0 && maxSliceBytes <= blob.getChunkLength(0)) {
                if (HeapBlobProfile.isSupported()) {
                    frameSamples = new int[1 + ((encodings.length - 1) >>> SAMPLE_SHIFT)];
                }
                frameInfoCompactEnd = compactEnd;
                frameInfoMaxSliceBytes = maxSliceBytes;
                frameInfoBlob = blob;
                frameInfoEncodings = null;
            }
        }

        /**
         * The first chunk of the compressed frame information that holds only
         * deoptimization-entry frames, or -1 if there is none.
         */
        public int getFirstDeoptOnlyFrameInfoChunk() {
            if (frameInfoBlob == null || frameInfoDeoptStart >= frameInfoBlob.getUncompressedLength()) {
                return -1;
            }
            int chunk = frameInfoBlob.getChunkIndex(frameInfoDeoptStart);
            if (frameInfoBlob.getChunkStart(chunk) < frameInfoDeoptStart) {
                chunk++;
            }
            return chunk < frameInfoBlob.getChunkCount() ? chunk : -1;
        }

        public CompressedBlob getFrameInfoBlob() {
            return frameInfoBlob;
        }

        /** Replaces the compressed frame information, e.g. with a partially outlined copy. */
        public void setFrameInfoBlob(CompressedBlob blob) {
            VMError.guarantee(frameInfoBlob != null && blob.getUncompressedLength() == frameInfoBlob.getUncompressedLength(), "Must replace compressed frame information");
            frameInfoBlob = blob;
        }

        @Override
        public NonmovableObjectArray<Object> getObjectConstants() {
            return NonmovableArrays.fromImageHeap(objectConstants);
        }

        @Override
        public void setObjectConstants(NonmovableObjectArray<Object> array) {
            objectConstants = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableObjectArray<Class<?>> getClasses() {
            return NonmovableArrays.fromImageHeap(classes);
        }

        @Override
        public void setClasses(NonmovableObjectArray<Class<?>> array) {
            classes = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableObjectArray<String> getMemberNames() {
            return NonmovableArrays.fromImageHeap(memberNames);
        }

        @Override
        public void setMemberNames(NonmovableObjectArray<String> array) {
            memberNames = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableObjectArray<String> getOtherStrings() {
            return NonmovableArrays.fromImageHeap(otherStrings);
        }

        @Override
        public void setOtherStrings(NonmovableObjectArray<String> array) {
            otherStrings = NonmovableArrays.getHostedArray(array);
        }

        @Override
        public NonmovableArray<Byte> getMethodTable() {
            return NonmovableArrays.fromImageHeap(methodTable);
        }

        @Override
        public void setMethodTable(NonmovableArray<Byte> methods) {
            methodTable = NonmovableArrays.getHostedArray(methods);
        }

        @Override
        public int getMethodTableFirstId() {
            return methodTableFirstId;
        }

        @Override
        public void setMethodTableFirstId(int methodId) {
            methodTableFirstId = methodId;
        }

        @Override
        public int getMethodCount() {
            return methodTableEntryCount;
        }

        @Override
        public void setMethodCount(int count) {
            methodTableEntryCount = count;
        }

        @Override
        public UnsignedWord getAccountedCodeSize() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setAccountedCodeSize(UnsignedWord size) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public UnsignedWord getAccountedCodeAndDataMemorySize() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setAccountedCodeAndDataMemorySize(UnsignedWord size) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public UnsignedWord getAccountedNativeMetadataSize() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setAccountedNativeMetadataSize(UnsignedWord size) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setObjectFields(NonmovableObjectArray<Object> fields) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableObjectArray<Object> getObjectFields() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public int getTier() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setTier(int tier) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public int getState() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setState(int state) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public boolean getInvalidated() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setInvalidated(boolean value) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableArray<Byte> getCodeConstantsReferenceMapEncoding() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setCodeConstantsReferenceMapEncoding(NonmovableArray<Byte> objectsReferenceMapEncoding) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public long getCodeConstantsReferenceMapIndex() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setCodeConstantsReferenceMapIndex(long objectsReferenceMapIndex) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableArray<Integer> getDeoptimizationStartOffsets() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setDeoptimizationStartOffsets(NonmovableArray<Integer> deoptimizationStartOffsets) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableArray<Byte> getDeoptimizationEncodings() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setDeoptimizationEncodings(NonmovableArray<Byte> deoptimizationEncodings) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableObjectArray<Object> getDeoptimizationObjectConstants() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setDeoptimizationObjectConstants(NonmovableObjectArray<Object> deoptimizationObjectConstants) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public NonmovableArray<InstalledCodeObserverHandle> getCodeObserverHandles() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setCodeObserverHandles(NonmovableArray<InstalledCodeObserverHandle> handles) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public Word getGCData() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setAllObjectsAreInImageHeap(boolean value) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public boolean getAllObjectsAreInImageHeap() {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public void setIsAOTImageCode(boolean value) {
            throw VMError.shouldNotReachHere("not supported for image code");
        }

        @Override
        public boolean getIsAOTImageCode() {
            return true;
        }

        @Override
        public void setNextImageCodeInfo(CodeInfo next) {
            throw VMError.shouldNotReachHere("not supported during image generation");
        }

        @Override
        public CodeInfo getNextImageCodeInfo() {
            throw VMError.shouldNotReachHere("not supported during image generation");
        }

        @Override
        public boolean isNull() {
            return false;
        }

        @Override
        public boolean isNonNull() {
            return !isNull();
        }

        @Override
        public boolean equal(ComparableWord val) {
            throw VMError.shouldNotReachHere("not supported during image generation");
        }

        @Override
        public boolean notEqual(ComparableWord val) {
            throw VMError.shouldNotReachHere("not supported during image generation");
        }

        @Override
        public long rawValue() {
            throw VMError.shouldNotReachHere("not supported during image generation");
        }
    }
}
