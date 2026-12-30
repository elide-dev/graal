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
package com.oracle.svm.core.compress;

import com.oracle.svm.util.JVMCIReflectionUtil;
import jdk.vm.ci.meta.JavaConstant;
import com.oracle.svm.util.GuestAccess;
import java.util.IdentityHashMap;
import java.util.Arrays;
import java.util.function.Consumer;

import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.guest.staging.core.heap.UnknownPrimitiveField;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.BuildPhaseProvider.AfterCompilation;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/**
 * A large byte array of the image heap stored in zstd-compressed chunks, inflated lazily at run
 * time. Chunks are independent frames (optionally sharing one dictionary) so that consumers that
 * access the uncompressed data randomly can inflate only the chunks they touch.
 *
 * The blob itself and its arrays live in the image heap and never move, so their addresses can be
 * handed to the decoder without pinning. Inflation into unmanaged memory is uninterruptible, which
 * makes it usable from the code-info decoders; inflation into Java arrays pins the target.
 *
 * Individual chunks can be stored raw (see {@link HeapBlobProfile}): their bytes are kept verbatim
 * in {@link #compressed}, and "inflating" them is a plain copy. A raw chunk is marked by
 * {@link #RAW_CHUNK} in its {@link #chunkCompressedEnds} entry, so blobs without raw chunks have
 * the same layout as before.
 * <p>
 * A blob can also be <em>outlined</em> (see {@link OutlinedData}): its chunk tables stay in the
 * image heap, but the stored bytes of its chunks from {@link #firstOutlinedChunk} on live in a role
 * file outside the mapped image, under an {@link #outlinedReference}; {@link #compressed} holds only
 * the stored bytes of the chunks before (none if the whole blob is outlined). Callers must make
 * outlined chunks available with {@link #ensureAvailable} or {@link #ensureChunkAvailable} before
 * inflating them.
 */
public final class CompressedBlob {
    /*
     * Blobs are created after the static analysis (for example from the encoded frame information),
     * so the analysis must not fold their field values; the annotations defer reading the values
     * to the end of compilation.
     */

    /** The stored chunk frames that are not outlined, concatenated; null if the blob is outlined entirely. */
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) private byte[] compressed;
    /** Uncompressed start offset of each chunk; one extra entry holds the total uncompressed length. */
    @UnknownObjectField(availability = AfterCompilation.class) private int[] chunkStarts;
    /**
     * End offset (exclusive) of each chunk's frame within {@link #compressed}, with
     * {@link #RAW_CHUNK} set for chunks stored uncompressed.
     */
    @UnknownObjectField(availability = AfterCompilation.class) private int[] chunkCompressedEnds;
    /** Optional zstd dictionary shared by all chunks, possibly also by other blobs. */
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) private ZstdDictionary dictionary;

    /** The {@link OutlinedData} reference of the stored bytes, or {@link #NOT_OUTLINED}. */
    @UnknownPrimitiveField(availability = AfterCompilation.class) private int outlinedReference;
    /** One SHA-256 digest per external frame, retained in the executable. */
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) private byte[] sidecarDigests;
    /** The first chunk whose stored bytes are outlined, if {@link #outlinedReference} is set. */
    @UnknownPrimitiveField(availability = AfterCompilation.class) private int firstOutlinedChunk;

    private static final int NOT_OUTLINED = -1;

    /** Marks a chunk whose bytes are stored uncompressed. Offsets never use the sign bit. */
    private static final int RAW_CHUNK = 0x80000000;

    /**
     * Copy only the finalized compressed representation. A resource group can share both a
     * blob and a dictionary. Keep their identities across the group, and register the same
     * guest arrays as immutable that we published to the image.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static final class GuestCopies {
        private final GuestAccess guest = GuestAccess.get();
        private final IdentityHashMap<Object, JavaConstant> copies = new IdentityHashMap<>();

        public JavaConstant copy(Object value) {
            if (value == null) {
                return JavaConstant.NULL_POINTER;
            }
            JavaConstant prior = copies.get(value);
            if (prior != null) {
                return prior;
            }
            JavaConstant result = switch (value) {
                case byte[] bytes -> guest.getSnippetReflection().forObject(bytes);
                case int[] indexes -> guest.getSnippetReflection().forObject(indexes);
                case ZstdDictionary dictionary -> {
                    var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(ZstdDictionary.class), guest.lookupType(byte[].class));
                    yield guest.invoke(constructor, null, copy(dictionary.getBytes()));
                }
                case CompressedBlob blob -> copyBlob(blob);
                case CompressedBlob[] blobs -> {
                    JavaConstant[] elements = new JavaConstant[blobs.length];
                    for (int i = 0; i < blobs.length; i++) {
                        elements[i] = copy(blobs[i]);
                    }
                    yield guest.asArrayConstant(guest.lookupType(CompressedBlob.class), elements);
                }
                default -> throw VMError.shouldNotReachHere("Unexpected compressed data component: " + value.getClass());
            };
            copies.put(value, result);
            return result;
        }

        private JavaConstant copyBlob(CompressedBlob blob) {
            var type = guest.lookupType(CompressedBlob.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.lookupType(byte[].class), guest.lookupType(int[].class), guest.lookupType(int[].class),
                            guest.lookupType(ZstdDictionary.class));
            JavaConstant result = guest.invoke(constructor, null, copy(blob.compressed), copy(blob.chunkStarts), copy(blob.chunkCompressedEnds), copy(blob.dictionary));
            if (blob.isOutlinedHosted()) {
                guest.writeField(JVMCIReflectionUtil.getUniqueDeclaredField(type, "outlinedReference"), result, JavaConstant.forInt(blob.outlinedReference));
                guest.writeField(JVMCIReflectionUtil.getUniqueDeclaredField(type, "firstOutlinedChunk"), result, JavaConstant.forInt(blob.firstOutlinedChunk));
                guest.writeField(JVMCIReflectionUtil.getUniqueDeclaredField(type, "sidecarDigests"), result, copy(blob.sidecarDigests));
            }
            return result;
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private CompressedBlob(byte[] compressed, int[] chunkStarts, int[] chunkCompressedEnds, ZstdDictionary dictionary) {
        this.compressed = compressed;
        this.chunkStarts = chunkStarts;
        this.chunkCompressedEnds = chunkCompressedEnds;
        this.dictionary = dictionary;
        this.outlinedReference = NOT_OUTLINED;
    }

    /**
     * Creates a blob from already compressed chunks.
     *
     * @param chunkStarts uncompressed start offset of every chunk, followed by the total
     *            uncompressed length
     * @param chunkCompressedEnds exclusive end offset of every chunk frame in {@code compressed}
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static CompressedBlob create(byte[] compressed, int[] chunkStarts, int[] chunkCompressedEnds, ZstdDictionary dictionary) {
        return create(compressed, chunkStarts, chunkCompressedEnds, null, dictionary);
    }

    /**
     * Creates a blob from already compressed chunks, some of which may be stored raw.
     *
     * @param rawChunks for every chunk whether its bytes are stored uncompressed in
     *            {@code compressed}; null if all chunks are compressed
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static CompressedBlob create(byte[] compressed, int[] chunkStarts, int[] chunkCompressedEnds, boolean[] rawChunks, ZstdDictionary dictionary) {
        VMError.guarantee(chunkStarts.length == chunkCompressedEnds.length + 1, "Chunk tables must describe the same number of chunks");
        VMError.guarantee(chunkCompressedEnds.length == 0 || chunkCompressedEnds[chunkCompressedEnds.length - 1] == compressed.length, "Chunk frames must cover the compressed data");
        VMError.guarantee(rawChunks == null || rawChunks.length == chunkCompressedEnds.length, "Raw chunk flags must describe every chunk");
        int[] ends = chunkCompressedEnds.clone();
        for (int chunk = 0; rawChunks != null && chunk < ends.length; chunk++) {
            if (rawChunks[chunk]) {
                int frameLength = ends[chunk] - (chunk == 0 ? 0 : chunkCompressedEnds[chunk - 1]);
                VMError.guarantee(frameLength == chunkStarts[chunk + 1] - chunkStarts[chunk], "A raw chunk must be stored with its uncompressed length");
                ends[chunk] |= RAW_CHUNK;
            }
        }
        return new CompressedBlob(compressed, chunkStarts, ends, dictionary);
    }

    /**
     * Creates a blob whose bytes are stored raw as a single chunk, for data that is not worth
     * compressing but is outlined.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static CompressedBlob createRaw(byte[] data) {
        return create(data, new int[]{0, data.length}, new int[]{data.length}, new boolean[]{true}, null);
    }

    /**
     * The stored bytes of the chunks from {@code firstChunk} on of a blob that is not outlined, for
     * writing them to an outlined file.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public byte[] getStoredBytes(int firstChunk) {
        VMError.guarantee(compressed != null && !isOutlinedHosted(), "Blob is already outlined");
        return Arrays.copyOfRange(compressed, getFrameStart(firstChunk), compressed.length);
    }

    /** The end of the chunk's stored frame, relative to the stored frame of {@code firstChunk}. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public int getStoredChunkEnd(int firstChunk, int chunk) {
        return getFrameEnd(chunk) - getFrameStart(firstChunk);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private boolean isOutlinedHosted() {
        return outlinedReference != NOT_OUTLINED;
    }

    /** Whether every chunk from {@code firstChunk} on is stored raw. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public boolean isAllRaw(int firstChunk) {
        for (int chunk = firstChunk; chunk < getChunkCount(); chunk++) {
            if (!isRawChunk(chunk)) {
                return false;
            }
        }
        return true;
    }

    /** The number of bytes this blob stores in the image heap: no stored bytes if outlined. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public int getImageHeapLength() {
        return (compressed == null ? 0 : compressed.length) + getDictionaryLength();
    }

    /**
     * A copy of this blob whose stored bytes of the chunks from {@code firstChunk} on are outlined
     * under the given reference; the bytes of the chunks before stay in the image heap.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public CompressedBlob toOutlined(int reference, int firstChunk, byte[] digests) {
        VMError.guarantee(compressed != null && !isOutlinedHosted() && reference >= 0, "Blob is already outlined");
        VMError.guarantee(firstChunk >= 0 && firstChunk < getChunkCount(), "No chunk to outline");
        byte[] kept = firstChunk == 0 ? null : Arrays.copyOf(compressed, getFrameStart(firstChunk));
        CompressedBlob result = new CompressedBlob(kept, chunkStarts, chunkCompressedEnds, dictionary);
        result.outlinedReference = reference;
        result.firstOutlinedChunk = firstChunk;
        result.sidecarDigests = digests;
        return result;
    }

    /** The byte arrays this blob stores in the image heap, for build-time size reporting. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public void forEachImageHeapArray(Consumer<byte[]> consumer) {
        if (compressed != null) {
            consumer.accept(compressed);
        }
        if (sidecarDigests != null) {
            consumer.accept(sidecarDigests);
        }
    }

    /** Registers the blob and its arrays as immutable, e.g. with {@code access::registerAsImmutable}. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public void registerAsImmutable(Consumer<Object> registerAsImmutable) {
        registerAsImmutable.accept(this);
        if (compressed != null) {
            registerAsImmutable.accept(compressed);
        }
        if (sidecarDigests != null) {
            registerAsImmutable.accept(sidecarDigests);
        }
        registerAsImmutable.accept(chunkStarts);
        registerAsImmutable.accept(chunkCompressedEnds);
        if (dictionary != null) {
            dictionary.registerAsImmutable(registerAsImmutable);
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getUncompressedLength() {
        return chunkStarts[chunkStarts.length - 1];
    }

    /** The number of stored bytes (compressed frames and raw chunks), wherever they are stored. */
    public int getCompressedLength() {
        int chunkCount = getChunkCount();
        return chunkCount == 0 ? 0 : getFrameEnd(chunkCount - 1);
    }

    /** Whether stored bytes of this blob live outside the image heap. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean isOutlined() {
        return OutlinedData.isEnabled() && outlinedReference != NOT_OUTLINED;
    }

    /** Whether the stored bytes of the chunk live outside the image heap. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean isChunkOutlined(int chunk) {
        return isOutlined() && chunk >= firstOutlinedChunk;
    }

    /** The uncompressed offset from which on the data is outlined; the length if nothing is. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getOutlinedStart() {
        return isOutlined() ? getChunkStart(firstOutlinedChunk) : getUncompressedLength();
    }

    /**
     * Makes all stored bytes accessible, for consumers that inflate the whole blob: a no-op for
     * blobs in the image heap; maps an outlined blob and verifies all of its chunks. Must be called
     * from interruptible code before chunks of an outlined blob are inflated. Returns false if
     * outlined bytes are unavailable and their role is optional. Does not allocate Java objects.
     */
    public boolean ensureAvailable() {
        if (!ensureMapped()) {
            return false;
        }
        return !isOutlined() || verifyAllFrames();
    }

    /**
     * Maps an outlined blob, verifying payloads only for roles set to eager verification. See {@link #ensureAvailable}.
     */
    public boolean ensureMapped() {
        if (!isOutlined()) {
            return true;
        }
        boolean eager = OutlinedData.usesSidecars() && CompressedBlobOptions.verifyAtMapping(OutlinedData.getRole(outlinedReference));
        return OutlinedData.ensureBlob(outlinedReference, getCompressedLength() - getFrameStart(firstOutlinedChunk), getUncompressedLength() - getChunkStart(firstOutlinedChunk),
                        getChunkCount() - firstOutlinedChunk, eager ? this : null);
    }

    /**
     * Makes one chunk accessible, for consumers that inflate chunks on demand: maps an outlined
     * blob and verifies the chunk on first use. See {@link #ensureAvailable}.
     */
    public boolean ensureChunkAvailable(int chunk) {
        if (!isChunkOutlined(chunk)) {
            return true;
        }
        if (!ensureMapped()) {
            return false;
        }
        return verifyFrame(chunk);
    }

    boolean verifyAllFrames() {
        for (int chunk = firstOutlinedChunk; chunk < getChunkCount(); chunk++) {
            if (!verifyFrame(chunk)) {
                return false;
            }
        }
        return true;
    }

    private boolean verifyFrame(int chunk) {
        int base = getFrameStart(firstOutlinedChunk);
        int start = getFrameStart(chunk);
        return OutlinedData.ensureChunk(outlinedReference, chunk - firstOutlinedChunk, start - base, getFrameEnd(chunk) - start, sidecarDigests);
    }

    /**
     * Verifies an outlined chunk from uninterruptible code, for consumers that inflate chunks on
     * demand during stack walks. Its role must have been mapped before by {@link #ensureMapped}
     * from interruptible code: the image fails fatally if it was not, or if the chunk is corrupt.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void ensureMappedChunkAvailable(int chunk) {
        if (isChunkOutlined(chunk)) {
            int base = getFrameStart(firstOutlinedChunk);
            int start = getFrameStart(chunk);
            OutlinedData.ensureMappedChunk(outlinedReference, chunk - firstOutlinedChunk, start - base, getFrameEnd(chunk) - start, sidecarDigests);
        }
    }

    /** The outlined-data role of an outlined blob. */
    public int getOutlinedRole() {
        assert isOutlined();
        return OutlinedData.getRole(outlinedReference);
    }

    /** The address of the chunk's stored frame. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private Pointer getStoredFrame(int chunk) {
        if (isChunkOutlined(chunk)) {
            return OutlinedData.getBlobStart(outlinedReference).add(getFrameStart(chunk) - getFrameStart(firstOutlinedChunk));
        }
        assert Heap.getHeap().isInImageHeap(compressed) : "Compressed blobs must live in the image heap";
        return arrayData(compressed).add(getFrameStart(chunk));
    }

    public int getDictionaryLength() {
        return dictionary == null ? 0 : dictionary.getLength();
    }

    public ZstdDictionary getDictionary() {
        return dictionary;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getChunkCount() {
        return chunkCompressedEnds.length;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getChunkStart(int chunk) {
        return chunkStarts[chunk];
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getChunkLength(int chunk) {
        return chunkStarts[chunk + 1] - chunkStarts[chunk];
    }

    /** Whether the chunk is stored uncompressed, so that "inflating" it is a plain copy. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean isRawChunk(int chunk) {
        return (chunkCompressedEnds[chunk] & RAW_CHUNK) != 0;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private int getFrameEnd(int chunk) {
        return chunkCompressedEnds[chunk] & ~RAW_CHUNK;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private int getFrameStart(int chunk) {
        return chunk == 0 ? 0 : getFrameEnd(chunk - 1);
    }

    /** Returns the index of the chunk that contains the given uncompressed offset. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getChunkIndex(int uncompressedOffset) {
        int low = 0;
        int high = chunkCompressedEnds.length - 1;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (chunkStarts[mid] <= uncompressedOffset) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    /**
     * Inflates one chunk into unmanaged memory. {@code dst} must provide at least
     * {@link #getChunkLength} bytes.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void inflateChunkTo(int chunk, Pointer dst, UnsignedWord dstCapacity) {
        int srcStart = getFrameStart(chunk);
        int srcLength = getFrameEnd(chunk) - srcStart;
        Pointer src = getStoredFrame(chunk);
        if (isRawChunk(chunk)) {
            assert dstCapacity.aboveOrEqual(srcLength) : "Destination too small for a raw chunk";
            UnmanagedMemoryUtil.copy(src, dst, Word.unsigned(srcLength));
            return;
        }

        PointerBase dctx = Zstd.ZSTD_createDCtx();
        if (dctx.isNull()) {
            throw VMError.shouldNotReachHere("zstd: cannot allocate decompression context");
        }
        UnsignedWord result;
        if (dictionary == null) {
            result = Zstd.ZSTD_decompressDCtx(dctx, dst, dstCapacity, src, Word.unsigned(srcLength));
        } else {
            result = Zstd.ZSTD_decompress_usingDDict(dctx, dst, dstCapacity, src, Word.unsigned(srcLength), dictionary.getDDict());
        }
        Zstd.ZSTD_freeDCtx(dctx);
        if (Zstd.ZSTD_isError(result) != 0 || result.notEqual(Word.unsigned(getChunkLength(chunk)))) {
            reportInflationFailure(chunk, result, srcStart, srcLength);
        }
    }

    @Uninterruptible(reason = "Fatal error reporting, called from uninterruptible code.", calleeMustBe = false, mayBeInlined = true)
    private void reportInflationFailure(int chunk, UnsignedWord result, int srcStart, int srcLength) {
        Log log = Log.log();
        log.string("zstd: inflating image-heap blob chunk ").signed(chunk).string(" of ").signed(getChunkCount()).string(" failed: ");
        if (Zstd.ZSTD_isError(result) != 0) {
            log.string(Zstd.ZSTD_getErrorName(result));
        } else {
            log.string("inflated ").unsigned(result).string(" bytes, expected ").signed(getChunkLength(chunk));
        }
        log.string(" (compressed ").signed(srcLength).string(" bytes at ").signed(srcStart).string(", dictionary ").signed(getDictionaryLength()).string(" bytes)").newline();
        throw VMError.shouldNotReachHere("zstd: inflating an image-heap blob chunk failed");
    }

    /** Inflates one chunk into a new Java array. Outlined blobs must be {@link #ensureAvailable available}. */
    public byte[] inflateChunk(int chunk) {
        byte[] result = new byte[getChunkLength(chunk)];
        try (PinnedObject pin = PinnedObject.create(result)) {
            inflateChunkTo(chunk, pin.addressOfArrayElement(0), Word.unsigned(result.length));
        }
        return result;
    }

    /** Inflates the whole blob into a new Java array. Outlined blobs must be {@link #ensureAvailable available}. */
    public byte[] inflateAll() {
        byte[] result = new byte[getUncompressedLength()];
        try (PinnedObject pin = PinnedObject.create(result)) {
            for (int chunk = 0; chunk < getChunkCount(); chunk++) {
                inflateChunkTo(chunk, pin.addressOfArrayElement(getChunkStart(chunk)), Word.unsigned(getChunkLength(chunk)));
            }
        }
        return result;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static Pointer arrayData(byte[] array) {
        return NonmovableArrays.getArrayBase(NonmovableArrays.fromImageHeap(array));
    }
}
