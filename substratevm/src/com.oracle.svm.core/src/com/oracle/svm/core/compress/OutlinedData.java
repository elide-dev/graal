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

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;

/**
 * Outlined data: cold image-heap blobs whose payload is stored outside the mapped image, in
 * separate files that are mapped lazily on first use. The chunk tables of an outlined
 * {@link CompressedBlob} stay in the image heap; only its payload bytes move.
 * <p>
 * Every outlined blob belongs to one <em>role</em>, decided at build time. A role groups data with
 * the same loading trigger, so that the common path of an application never touches the files of
 * the roles it does not need:
 * <ul>
 * <li>{@link #ROLE_ERROR}: data needed only when an exception or crash is reported.</li>
 * <li>{@link #ROLE_JIT}: data needed only at the first runtime compilation.</li>
 * <li>{@link #ROLE_DEOPT}: data needed only at the first deoptimization.</li>
 * <li>{@link #ROLE_DIAGNOSTICS}: heap-dump metadata.</li>
 * <li>{@link #ROLE_JFR}: built-in flight recording configurations.</li>
 * <li>{@link #ROLE_RESOURCES}: embedded resource bytes.</li>
 * <li>{@link #ROLE_LANG}: language runtime data (e.g. marshalled bytecode, locale data).</li>
 * </ul>
 * <p>
 * A sidecar contains the first 32 bytes of the header (magic, version, role and image id) and
 * one flat payload. The executable supplies all chunk boundaries and SHA-256 digests. Lazy mapping
 * only checks the header and file length. Eager verification checks every frame at mapping time.
 * <p>
 * The embedded format stores each role in its own non-allocated ({@code SHF_ALLOC} clear) ELF section of the
 * image file, so the loader never maps it. Each role file starts with a small header that binds it
 * to this image through a 128-bit image id that the builder also writes into the image as
 * {@link CGlobalData}, followed by a directory with one entry per blob (location, stored and raw
 * length, storage flags, chunk count, an XXH64 of the stored bytes and the location of a table with
 * an XXH64 per stored chunk). Blob bodies are page-aligned relative to the start of the file.
 * <p>
 * A role file is mapped read-only and private at the first {@link #ensureBlob} of one of its blobs,
 * from interruptible code. Every chunk is checksummed when it is first used ({@link #ensureChunk}),
 * so a run reads only the chunks it needs; a role file that is missing, belongs to another image or
 * fails validation, and a chunk whose checksum does not match, is treated as missing. What a consumer does then depends on the role's policy
 * ({@link CompressedBlobOptions#OutlinedData}): {@code optional} lets the consumer degrade (e.g.
 * heap dumps report that they are unsupported), {@code require} makes it a fatal error.
 * <p>
 * Uninterruptible code (inflation of chunks, see {@link CompressedBlob#inflateChunkTo}) only ever
 * dereferences memory of a role that was mapped and verified before: page faults are fine, file
 * I/O and allocation are not. Anything the GC or the stack walker needs must not be outlined.
 * <p>
 * <h2>Code regions (planned)</h2> The format is meant to carry executable code later (e.g. deopt
 * target variants, the runtime compiler, language code) without a format change: a role file with
 * {@link #FILE_CODE} set lists regions instead of blobs, each with its link-time offset from the
 * image base ({@link #ENTRY_LINK_OFFSET}) and {@link #FLAG_CODE}; bodies are aligned to
 * {@link #HEADER_BODY_ALIGNMENT} (a page or larger) so that each region can be mapped with
 * {@code MAP_FIXED} at its offset inside an address range the image reserves at startup. Relative
 * calls and heap-base-relative references then stay valid because the address layout is the one
 * of the link. The image id binds code files exactly like data files, and the per-role policy
 * decides between a hard failure and trap stubs when an optional code file is missing. The
 * data mapper below rejects code files.
 * <p>
 * The state is process-wide (like the image file itself): all isolates of a process share the
 * mappings, which stay mapped until the process exits.
 */
public final class OutlinedData {
    public static final int ROLE_ERROR = 0;
    public static final int ROLE_JIT = 1;
    public static final int ROLE_DEOPT = 2;
    public static final int ROLE_DIAGNOSTICS = 3;
    public static final int ROLE_RESOURCES = 4;
    public static final int ROLE_LANG = 5;
    public static final int ROLE_JFR = 6;
    public static final int ROLE_COUNT = 7;

    /** Role names as used in section names and in {@link CompressedBlobOptions#OutlinedData}. */
    private static final String[] ROLE_NAMES = {"error", "jit", "deopt", "diagnostics", "resources", "lang", "jfr"};

    /** Section name prefix; the role name follows, e.g. {@code .svm_outlined.diagnostics}. */
    public static final String SECTION_PREFIX = ".svm_outlined.";

    /** "SVMOUTLD" in little-endian byte order. */
    public static final long MAGIC = 0x444C54554F4D5653L;
    public static final int VERSION = 1;
    public static final int IMAGE_ID_SIZE = 16;

    /* Header layout. */
    public static final int HEADER_SIZE = 64;
    public static final int HEADER_MAGIC = 0;
    public static final int HEADER_VERSION = 8;
    public static final int HEADER_ROLE = 12;
    public static final int HEADER_IMAGE_ID = 16;
    public static final int DIGEST_SIZE = 32;
    public static final int SIDECAR_HEADER_SIZE = HEADER_IMAGE_ID + IMAGE_ID_SIZE;
    public static final int HEADER_BLOB_COUNT = 32;
    public static final int HEADER_ENTRY_SIZE = 36;
    public static final int HEADER_DIRECTORY_OFFSET = 40;
    public static final int HEADER_TOTAL_LENGTH = 48;
    public static final int HEADER_FILE_FLAGS = 56;
    public static final int HEADER_BODY_ALIGNMENT = 60;

    /*
     * File flags. A code file ({@link #FILE_CODE}) holds executable regions of the image that are
     * mapped at fixed offsets from the image base ({@link #ENTRY_LINK_OFFSET}), with PROT_EXEC; data
     * files hold blobs mapped anywhere, read-only. This mapper handles data files only and rejects
     * code files; a code mapper reserves the image's address range and maps every region at its
     * link-time offset (see the design notes in the class documentation).
     */
    public static final int FILE_CODE = 1;

    /* Directory entry layout. */
    public static final int ENTRY_SIZE = 64;
    public static final int ENTRY_KIND = 0;
    public static final int ENTRY_ID = 4;
    public static final int ENTRY_OFFSET = 8;
    public static final int ENTRY_LENGTH = 16;
    public static final int ENTRY_RAW_LENGTH = 24;
    public static final int ENTRY_FLAGS = 32;
    public static final int ENTRY_CHUNK_COUNT = 36;
    /** XXH64 of all stored bytes of the blob, for tools; the run time verifies per chunk. */
    public static final int ENTRY_HASH = 40;
    /** Link-time offset of a code region from the image base; 0 for data blobs. */
    public static final int ENTRY_LINK_OFFSET = 48;
    /** File offset of the XXH64 of every stored chunk frame (one 8-byte hash per chunk). */
    public static final int ENTRY_CHUNK_HASHES = 56;

    /* Directory entry flags. */
    public static final int FLAG_RAW = 1;
    public static final int FLAG_ZSTD = 2;
    public static final int FLAG_DICTIONARY = 4;
    /** The entry is an executable code region (only in {@link #FILE_CODE} files). */
    public static final int FLAG_CODE = 8;

    /* Blob kinds, recorded in the directory for diagnostics. */
    public static final int KIND_HEAP_DUMP_METADATA = 1;
    public static final int KIND_GRAPH_ENCODINGS = 2;
    /** The deoptimization-entry frames at the end of the frame information of image code. */
    public static final int KIND_DEOPT_FRAME_INFO = 3;
    public static final int KIND_RESOURCE = 4;
    public static final int KIND_JFR_CONFIGURATION = 5;

    /** Body alignment within a role file, so that bodies can be mapped or advised separately. */
    public static final int BODY_ALIGNMENT = 4096;

    /** An outlined reference packs the role into the top byte and the directory index below. */
    private static final int ROLE_SHIFT = 24;
    private static final int INDEX_MASK = (1 << ROLE_SHIFT) - 1;

    /* Reasons why a role is unavailable, for diagnostics. */
    private static final int REASON_NONE = 0;
    private static final int REASON_NO_FILE = 1;
    private static final int REASON_BAD_HEADER = 2;
    private static final int REASON_OTHER_IMAGE = 3;
    private static final int REASON_CHECKSUM = 4;
    private static final int REASON_NO_MEMORY = 5;
    private static final String[] REASONS = {"available", "the section is missing from the image file or the image file cannot be opened",
                    "the section header or directory is invalid", "the data belongs to a different image", "a blob does not match its checksum", "out of native memory"};

    /**
     * Per role: 0 if not yet mapped, {@link #UNAVAILABLE} if mapping failed, or a pointer to the
     * native mapping record: {base, length, blob count, mapping start, mapping length} followed
     * by one verification state byte per blob.
     */
    private static final CGlobalData<Pointer> MAPPINGS = CGlobalDataFactory.createBytes(() -> new byte[ROLE_COUNT * 8]);
    /** Per role: the {@code REASON_*} code of the last failure. */
    private static final CGlobalData<Pointer> REASON_CODES = CGlobalDataFactory.createBytes(() -> new byte[ROLE_COUNT * 4]);
    private static final CGlobalData<Pointer> IMAGE_ID = CGlobalDataFactory.createBytes(OutlinedData::getHostedImageId);

    private static final long UNAVAILABLE = 1;
    private static final int RECORD_BASE = 0;
    private static final int RECORD_LENGTH = 8;
    private static final int RECORD_COUNT = 16;
    private static final int RECORD_MAPPING_START = 24;
    private static final int RECORD_MAPPING_LENGTH = 32;
    private static final int RECORD_STATES = 40;

    private static final byte STATE_UNVERIFIED = 0;
    private static final byte STATE_VERIFIED = 1;
    private static final byte STATE_CORRUPT = 2;

    @Platforms(Platform.HOSTED_ONLY.class)//
    private static byte[] hostedImageId;

    private OutlinedData() {
    }

    /**
     * Whether this image stores blobs outlined. Requires blob storage to be enabled
     * ({@link CompressedBlobOptions#isEnabled}, so that Web Image is excluded), an operating
     * system that can map them ({@link OutlinedDataProvider}), and the LIR backend; layered images
     * keep everything in the primary.
     */
    @Fold
    public static boolean isEnabled() {
        return CompressedBlobOptions.OutlineHeapBlobs.getValue() && CompressedBlobOptions.isEnabled() && ImageSingletons.contains(OutlinedDataProvider.class) &&
                        SubstrateOptions.useLIRBackend() && !ImageLayerBuildingSupport.buildingImageLayer();
    }

    @Fold
    public static boolean usesSidecars() {
        return CompressedBlobOptions.OutlinedDataSidecars.getValue();
    }

    /** The random id that binds the role files to this image, generated once per build. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static synchronized byte[] getHostedImageId() {
        if (hostedImageId == null) {
            byte[] id = new byte[IMAGE_ID_SIZE];
            new SecureRandom().nextBytes(id);
            hostedImageId = id;
        }
        return hostedImageId.clone();
    }

    public static String getRoleName(int role) {
        return ROLE_NAMES[role];
    }

    public static String getSectionName(int role) {
        return SECTION_PREFIX + ROLE_NAMES[role];
    }

    /** Section name bytes, NUL-terminated, for the runtime lookup. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static byte[] getSectionNameBytes(int role) {
        byte[] name = getSectionName(role).getBytes(StandardCharsets.US_ASCII);
        byte[] result = new byte[name.length + 1];
        System.arraycopy(name, 0, result, 0, name.length);
        return result;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int makeReference(int role, int index) {
        return (role << ROLE_SHIFT) | index;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int getRole(int reference) {
        return reference >>> ROLE_SHIFT;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int getIndex(int reference) {
        return reference & INDEX_MASK;
    }

    /**
     * Maps the role and checks the expected layout without allocating Java objects. Lazy roles
     * defer payload verification to {@link #ensureChunk}. Unavailable optional data returns false.
     * Required data fails fatally.
     *
     * @param storedLength the expected number of stored (possibly compressed) bytes
     * @param rawLength the expected number of bytes after inflation
     * @param chunkCount the expected number of chunks
     * @param eagerBlob sidecar to verify immediately, or null for lazy verification
     */
    public static boolean ensureBlob(int reference, long storedLength, long rawLength, int chunkCount, CompressedBlob eagerBlob) {
        int role = getRole(reference);
        int index = getIndex(reference);
        Pointer record = getOrMapRole(role, storedLength, chunkCount);
        if (record.isNull()) {
            return unavailable(role);
        }
        if (index >= record.readWord(RECORD_COUNT).rawValue()) {
            setReason(role, REASON_BAD_HEADER);
            return unavailable(role);
        }
        Pointer stateAddress = record.add(RECORD_STATES + index);
        byte state = stateAddress.readByte(0);
        if (usesSidecars()) {
            // The mapping is process-wide, but two isolates can request different policies.
            // Do not let a successful lazy map count as an eager verification.
            if (eagerBlob != null) {
                Pointer eagerState = record.add(RECORD_STATES + 1 + chunkCount);
                byte checked = eagerState.readByte(0);
                if (checked == STATE_UNVERIFIED) {
                    checked = eagerBlob.verifyAllFrames() ? STATE_VERIFIED : STATE_CORRUPT;
                    eagerState.writeByte(0, checked);
                }
                if (checked != STATE_VERIFIED) {
                    setReason(role, REASON_CHECKSUM);
                    return unavailable(role);
                }
            }
            return true;
        }
        if (state == STATE_UNVERIFIED) {
            Pointer entry = getEntry(record.readWord(RECORD_BASE), index);
            boolean valid = entry.readLong(ENTRY_LENGTH) == storedLength && entry.readLong(ENTRY_RAW_LENGTH) == rawLength && entry.readInt(ENTRY_CHUNK_COUNT) == chunkCount;
            /* Racing checks compute the same result. */
            state = valid ? STATE_VERIFIED : STATE_CORRUPT;
            stateAddress.writeByte(0, state);
        }
        if (state != STATE_VERIFIED) {
            setReason(role, REASON_BAD_HEADER);
            return unavailable(role);
        }
        return true;
    }

    /**
     * Verifies one chunk of an outlined blob against its stored digest on first touch, so that only the
     * chunks a run uses are read. {@link #ensureBlob} must have succeeded before. Like
     * {@link #ensureBlob}, returns false or fails fatally if the chunk is corrupt.
     *
     * @param frameStart offset of the chunk's stored frame within the blob's stored bytes
     * @param frameLength length of the chunk's stored frame
     */
    public static boolean ensureChunk(int reference, int chunk, long frameStart, long frameLength, byte[] digests) {
        int role = getRole(reference);
        int index = getIndex(reference);
        Pointer record = getRecord(role);
        VMError.guarantee(record.isNonNull() && record.readByte(RECORD_STATES + index) == STATE_VERIFIED, "ensureBlob must succeed before ensureChunk");
        if (verifyChunk(record, index, chunk, frameStart, frameLength, digests) != STATE_VERIFIED) {
            setReason(role, REASON_CHECKSUM);
            return unavailable(role);
        }
        return true;
    }

    /**
     * Like {@link #ensureChunk}, but callable from uninterruptible code (e.g., while walking a
     * stack): the role must have been mapped and the blob checked by {@link #ensureBlob} before.
     * There is no fallback at that point, so a role that was not mapped or a corrupt chunk is a
     * fatal error.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static void ensureMappedChunk(int reference, int chunk, long frameStart, long frameLength, byte[] digests) {
        int role = getRole(reference);
        int index = getIndex(reference);
        Pointer record = getRecord(role);
        if (record.isNull() || record.readByte(RECORD_STATES + index) != STATE_VERIFIED) {
            throw VMError.shouldNotReachHere("Outlined image data accessed before it was mapped");
        }
        if (verifyChunk(record, index, chunk, frameStart, frameLength, digests) != STATE_VERIFIED) {
            throw VMError.shouldNotReachHere("Outlined image data is corrupt: a chunk does not match its checksum");
        }
    }

    /** Verifies a chunk on first use and returns its state. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static byte verifyChunk(Pointer record, int index, int chunk, long frameStart, long frameLength, byte[] digests) {
        Pointer base = record.readWord(RECORD_BASE);
        if (usesSidecars() && (chunk < 0 || chunk >= digests.length / DIGEST_SIZE || frameStart < 0 || frameLength < 0 ||
                        frameLength > record.readWord(RECORD_LENGTH).rawValue() - SIDECAR_HEADER_SIZE - frameStart)) {
            return STATE_CORRUPT;
        }
        long first = usesSidecars() ? 0 : getFirstChunkState(base, index);
        Pointer stateAddress = record.add(Word.unsigned(RECORD_STATES + record.readWord(RECORD_COUNT).rawValue() + first + chunk));
        byte state = stateAddress.readByte(0);
        if (state == STATE_UNVERIFIED && usesSidecars()) {
            boolean valid = OutlinedDataProvider.singleton().verifyFrame(base.add(Word.unsigned(frameStart)), (int) frameLength, digests, chunk);
            state = valid ? STATE_VERIFIED : STATE_CORRUPT;
            stateAddress.writeByte(0, state);
        } else if (state == STATE_UNVERIFIED) {
            Pointer entry = getEntry(base, index);
            boolean valid = chunk >= 0 && chunk < entry.readInt(ENTRY_CHUNK_COUNT) && frameStart >= 0 && frameLength >= 0 && frameStart + frameLength <= entry.readLong(ENTRY_LENGTH);
            if (valid) {
                long expected = base.readLong(Word.unsigned(entry.readLong(ENTRY_CHUNK_HASHES) + chunk * 8L));
                valid = XXH64.hash(base.add(Word.unsigned(entry.readLong(ENTRY_OFFSET) + frameStart)), frameLength, 0) == expected;
            }
            /* Racing verifications compute the same result. */
            state = valid ? STATE_VERIFIED : STATE_CORRUPT;
            stateAddress.writeByte(0, state);
        }
        return state;
    }

    /** Index of the blob's first chunk among the chunk states of its role. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long getFirstChunkState(Pointer base, int index) {
        long first = 0;
        for (int i = 0; i < index; i++) {
            first += getEntry(base, i).readInt(ENTRY_CHUNK_COUNT) & 0xFFFFFFFFL;
        }
        return first;
    }

    /** Whether {@link #ensureBlob} succeeded for this blob before; does not map anything. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isBlobAvailable(int reference) {
        Pointer record = getRecord(getRole(reference));
        return record.isNonNull() && record.readByte(RECORD_STATES + getIndex(reference)) == STATE_VERIFIED;
    }

    /**
     * The address of an outlined blob's stored bytes. The blob must have been made available with
     * {@link #ensureBlob} before.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static Pointer getBlobStart(int reference) {
        Pointer record = getRecord(getRole(reference));
        if (record.isNull()) {
            throw VMError.shouldNotReachHere("Outlined image data accessed before it was mapped");
        }
        int index = getIndex(reference);
        assert record.readByte(RECORD_STATES + index) == STATE_VERIFIED : "outlined blob was not verified";
        Pointer base = record.readWord(RECORD_BASE);
        return usesSidecars() ? base : base.add(Word.unsigned(getEntry(base, index).readLong(ENTRY_OFFSET)));
    }

    /** Whether a role file is mapped (for tests and diagnostics); does not map anything. */
    public static boolean isRoleMapped(int role) {
        return getRecord(role).isNonNull();
    }

    /** A human-readable reason why the role's data is unavailable. Does not allocate. */
    public static String getUnavailableReason(int role) {
        int reason = REASON_CODES.get().readInt(role * 4);
        if (usesSidecars() && reason == REASON_NO_FILE) {
            return "the sidecar is missing or cannot be mapped";
        }
        if (usesSidecars() && reason == REASON_BAD_HEADER) {
            return "the sidecar header or length is invalid";
        }
        return REASONS[reason];
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static Pointer getRecord(int role) {
        Word value = MAPPINGS.get().readWord(role * 8);
        return value.aboveThan(Word.unsigned(UNAVAILABLE)) ? (Pointer) value : Word.nullPointer();
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static Pointer getEntry(Pointer base, int index) {
        return base.add(Word.unsigned(base.readLong(HEADER_DIRECTORY_OFFSET))).add(index * ENTRY_SIZE);
    }

    private static void setReason(int role, int reason) {
        REASON_CODES.get().writeInt(role * 4, reason);
    }

    private static boolean unavailable(int role) {
        if (CompressedBlobOptions.isOutlinedRoleRequired(role)) {
            Log.log().string("Fatal error: the outlined image data of role '").string(ROLE_NAMES[role]).string("' (").string(SECTION_PREFIX).string(ROLE_NAMES[role])
                            .string(") is unavailable: ").string(getUnavailableReason(role)).string(". It is required by -XX:OutlinedData=").string(CompressedBlobOptions.OutlinedData.getValue()).string(".").newline();
            throw VMError.shouldNotReachHere("Required outlined image data is unavailable");
        }
        return false;
    }

    /** Returns the mapping record of the role, mapping it first if needed; null if unavailable. */
    private static Pointer getOrMapRole(int role, long storedLength, int chunkCount) {
        Pointer slot = MAPPINGS.get().add(role * 8);
        Word value = slot.readWord(0);
        if (value.equal(0)) {
            Word mapped = mapRole(role, storedLength, chunkCount);
            Word previous = slot.compareAndSwapWord(0, Word.zero(), mapped, LocationIdentity.ANY_LOCATION);
            if (previous.equal(0)) {
                value = mapped;
            } else {
                /* Another thread or isolate mapped the role first. */
                releaseRecord(mapped);
                value = previous;
            }
        }
        return value.aboveThan(Word.unsigned(UNAVAILABLE)) ? (Pointer) value : Word.nullPointer();
    }

    private static Word mapRole(int role, long storedLength, int chunkCount) {
        // A virtual thread can change carriers while the provider is mapping the image file.
        WordPointer outputs = UntrackedNullableNativeMemory.malloc(3 * SizeOf.get(WordPointer.class));
        if (outputs.isNull()) {
            setReason(role, REASON_NO_MEMORY);
            return Word.unsigned(UNAVAILABLE);
        }
        try {
            return mapRole(role, storedLength, chunkCount, outputs, outputs.addressOf(1), outputs.addressOf(2));
        } finally {
            UntrackedNullableNativeMemory.free(outputs);
        }
    }

    private static Word mapRole(int role, long storedLength, int chunkCount, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut) {
        Pointer base = OutlinedDataProvider.singleton().map(role, lengthOut, mappingStartOut, mappingLengthOut);
        if (base.isNull()) {
            setReason(role, REASON_NO_FILE);
            return Word.unsigned(UNAVAILABLE);
        }
        UnsignedWord length = lengthOut.read();
        int reason;
        long count;
        long chunks;
        if (usesSidecars()) {
            // Flat payload: all sizes, offsets and digests come from the image heap.
            reason = length.rawValue() == storedLength + SIDECAR_HEADER_SIZE ? validateSidecar(role, base) : REASON_BAD_HEADER;
            base = base.add(SIDECAR_HEADER_SIZE);
            count = 1;
            chunks = chunkCount;
        } else {
            reason = validateHeader(role, base, length);
            count = reason == REASON_NONE ? base.readInt(HEADER_BLOB_COUNT) & 0xFFFFFFFFL : 0;
            chunks = reason == REASON_NONE ? getFirstChunkState(base, (int) count) : 0;
        }
        Pointer record = Word.nullPointer();
        if (reason == REASON_NONE) {
            record = UntrackedNullableNativeMemory.calloc(Word.unsigned(RECORD_STATES + count + chunks + (usesSidecars() ? 1 : 0)));
            if (record.isNull()) {
                reason = REASON_NO_MEMORY;
            }
        }
        if (reason != REASON_NONE) {
            OutlinedDataProvider.singleton().unmap(mappingStartOut.read(), mappingLengthOut.read());
            setReason(role, reason);
            return Word.unsigned(UNAVAILABLE);
        }
        if (usesSidecars()) {
            // The flat sidecar has just one payload. The header and length are already checked.
            record.writeByte(RECORD_STATES, STATE_VERIFIED);
        }
        record.writeWord(RECORD_BASE, base);
        record.writeWord(RECORD_LENGTH, length);
        record.writeWord(RECORD_COUNT, Word.unsigned(count));
        record.writeWord(RECORD_MAPPING_START, mappingStartOut.read());
        record.writeWord(RECORD_MAPPING_LENGTH, mappingLengthOut.read());
        return (Word) record;
    }

    private static void releaseRecord(Word value) {
        if (value.aboveThan(Word.unsigned(UNAVAILABLE))) {
            Pointer record = (Pointer) value;
            OutlinedDataProvider.singleton().unmap(record.readWord(RECORD_MAPPING_START), record.readWord(RECORD_MAPPING_LENGTH));
            UntrackedNullableNativeMemory.free(record);
        }
    }

    private static int validateSidecar(int role, Pointer base) {
        if (base.readLong(HEADER_MAGIC) != MAGIC || base.readInt(HEADER_VERSION) != VERSION || base.readInt(HEADER_ROLE) != role) {
            return REASON_BAD_HEADER;
        }
        Pointer id = IMAGE_ID.get();
        for (int i = 0; i < IMAGE_ID_SIZE; i++) {
            if (base.readByte(HEADER_IMAGE_ID + i) != id.readByte(i)) {
                return REASON_OTHER_IMAGE;
            }
        }
        return REASON_NONE;
    }

    /** Checks the header and that every directory entry lies within the mapped file. */
    private static int validateHeader(int role, Pointer base, UnsignedWord length) {
        if (length.belowThan(HEADER_SIZE) || base.readLong(HEADER_MAGIC) != MAGIC || base.readInt(HEADER_VERSION) != VERSION || base.readInt(HEADER_ROLE) != role ||
                        base.readInt(HEADER_ENTRY_SIZE) != ENTRY_SIZE || (base.readInt(HEADER_FILE_FLAGS) & FILE_CODE) != 0) {
            return REASON_BAD_HEADER;
        }
        /* Tools such as BOLT may pad the section, but must not truncate it. */
        long size = base.readLong(HEADER_TOTAL_LENGTH);
        if (size < HEADER_SIZE || Word.unsigned(size).aboveThan(length)) {
            return REASON_BAD_HEADER;
        }
        Pointer imageId = IMAGE_ID.get();
        for (int i = 0; i < IMAGE_ID_SIZE; i++) {
            if (base.readByte(HEADER_IMAGE_ID + i) != imageId.readByte(i)) {
                return REASON_OTHER_IMAGE;
            }
        }
        long count = base.readInt(HEADER_BLOB_COUNT) & 0xFFFFFFFFL;
        long directory = base.readLong(HEADER_DIRECTORY_OFFSET);
        if (count > INDEX_MASK || directory < HEADER_SIZE || directory > size || count * ENTRY_SIZE > size - directory) {
            return REASON_BAD_HEADER;
        }
        for (int i = 0; i < count; i++) {
            Pointer entry = getEntry(base, i);
            long offset = entry.readLong(ENTRY_OFFSET);
            long entryLength = entry.readLong(ENTRY_LENGTH);
            long chunkHashes = entry.readLong(ENTRY_CHUNK_HASHES);
            long chunkCount = entry.readInt(ENTRY_CHUNK_COUNT) & 0xFFFFFFFFL;
            if (offset < 0 || entryLength < 0 || offset > size || entryLength > size - offset || chunkHashes < 0 || chunkHashes > size || chunkCount * 8 > size - chunkHashes) {
                return REASON_BAD_HEADER;
            }
        }
        return REASON_NONE;
    }
}
