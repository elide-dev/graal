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

import static com.oracle.svm.core.code.CodeInfoFormat.CODE_INFO_INDEX_COMPRESSED_BLOCK_BYTES;
import static com.oracle.svm.core.code.CodeInfoFormat.CODE_INFO_INDEX_COMPRESSED_ENTRIES_PER_BLOCK;
import static com.oracle.svm.core.code.CodeInfoFormat.CODE_INFO_INDEX_COMPRESSED_RESIDUAL_BYTES;
import static com.oracle.svm.core.code.CodeInfoFormat.CODE_INFO_INDEX_RUNTIME_ENTRY_BYTES;
import static com.oracle.svm.core.code.CodeInfoFormat.DELTA_END_OF_TABLE;
import static com.oracle.svm.core.code.CodeInfoFormat.EXTENDED_ENTRY_BASIC_FLAGS_OFFSET;
import static com.oracle.svm.core.code.CodeInfoFormat.EX_NO_HANDLER;
import static com.oracle.svm.core.code.CodeInfoFormat.EX_OFFSET_S1;
import static com.oracle.svm.core.code.CodeInfoFormat.EX_OFFSET_S2;
import static com.oracle.svm.core.code.CodeInfoFormat.EX_OFFSET_S4;
import static com.oracle.svm.core.code.CodeInfoFormat.FI_DEFAULT_INFO_INDEX_S4;
import static com.oracle.svm.core.code.CodeInfoFormat.FI_DEOPT_ENTRY_INDEX_S4;
import static com.oracle.svm.core.code.CodeInfoFormat.FI_INFO_ONLY_INDEX_S4;
import static com.oracle.svm.core.code.CodeInfoFormat.FI_NO_INFO;
import static com.oracle.svm.core.code.CodeInfoFormat.FS_NO_CHANGE;
import static com.oracle.svm.core.code.CodeInfoFormat.FS_SIZE_S1;
import static com.oracle.svm.core.code.CodeInfoFormat.FS_SIZE_S2;
import static com.oracle.svm.core.code.CodeInfoFormat.FS_SIZE_S4;
import static com.oracle.svm.core.code.CodeInfoFormat.RM_EMPTY_MAP;
import static com.oracle.svm.core.code.CodeInfoFormat.RM_INDEX_U2;
import static com.oracle.svm.core.code.CodeInfoFormat.RM_INDEX_U4;
import static com.oracle.svm.core.code.CodeInfoFormat.RM_NO_MAP;
import static com.oracle.svm.core.code.CodeInfoFormat.afterFramePointerSaveAreaOffset;
import static com.oracle.svm.core.code.CodeInfoFormat.extractEX;
import static com.oracle.svm.core.code.CodeInfoFormat.extractFI;
import static com.oracle.svm.core.code.CodeInfoFormat.extractFS;
import static com.oracle.svm.core.code.CodeInfoFormat.extractRM;
import static com.oracle.svm.core.code.CodeInfoFormat.isExtendedEntryMarker;
import static com.oracle.svm.core.code.CodeInfoFormat.isExtendedFIDefault;
import static com.oracle.svm.core.code.CodeInfoFormat.isExtendedFIInfoOnlyS1;
import static com.oracle.svm.core.code.CodeInfoFormat.isExtendedFIInfoOnlyS2;
import static com.oracle.svm.core.code.CodeInfoFormat.isExtendedWithFramePointerSaveAreaOffset;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetEX;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetFI;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetFS;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetFramePointerSaveAreaOffset;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetIP;
import static com.oracle.svm.core.code.CodeInfoFormat.offsetRM;
import static com.oracle.svm.guest.staging.core.jdk.UninterruptibleUtils.CodeUtil.isPowerOf2;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;

import com.oracle.svm.guest.staging.core.c.NonmovableArray;
import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.guest.staging.core.c.NonmovableObjectArray;
import com.oracle.svm.core.code.FrameInfoDecoder.ConstantAccess;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.guest.staging.core.heap.ReferenceMapIndex;
import com.oracle.svm.core.util.NonmovableByteArrayReader;
import com.oracle.svm.guest.staging.core.jdk.UninterruptibleUtils;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.util.Counter;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.options.Option;

/**
 * Decodes metadata from a {@link CodeInfo} after its encoded tables have been installed into the
 * nonmovable arrays exposed by {@link CodeInfoAccess}. Use {@link EncodedCodeInfoVerifier} to verify
 * heap-backed encoded runtime metadata ({@link CodeInfoEncoder.EncodedCodeInfo}) before installation.
 * The entry layouts and field interpretation are defined by {@link CodeInfoFormat}.
 */
public final class CodeInfoDecoder {
    public static class Options {
        @Option(help = "The granularity of the index for looking up code metadata. Should be a power of 2. Larger values make the index smaller, but access slower.")//
        public static final HostedOptionKey<Integer> CodeInfoIndexGranularity = new HostedOptionKey<>(256);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long loadEntryOffset(NonmovableArray<Byte> data, long index, int entriesPerBlock) {
        if (entriesPerBlock == 1) {
            return NonmovableByteArrayReader.getU4(data, index * CODE_INFO_INDEX_RUNTIME_ENTRY_BYTES);
        }

        if (entriesPerBlock != CODE_INFO_INDEX_COMPRESSED_ENTRIES_PER_BLOCK) {
            throw shouldNotReachHereUnexpectedInput(entriesPerBlock);
        }
        long blockIndex = index >>> 3;
        int blockEntryIndex = (int) (index & 0b111);
        long blockOffset = blockIndex * CODE_INFO_INDEX_COMPRESSED_BLOCK_BYTES;
        long base = NonmovableByteArrayReader.getU4(data, blockOffset);
        if (blockEntryIndex == 0) {
            return base;
        }
        long residualOffset = blockOffset + CODE_INFO_INDEX_RUNTIME_ENTRY_BYTES + (long) (blockEntryIndex - 1) * CODE_INFO_INDEX_COMPRESSED_RESIDUAL_BYTES;
        return base + NonmovableByteArrayReader.getU2(data, residualOffset);
    }

    private CodeInfoDecoder() {
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long lookupCodeInfoEntryOffset(CodeInfo info, long relativeIP) {
        long entryIP = lookupEntryIP(relativeIP);
        long entryOffset = loadEntryOffset(info, relativeIP);
        do {
            int entryFlags = loadEntryFlags(info, entryOffset);
            if (entryIP == relativeIP) {
                return entryOffset;
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags);
        } while (entryIP <= relativeIP);

        return INVALID_FRAME_INFO_ENTRY_OFFSET;
    }

    /**
     * Returns true if {@code relativeIP} is exactly the IP of an entry that is a deoptimization
     * entry point (the entries that {@link #lookupDeoptimizationEntrypoint} can return).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static boolean isDeoptEntryPointIP(CodeInfo info, long relativeIP) {
        long entryOffset = lookupCodeInfoEntryOffset(info, relativeIP);
        if (entryOffset < 0) {
            return false;
        }
        return extractFI(loadEntryFlags(info, entryOffset)) == FI_DEOPT_ENTRY_INDEX_S4;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long lookupCodeInfoEntryOffsetOrDefault(CodeInfo info, long relativeIP, FrameInfoState state) {
        int chunksToSearch = 0;
        while (true) {
            long defaultFIEntryOffset = INVALID_FRAME_INFO_ENTRY_OFFSET;
            long defaultFIEntryIP = Long.MAX_VALUE;
            long entryIP = UninterruptibleUtils.Math.max(lookupEntryIP(relativeIP) - chunksToSearch * CodeInfoDecoder.indexGranularity(), 0);
            long entryOffset = loadEntryOffset(info, entryIP);
            do {
                int entryFlags = loadEntryFlags(info, entryOffset);
                int frameInfoFlag = extractFI(entryFlags);
                if (frameInfoFlag == FI_DEFAULT_INFO_INDEX_S4) {
                    defaultFIEntryOffset = entryOffset;
                    defaultFIEntryIP = entryIP;
                }
                if (entryIP == relativeIP) {
                    if (frameInfoFlag == FI_NO_INFO) {
                        /* There is no frame info. Try to find a default one. */
                        break;
                    } else {
                        state.entryIP = entryIP;
                        return entryOffset;
                    }
                }

                entryIP = advanceIP(info, entryOffset, entryIP);
                entryOffset = advanceOffset(entryOffset, entryFlags);
            } while (entryIP <= relativeIP);

            if (defaultFIEntryOffset != INVALID_FRAME_INFO_ENTRY_OFFSET) {
                state.entryIP = defaultFIEntryIP;
                return defaultFIEntryOffset;
            } else {
                /*
                 * We should re-try lookup only in case when nearest chunk to a given IP is a call
                 * instruction i.e. chunk beginning and call have the same IP value. Continue
                 * searching until you find a chunk that is not a call or method start.
                 */
                chunksToSearch++;
                assert entryIP != 0;
            }
        }
    }

    /** Looks up a PC using the deoptimization entry format of the encoded tables. */
    static void lookupCodeInfo(CodeInfo info, long relativeIP, CodeInfoQueryResult codeInfoQueryResult, ConstantAccess constantAccess) {
        lookupCodeInfo(info, relativeIP, codeInfoQueryResult, constantAccess, false);
    }

    static void lookupCodeInfo(CodeInfo info, long relativeIP, CodeInfoQueryResult codeInfoQueryResult, ConstantAccess constantAccess, boolean skipCompactFrames) {
        boolean encodeDeoptReturnValue = DeoptimizationSupport.lazyDeoptimizationEnabled();
        long sizeEncoding = INVALID_SIZE_ENCODING;
        long framePointerSaveAreaOffset = CodeInfoQueryResult.NO_FRAME_POINTER_SAVE_AREA_OFFSET;
        long entryIP = lookupEntryIP(relativeIP);
        long entryOffset = loadEntryOffset(info, relativeIP);
        do {
            int entryFlags = loadEntryFlags(info, entryOffset);
            sizeEncoding = updateSizeEncoding(info, entryOffset, entryFlags, sizeEncoding);
            framePointerSaveAreaOffset = updateFramePointerSaveAreaOffset(info, entryOffset, entryFlags, framePointerSaveAreaOffset);
            if (entryIP == relativeIP) {
                codeInfoQueryResult.encodedFrameSize = sizeEncoding;
                codeInfoQueryResult.exceptionOffset = loadExceptionOffset(info, entryOffset, entryFlags);
                codeInfoQueryResult.referenceMapIndex = loadReferenceMapIndex(info, entryOffset, entryFlags);
                codeInfoQueryResult.framePointerSaveAreaOffset = framePointerSaveAreaOffset;
                codeInfoQueryResult.frameInfo = loadFrameInfo(info, relativeIP, entryOffset, entryFlags, constantAccess, skipCompactFrames);
                return;
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags, encodeDeoptReturnValue);
        } while (entryIP <= relativeIP);

        codeInfoQueryResult.encodedFrameSize = sizeEncoding;
        codeInfoQueryResult.exceptionOffset = CodeInfoQueryResult.NO_EXCEPTION_OFFSET;
        codeInfoQueryResult.referenceMapIndex = ReferenceMapIndex.NO_REFERENCE_MAP;
        codeInfoQueryResult.framePointerSaveAreaOffset = framePointerSaveAreaOffset;
        codeInfoQueryResult.frameInfo = CodeInfoQueryResult.NO_FRAME_INFO;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void lookupCodeInfo(CodeInfo info, long relativeIP, SimpleCodeInfoQueryResult codeInfoQueryResult) {
        long sizeEncoding = INVALID_SIZE_ENCODING;
        long framePointerSaveAreaOffset = CodeInfoQueryResult.NO_FRAME_POINTER_SAVE_AREA_OFFSET;
        long entryIP = lookupEntryIP(relativeIP);
        long entryOffset = loadEntryOffset(info, relativeIP);
        do {
            int entryFlags = loadEntryFlags(info, entryOffset);
            sizeEncoding = updateSizeEncoding(info, entryOffset, entryFlags, sizeEncoding);
            framePointerSaveAreaOffset = updateFramePointerSaveAreaOffset(info, entryOffset, entryFlags, framePointerSaveAreaOffset);
            if (entryIP == relativeIP) {
                codeInfoQueryResult.setEncodedFrameSize(sizeEncoding);
                codeInfoQueryResult.setExceptionOffset(loadExceptionOffset(info, entryOffset, entryFlags));
                codeInfoQueryResult.setReferenceMapIndex(loadReferenceMapIndex(info, entryOffset, entryFlags));
                codeInfoQueryResult.setFramePointerSaveAreaOffset(framePointerSaveAreaOffset);
                return;
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags);
        } while (entryIP <= relativeIP);

        codeInfoQueryResult.setEncodedFrameSize(sizeEncoding);
        codeInfoQueryResult.setExceptionOffset(CodeInfoQueryResult.NO_EXCEPTION_OFFSET);
        codeInfoQueryResult.setReferenceMapIndex(ReferenceMapIndex.NO_REFERENCE_MAP);
        codeInfoQueryResult.setFramePointerSaveAreaOffset(framePointerSaveAreaOffset);
    }

    static long lookupDeoptimizationEntrypoint(CodeInfo info, long method, long encodedBci, CodeInfoQueryResult codeInfo, ConstantAccess constantAccess) {
        boolean encodeDeoptReturnValue = DeoptimizationSupport.lazyDeoptimizationEnabled();
        assert CodeInfoAccess.isAOTImageCode(info);
        long sizeEncoding = INVALID_SIZE_ENCODING;
        long entryIP = lookupEntryIP(method);
        long entryOffset = loadEntryOffset(info, method);
        while (true) {
            int entryFlags = loadEntryFlags(info, entryOffset);
            sizeEncoding = updateSizeEncoding(info, entryOffset, entryFlags, sizeEncoding);
            if (entryIP == method) {
                break;
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags, encodeDeoptReturnValue);
            if (entryIP > method) {
                return -1;
            }
        }

        assert entryIP == method : entryIP;
        assert decodeMethodStart(loadEntryFlags(info, entryOffset), sizeEncoding);

        do {
            int entryFlags = loadEntryFlags(info, entryOffset);
            sizeEncoding = updateSizeEncoding(info, entryOffset, entryFlags, sizeEncoding);

            if (decodeMethodStart(entryFlags, sizeEncoding) && entryIP != method) {
                /* Advanced to the next method, so we do not have a match. */
                return -1;
            }

            if (isDeoptEntryPoint(info, entryOffset, entryFlags, encodedBci)) {
                codeInfo.encodedFrameSize = sizeEncoding;
                codeInfo.exceptionOffset = loadExceptionOffset(info, entryOffset, entryFlags);
                codeInfo.referenceMapIndex = loadReferenceMapIndex(info, entryOffset, entryFlags);
                codeInfo.frameInfo = loadFrameInfo(info, entryIP, entryOffset, entryFlags, constantAccess, false);
                if (CodeInfoFormat.hasDeoptReturnValue(entryFlags, encodeDeoptReturnValue)) {
                    codeInfo.deoptReturnValueIsObject = loadDeoptReturnValueIsObject(info, entryOffset, entryFlags) != 0;
                }
                assert codeInfo.frameInfo.isDeoptEntry() && codeInfo.frameInfo.getCaller() == null : "Deoptimization entry must not have inlined frames";
                return entryIP;
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags, encodeDeoptReturnValue);
        } while (!endOfTable(entryIP));

        return -1;
    }

    /** Reads the reference-map index using the deoptimization entry format of the encoded tables. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static long lookupStackReferenceMapIndex(CodeInfo info, long relativeIP) {
        boolean encodeDeoptReturnValue = DeoptimizationSupport.lazyDeoptimizationEnabled();
        long entryIP = lookupEntryIP(relativeIP);
        long entryOffset = loadEntryOffset(info, relativeIP);
        do {
            int entryFlags = loadEntryFlags(info, entryOffset);
            if (entryIP == relativeIP) {
                return loadReferenceMapIndex(info, entryOffset, entryFlags);
            }

            entryIP = advanceIP(info, entryOffset, entryIP);
            entryOffset = advanceOffset(entryOffset, entryFlags, encodeDeoptReturnValue);
        } while (entryIP <= relativeIP);

        return ReferenceMapIndex.NO_REFERENCE_MAP;
    }

    @Fold
    static long indexGranularity() {
        return Options.CodeInfoIndexGranularity.getValue();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static long lookupEntryIP(long relativeIP) {
        return Long.divideUnsigned(relativeIP, indexGranularity()) * indexGranularity();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long loadEntryOffset(CodeInfo info, long relativeIP) {
        counters().lookupEntryOffsetCount.inc();
        long index = Long.divideUnsigned(relativeIP, indexGranularity());
        NonmovableArray<Byte> codeInfoIndex = CodeInfoAccess.getCodeInfoIndex(info);
        int entriesPerBlock = CodeInfoAccess.getCodeInfoIndexEntriesPerBlock(info);
        return loadEntryOffset(codeInfoIndex, index, entriesPerBlock);
    }

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int loadEntryFlags(CodeInfo info, long curOffset) {
        counters().loadEntryFlagsCount.inc();
        int firstByte = NonmovableByteArrayReader.getU1(CodeInfoAccess.getCodeInfoEncodings(info), curOffset);
        /*
         * Special marker values indicate the start of an extended entry of a specific form. These
         * values must therefore never be used for the basic flags of a regular entry. Extended
         * entries have a separate field for the basic flags.
         */
        if (!isExtendedEntryMarker(firstByte)) {
            return firstByte;
        }
        int basicEntryFlags = NonmovableByteArrayReader.getU1(CodeInfoAccess.getCodeInfoEncodings(info), curOffset + EXTENDED_ENTRY_BASIC_FLAGS_OFFSET);
        int entryFlags = CodeInfoFormat.decodeExtendedEntryFlags(firstByte, basicEntryFlags);
        assert CodeInfoFormat.isRuntimeEntry(entryFlags) || CodeInfoAccess.usesFinalImageCodeInfoEncoding(info) : "Non-final images are expected to use only legacy extended entries";
        return entryFlags;
    }

    private static int loadDeoptReturnValueIsObject(CodeInfo info, long entryOffset, int entryFlags) {
        /*
         * The byte which encodes whether a return value is an object is stored at the end of the
         * codeInfo and is only present for deopt entry points if lazy deoptimization is enabled.
         */
        assert extractFI(entryFlags) == FI_DEOPT_ENTRY_INDEX_S4;
        long rvoOffset = afterFramePointerSaveAreaOffset(entryFlags);
        return NonmovableByteArrayReader.getU1(CodeInfoAccess.getCodeInfoEncodings(info), entryOffset + rvoOffset);
    }

    public static final int INVALID_SIZE_ENCODING = 0;
    private static final int INVALID_FRAME_INFO_ENTRY_OFFSET = -1;

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long updateSizeEncoding(CodeInfo info, long entryOffset, int entryFlags, long sizeEncoding) {
        switch (extractFS(entryFlags)) {
            case FS_NO_CHANGE:
                return sizeEncoding;
            case FS_SIZE_S1:
                return NonmovableByteArrayReader.getS1(CodeInfoAccess.getCodeInfoEncodings(info), offsetFS(entryOffset, entryFlags));
            case FS_SIZE_S2:
                return NonmovableByteArrayReader.getS2(CodeInfoAccess.getCodeInfoEncodings(info), offsetFS(entryOffset, entryFlags));
            case FS_SIZE_S4:
                return NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), offsetFS(entryOffset, entryFlags));
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long loadExceptionOffset(CodeInfo info, long entryOffset, int entryFlags) {
        switch (extractEX(entryFlags)) {
            case EX_NO_HANDLER:
                return CodeInfoQueryResult.NO_EXCEPTION_OFFSET;
            case EX_OFFSET_S1:
                return NonmovableByteArrayReader.getS1(CodeInfoAccess.getCodeInfoEncodings(info), offsetEX(entryOffset, entryFlags));
            case EX_OFFSET_S2:
                return NonmovableByteArrayReader.getS2(CodeInfoAccess.getCodeInfoEncodings(info), offsetEX(entryOffset, entryFlags));
            case EX_OFFSET_S4:
                return NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), offsetEX(entryOffset, entryFlags));
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long loadReferenceMapIndex(CodeInfo info, long entryOffset, int entryFlags) {
        switch (extractRM(entryFlags)) {
            case RM_NO_MAP:
                return ReferenceMapIndex.NO_REFERENCE_MAP;
            case RM_EMPTY_MAP:
                return ReferenceMapIndex.EMPTY_REFERENCE_MAP;
            case RM_INDEX_U2:
                return NonmovableByteArrayReader.getU2(CodeInfoAccess.getCodeInfoEncodings(info), offsetRM(entryOffset, entryFlags));
            case RM_INDEX_U4:
                return NonmovableByteArrayReader.getU4(CodeInfoAccess.getCodeInfoEncodings(info), offsetRM(entryOffset, entryFlags));
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
    }

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long updateFramePointerSaveAreaOffset(CodeInfo info, long entryOffset, int entryFlags, long currentOffset) {
        if (!isExtendedWithFramePointerSaveAreaOffset(entryFlags)) {
            return currentOffset;
        }
        long offset = offsetFramePointerSaveAreaOffset(entryOffset, entryFlags);
        return NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), offset);
    }

    static final int FRAME_SIZE_METHOD_START = 0b001;
    static final int FRAME_SIZE_ENTRY_POINT = 0b010;
    static final int FRAME_SIZE_HAS_CALLEE_SAVED_REGISTERS = 0b100;

    /**
     * The method's frame has a deoptimization slot at {@code sp[0]} that deoptimization marks
     * instead of patching the return address, and its code checks that slot after every call (see
     * {@link Deoptimizer#patchesReturnAddresses()}). Only set when return addresses are not patched.
     * Frame sizes are aligned to 8 bytes only, so this is a high bit (frame sizes are far smaller).
     */
    static final int FRAME_SIZE_HAS_DEOPT_SLOT = 1 << 30;

    public static final int FRAME_SIZE_STATUS_MASK = FRAME_SIZE_METHOD_START | FRAME_SIZE_ENTRY_POINT | FRAME_SIZE_HAS_CALLEE_SAVED_REGISTERS | FRAME_SIZE_HAS_DEOPT_SLOT;

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static boolean decodeHasDeoptSlot(long sizeEncoding) {
        assert sizeEncoding != INVALID_SIZE_ENCODING;
        return !Deoptimizer.patchesReturnAddresses() && (sizeEncoding & FRAME_SIZE_HAS_DEOPT_SLOT) != 0;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean decodeIsEntryPoint(long sizeEncoding) {
        assert sizeEncoding != INVALID_SIZE_ENCODING;
        return (sizeEncoding & FRAME_SIZE_ENTRY_POINT) != 0;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static boolean decodeHasCalleeSavedRegisters(long sizeEncoding) {
        assert sizeEncoding != INVALID_SIZE_ENCODING;
        return (sizeEncoding & FRAME_SIZE_HAS_CALLEE_SAVED_REGISTERS) != 0;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static long decodeTotalFrameSize(long sizeEncoding) {
        assert sizeEncoding != INVALID_SIZE_ENCODING;
        return sizeEncoding & ~FRAME_SIZE_STATUS_MASK;
    }

    private static boolean decodeMethodStart(int entryFlags, long sizeEncoding) {
        assert sizeEncoding != INVALID_SIZE_ENCODING : sizeEncoding;

        switch (extractFS(entryFlags)) {
            case FS_NO_CHANGE:
                /* No change in frame size means we are still in the same method. */
                return false;
            case FS_SIZE_S1:
            case FS_SIZE_S2:
            case FS_SIZE_S4:
                return (sizeEncoding & FRAME_SIZE_METHOD_START) != 0;
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
    }

    private static boolean isDeoptEntryPoint(CodeInfo info, long entryOffset, int entryFlags, long encodedBci) {
        switch (extractFI(entryFlags)) {
            case FI_NO_INFO:
                return false;
            case FI_DEOPT_ENTRY_INDEX_S4:
                int frameInfoIndex = loadEncodedFrameInfoIndex(info, 0, entryOffset, entryFlags);
                CodeInfoAccess.ensureFrameInfoAvailable(info, frameInfoIndex);
                return FrameInfoDecoder.isFrameInfoMatch(frameInfoIndex, CodeInfoAccess.getFrameInfoEncodings(info), encodedBci);
            case FI_INFO_ONLY_INDEX_S4:
                /*
                 * We have frame information, but only for debugging purposes. This is not a
                 * deoptimization entry point.
                 */
            case FI_DEFAULT_INFO_INDEX_S4:
                /*
                 * We have frame information, but without bci and line number. This is not a
                 * deoptimization entry point.
                 */
                return false;
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
    }

    private static FrameInfoQueryResult loadFrameInfo(CodeInfo info, long relativeIP, long entryOffset, int entryFlags, ConstantAccess constantAccess, boolean skipCompactFrames) {
        boolean isDeoptEntry;
        switch (extractFI(entryFlags)) {
            case FI_NO_INFO:
                return CodeInfoQueryResult.NO_FRAME_INFO;
            case FI_DEOPT_ENTRY_INDEX_S4:
                isDeoptEntry = true;
                break;
            case FI_INFO_ONLY_INDEX_S4:
            case FI_DEFAULT_INFO_INDEX_S4:
                isDeoptEntry = false;
                break;
            default:
                throw shouldNotReachHereUnexpectedInput(entryFlags); // ExcludeFromJacocoGeneratedReport
        }
        int frameInfoIndex = loadEncodedFrameInfoIndex(info, relativeIP, entryOffset, entryFlags);
        if (!CodeInfoAccess.prepareFrameInfo(info, frameInfoIndex, true, skipCompactFrames && !isDeoptEntry)) {
            return CodeInfoQueryResult.NO_FRAME_INFO;
        }
        return FrameInfoDecoder.decodeFrameInfo(isDeoptEntry, new ReusableTypeReader(CodeInfoAccess.getFrameInfoEncodings(info), frameInfoIndex), info, constantAccess);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int loadEncodedFrameInfoIndex(CodeInfo info, long relativeIP, long entryOffset, int entryFlags) {
        return switch (extractFI(entryFlags)) {
            case FI_DEOPT_ENTRY_INDEX_S4 ->
                NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), offsetFI(entryOffset, entryFlags));
            case FI_INFO_ONLY_INDEX_S4 -> {
                long fiOffset = offsetFI(entryOffset, entryFlags);
                /* Image code can store FI_INFO_ONLY as a delta to the chunk default frame info. */
                if (isExtendedFIInfoOnlyS1(entryFlags)) {
                    yield loadDefaultFrameInfoIndex(info, relativeIP) + NonmovableByteArrayReader.getS1(CodeInfoAccess.getCodeInfoEncodings(info), fiOffset);
                } else if (isExtendedFIInfoOnlyS2(entryFlags)) {
                    yield loadDefaultFrameInfoIndex(info, relativeIP) + NonmovableByteArrayReader.getS2(CodeInfoAccess.getCodeInfoEncodings(info), fiOffset);
                }
                yield NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), fiOffset);
            }
            case FI_DEFAULT_INFO_INDEX_S4 -> isExtendedFIDefault(entryFlags)
                            ? loadDefaultFrameInfoIndex(info, relativeIP)
                            : NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoEncodings(info), offsetFI(entryOffset, entryFlags));
            default -> throw shouldNotReachHereUnexpectedInput(entryFlags);
        };
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int loadDefaultFrameInfoIndex(CodeInfo info, long relativeIP) {
        assert CodeInfoAccess.usesFinalImageCodeInfoEncoding(info);
        long index = Long.divideUnsigned(relativeIP, indexGranularity());
        return NonmovableByteArrayReader.getS4(CodeInfoAccess.getCodeInfoDefaultFrameInfoIndexes(info), index * Integer.BYTES);
    }

    /**
     * Returns the image code info whose method table holds the method with the given id.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static CodeInfo findMethodTableCodeInfo(int methodId) {
        CodeInfo info;
        CodeInfo next = CodeInfoTable.getFirstImageCodeInfo();
        assert next.isNonNull() && methodId >= CodeInfoAccess.getMethodTableFirstId(next);
        do {
            info = next;
            next = CodeInfoAccess.getNextImageCodeInfo(info);
            assert next.isNull() || CodeInfoAccess.getMethodTableFirstId(next) >= CodeInfoAccess.getMethodTableFirstId(info);
        } while (next.isNonNull() && methodId >= CodeInfoAccess.getMethodTableFirstId(next));
        return info;
    }

    /**
     * The start of the method signature section in a method table with signatures, which is stored
     * in the second-to-last 4 bytes of the table. The sign bit marks packed entries.
     *
     * @see CodeInfoEncoder.Encoders#encodeMethodTable
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getTaggedMethodSignaturesStart(NonmovableArray<Byte> methodTable) {
        assert CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers();
        Pointer p = NonmovableArrays.addressOf(methodTable, NonmovableArrays.lengthOf(methodTable) - 2 * Integer.BYTES);
        return p.readInt(0);
    }

    /**
     * The start of the {@link SymbolPool} of a method table with signatures, which is stored in the
     * last 4 bytes of the table.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int getMethodSymbolPoolStart(NonmovableArray<Byte> methodTable) {
        assert CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers();
        Pointer p = NonmovableArrays.addressOf(methodTable, NonmovableArrays.lengthOf(methodTable) - Integer.BYTES);
        return p.readInt(0);
    }

    /**
     * Returns the layout of the method table entries of {@code info} as bits that are set when a
     * field is stored in 2 instead of 4 bytes: the class index (bit 0), the name index (bit 1) and
     * the signature offset (bit 2).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getMethodEntryLayout(CodeInfo info, int signaturesStart) {
        assert signaturesStart >= 0;
        boolean shortClass = NonmovableArrays.lengthOf(CodeInfoAccess.getClasses(info)) <= 0xffff;
        boolean shortName = NonmovableArrays.lengthOf(CodeInfoAccess.getMemberNames(info)) <= 0xffff;
        boolean shortSignature = CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers() && getMethodSymbolPoolStart(CodeInfoAccess.getMethodTable(info)) - signaturesStart <= 0xffff;
        return (shortClass ? 1 : 0) | (shortName ? 2 : 0) | (shortSignature ? 4 : 0);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int classIndexBytes(int layout) {
        return (layout & 1) != 0 ? Short.BYTES : Integer.BYTES;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int nameIndexBytes(int layout) {
        return (layout & 2) != 0 ? Short.BYTES : Integer.BYTES;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int signatureOffsetBytes(int layout) {
        return (layout & 4) != 0 ? Short.BYTES : Integer.BYTES;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int methodEntryBytes(int layout) {
        int entryBytes = classIndexBytes(layout) + nameIndexBytes(layout);
        if (CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers()) {
            entryBytes += signatureOffsetBytes(layout) + Short.BYTES;
        }
        return entryBytes;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getMethodIndex(CodeInfo info, int methodId) {
        int methodIndex = methodId - CodeInfoAccess.getMethodTableFirstId(info);
        VMError.guarantee(methodIndex >= 0 && methodIndex < CodeInfoAccess.getMethodCount(info));
        return methodIndex;
    }

    /**
     * Returns the address of the signature record of method {@code methodId} in the method table of
     * {@code info}, which must have signatures (see {@link MethodDescriptors}).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static Pointer getMethodSignatureRecord(CodeInfo info, int methodId) {
        assert CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers();
        NonmovableArray<Byte> methodEncodings = CodeInfoAccess.getMethodTable(info);
        int methodIndex = getMethodIndex(info, methodId);
        int start = getTaggedMethodSignaturesStart(methodEncodings);
        int signatureOffset;
        if (start < 0) {
            long entry = NonmovableByteArrayReader.getS8(methodEncodings, methodIndex * Long.BYTES);
            signatureOffset = PackedMethodTable.signatureOffset(entry);
        } else {
            int layout = getMethodEntryLayout(info, start);
            Pointer p = NonmovableArrays.addressOf(methodEncodings, methodIndex * methodEntryBytes(layout));
            signatureOffset = readIndex(p, signatureOffsetBytes(layout) == Short.BYTES, classIndexBytes(layout) + nameIndexBytes(layout));
        }
        return NonmovableArrays.addressOf(methodEncodings, (start & Integer.MAX_VALUE) + signatureOffset);
    }

    /** Returns the {@link SymbolPool} of the method table of {@code info}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static Pointer getMethodSymbolPool(CodeInfo info) {
        NonmovableArray<Byte> methodEncodings = CodeInfoAccess.getMethodTable(info);
        return NonmovableArrays.addressOf(methodEncodings, getMethodSymbolPoolStart(methodEncodings));
    }

    /**
     * Resolves {@link FrameInfoQueryResult#sourceMethodId} through the owning source metadata table
     * and fills the decoded source class, method name, and flags. The method signature is not
     * materialized: see {@link MethodDescriptors}.
     *
     * @see CodeInfoEncoder.Encoders#encodeMethodTable
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void fillSourceFields(FrameInfoQueryResult result) {
        int methodId = result.sourceMethodId;
        CodeInfo info = findMethodTableCodeInfo(methodId);
        int methodIndex = getMethodIndex(info, methodId);
        NonmovableArray<Byte> methodEncodings = CodeInfoAccess.getMethodTable(info);
        int start = CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers() ? getTaggedMethodSignaturesStart(methodEncodings) : 0;
        if (start < 0) {
            long entry = NonmovableByteArrayReader.getS8(methodEncodings, methodIndex * Long.BYTES);
            Class<?> sourceClass = NonmovableArrays.getObject(CodeInfoAccess.getClasses(info), PackedMethodTable.classIndex(entry));
            String sourceMethodName = NonmovableArrays.getObject(CodeInfoAccess.getMemberNames(info), PackedMethodTable.nameIndex(entry));
            int flagsOffset = CodeInfoAccess.getMethodCount(info) * Long.BYTES + PackedMethodTable.flagsIndex(entry) * Short.BYTES;
            int flags = NonmovableByteArrayReader.getU2(methodEncodings, flagsOffset);
            result.setSourceFields(sourceClass, sourceMethodName, FrameSourceInfo.INVALID_METHOD_SIGNATURE, flags);
            return;
        }

        int layout = getMethodEntryLayout(info, start);
        int classOffset = 0;
        int nameOffset = classOffset + classIndexBytes(layout);
        int signatureOffset = nameOffset + nameIndexBytes(layout);
        int flagsOffset = signatureOffset + signatureOffsetBytes(layout);
        int entryBytes = methodEntryBytes(layout);

        Pointer p = NonmovableArrays.addressOf(methodEncodings, methodIndex * entryBytes);
        int classIndex = readIndex(p, (layout & 1) != 0, classOffset);
        Class<?> sourceClass = NonmovableArrays.getObject(CodeInfoAccess.getClasses(info), classIndex);
        int methodNameIndex = readIndex(p, (layout & 2) != 0, nameOffset);
        String sourceMethodName = NonmovableArrays.getObject(CodeInfoAccess.getMemberNames(info), methodNameIndex);

        int sourceSignatureFlags;
        if (CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers()) {
            sourceSignatureFlags = readIndex(p, true, flagsOffset);
        } else {
            int methodFlagsOffset = CodeInfoAccess.getMethodCount(info) * entryBytes;
            sourceSignatureFlags = FrameSourceInfo.INVALID_METHOD_MODIFIERS | getMethodFlags(methodEncodings, methodFlagsOffset, methodIndex);
        }
        result.setSourceFields(sourceClass, sourceMethodName, FrameSourceInfo.INVALID_METHOD_SIGNATURE, sourceSignatureFlags);
    }

    /**
     * Retrieves the extra method flags that are stored in a compact bit array when full flags and
     * modifiers are not stored in the main method table.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getMethodFlags(NonmovableArray<Byte> methodEncodings, int methodFlagsOffset, int methodIndex) {
        assert !CodeInfoFormat.shouldEncodeMethodSignatureAndModifiers();
        int slotsPerByte = Byte.SIZE / FrameSourceInfo.MethodFlags.EXTRA_FLAGS_BITS;
        assert isPowerOf2(slotsPerByte);
        int shiftAmount = UninterruptibleUtils.CodeUtil.log2(slotsPerByte);
        Pointer methodFlags = NonmovableArrays.addressOf(methodEncodings, methodFlagsOffset);
        int byteOffset = methodIndex >>> shiftAmount;
        int bitOffset = (methodIndex & (slotsPerByte - 1)) * FrameSourceInfo.MethodFlags.EXTRA_FLAGS_BITS;
        return ((methodFlags.readByte(byteOffset) >>> bitOffset) << FrameSourceInfo.MethodFlags.EXTRA_FLAGS_POS) & FrameSourceInfo.MethodFlags.EXTRA_FLAGS_MASK;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int readIndex(Pointer p, boolean isShort, int offset) {
        return isShort ? (p.readShort(offset) & 0xffff) : p.readInt(offset);
    }

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long advanceIP(CodeInfo info, long entryOffset, long entryIP) {
        int deltaIP = NonmovableByteArrayReader.getU1(CodeInfoAccess.getCodeInfoEncodings(info), offsetIP(entryOffset));
        if (deltaIP == DELTA_END_OF_TABLE) {
            return Long.MAX_VALUE;
        } else {
            assert deltaIP > 0;
            return entryIP + deltaIP;
        }
    }

    private static boolean endOfTable(long entryIP) {
        return entryIP == Long.MAX_VALUE;
    }

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long advanceOffset(long entryOffset, int entryFlags) {
        return advanceOffset(entryOffset, entryFlags, DeoptimizationSupport.lazyDeoptimizationEnabled());
    }

    @AlwaysInline("Make IP-lookup loop call free")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long advanceOffset(long entryOffset, int entryFlags, boolean encodeDeoptReturnValue) {
        counters().advanceOffset.inc();
        return entryOffset + CodeInfoFormat.lookupEntrySize(entryFlags, encodeDeoptReturnValue);
    }

    @GuestFold
    static CodeInfoDecoderCounters counters() {
        return ImageSingletons.lookup(CodeInfoDecoderCounters.class);
    }

    /**
     * This class can be used to iterate the Java-level stack trace information for a given
     * instruction pointer (IP). A single physical stack frame may correspond to multiple Java-level
     * stack frames. Iteration starts in the deepest inlined method and ends at the compilation
     * root.
     */
    public static class FrameInfoCursor {
        private final ReusableTypeReader frameInfoReader = new ReusableTypeReader();
        private final SingleShotFrameInfoQueryResultAllocator singleShotFrameInfoQueryResultAllocator = new SingleShotFrameInfoQueryResultAllocator();
        private final FrameInfoState state = new FrameInfoState();
        private final FrameInfoDecoder.ValueInfoAllocator valueInfoAllocator;

        private CodeInfo info;
        private FrameInfoQueryResult result;
        private boolean canDecode;

        public FrameInfoCursor() {
            this(DummyValueInfoAllocator.SINGLETON);
        }

        public FrameInfoCursor(FrameInfoDecoder.ValueInfoAllocator valueInfoAllocator) {
            this.valueInfoAllocator = valueInfoAllocator;
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        @SuppressWarnings("hiding")
        public void initialize(CodeInfo info, CodePointer ip, boolean exactIPMatch) {
            initialize(info, CodeInfoAccess.relativeIP(info, ip), exactIPMatch);
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        @SuppressWarnings("hiding")
        void initialize(CodeInfo info, long relativeIP, boolean exactIPMatch) {
            this.info = info;
            result = null;
            frameInfoReader.reset();
            state.reset();
            canDecode = initFrameInfoReader(relativeIP, exactIPMatch);
        }

        /**
         * Tries to advance to the next frame. If the method succeeds, it returns {@code true} and
         * invalidates the data of all {@link FrameInfoQueryResult} objects that were previously
         * returned by {@link FrameInfoCursor#get}.
         */
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public boolean advance() {
            decodeNextEntry();
            return result != null;
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public boolean hasCaller() {
            assert result != null;
            return !state.isDone;
        }

        /**
         * Returns the information for the current frame.
         *
         * Please note there is no caller and (almost) no value information present in the
         * {@link FrameInfoQueryResult} object (i.e., the methods
         * {@link FrameInfoQueryResult#getCaller()} and
         * {@link FrameInfoQueryResult#getVirtualObjects()} will return {@code null},
         * {@link FrameInfoQueryResult#getValueInfos()} might return {@code null} and will not
         * contain decoded constants).
         *
         * Every {@link FrameInfoCursor} object uses only a single {@link FrameInfoQueryResult}
         * object internally. Therefore, the values of that object are overwritten when
         * {@link #advance()} is called to move to the next frame. This is also true for
         * {@link FrameInfoQueryResult.ValueInfo} array and objects from
         * {@link FrameInfoQueryResult#getValueInfos()}.
         */
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult get() {
            return result;
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        private void decodeNextEntry() {
            if (!canDecode) {
                return;
            }

            singleShotFrameInfoQueryResultAllocator.reload();
            result = FrameInfoDecoder.decodeFrameInfo(state.isDeoptEntry, frameInfoReader, info, singleShotFrameInfoQueryResultAllocator, valueInfoAllocator,
                            FrameInfoDecoder.SubstrateConstantAccess, state);
            if (result == null) {
                /* No more entries. */
                canDecode = false;
            }
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        private boolean initFrameInfoReader(long relativeIP, boolean exactIPMatch) {
            state.entryIP = relativeIP;
            long entryOffset = exactIPMatch ? lookupCodeInfoEntryOffset(info, relativeIP) : lookupCodeInfoEntryOffsetOrDefault(info, relativeIP, state);
            if (entryOffset >= 0) {
                int entryFlags = loadEntryFlags(info, entryOffset);
                if (extractFI(entryFlags) == FI_NO_INFO) {
                    entryOffset = INVALID_FRAME_INFO_ENTRY_OFFSET;
                } else {
                    int frameInfoIndex = loadEncodedFrameInfoIndex(info, state.entryIP, entryOffset, entryFlags);
                    CodeInfoAccess.ensureFrameInfoAvailable(info, frameInfoIndex);
                    frameInfoReader.setByteIndex(frameInfoIndex);
                    frameInfoReader.setData(CodeInfoAccess.getFrameInfoEncodings(info));
                    state.isDeoptEntry = extractFI(entryFlags) == FI_DEOPT_ENTRY_INDEX_S4;
                }
            }
            state.entryOffset = entryOffset;
            assert exactIPMatch || entryOffset >= 0;
            return entryOffset >= 0;
        }
    }

    public static class FrameInfoState {
        public static final int NO_SUCCESSOR_INDEX_MARKER = -1;

        long entryOffset;
        long entryIP;
        boolean isDeoptEntry;
        boolean isFirstFrame;
        boolean isDone;
        int firstValue;
        int successorIndex;

        @SuppressWarnings("this-escape")
        public FrameInfoState() {
            reset();
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoState reset() {
            entryOffset = INVALID_FRAME_INFO_ENTRY_OFFSET;
            entryIP = 0;
            isDeoptEntry = false;
            isFirstFrame = true;
            isDone = false;
            firstValue = -1;
            successorIndex = NO_SUCCESSOR_INDEX_MARKER;
            return this;
        }
    }

    private static final class SingleShotFrameInfoQueryResultAllocator implements FrameInfoDecoder.FrameInfoQueryResultAllocator {
        private final FrameInfoQueryResult frameInfoQueryResult = new FrameInfoQueryResult();
        private boolean fired;

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public SingleShotFrameInfoQueryResultAllocator reload() {
            fired = false;
            return this;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult newFrameInfoQueryResult() {
            if (fired) {
                return null;
            }
            fired = true;
            frameInfoQueryResult.init();
            return frameInfoQueryResult;
        }
    }

    /**
     * This limited implementation of {@code FrameInfoDecoder.ValueInfoAllocator} doesn't need to
     * allocate anything at runtime but only supports a limited number of
     * {@link FrameInfoQueryResult.ValueInfo} objects.
     * <p>
     * Those objects are re-used so they should not be held onto cross calls to
     * {@link #newValueInfoArray}.
     * <p>
     * Constants are not {@linkplain #decodeConstant decoded} so
     * {@link FrameInfoQueryResult.ValueInfo#getValue()} will return {@code null}.
     * <p>
     * {@link #newValueInfoArrayArray} always returns null (this is currently only used for virtual
     * objects).
     */
    public static final class SingleShotValueInfoAllocator implements FrameInfoDecoder.ValueInfoAllocator {
        /**
         * The pre-allocated array to be returned by {@code #newValueInfoArray}.
         */
        private final FrameInfoQueryResult.ValueInfo[] valueInfos;
        /**
         * The pre-allocated objects to be returned by {@code #newValueInfo}.
         */
        private final FrameInfoQueryResult.ValueInfo[] preAllocatedValueInfos;
        private int nextPreAllocatedValueInfo;

        public SingleShotValueInfoAllocator(int numValueInfos) {
            valueInfos = new FrameInfoQueryResult.ValueInfo[numValueInfos];
            preAllocatedValueInfos = new FrameInfoQueryResult.ValueInfo[valueInfos.length];
            for (int i = 0; i < preAllocatedValueInfos.length; i++) {
                preAllocatedValueInfos[i] = new FrameInfoQueryResult.ValueInfo();
            }
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        private void reset() {
            for (int i = 0, len = valueInfos.length; i < len; i++) {
                valueInfos[i] = null;
            }
            nextPreAllocatedValueInfo = 0;
            /*
             * The is no need to eagerly clear the elements of preAllocatedValueInfos: they do not
             * hold onto objects since constants are not decoded. They are cleared when returned by
             * newValueInfo.
             */
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo[] newValueInfoArray(int len) {
            if (len > valueInfos.length) {
                return null;
            }
            reset();
            return valueInfos;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo newValueInfo() {
            if (nextPreAllocatedValueInfo < preAllocatedValueInfos.length) {
                FrameInfoQueryResult.ValueInfo valueInfo = preAllocatedValueInfos[nextPreAllocatedValueInfo++];
                valueInfo.clear();
                return valueInfo;
            }
            return null;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo[][] newValueInfoArrayArray(int len) {
            return null;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public void decodeConstant(FrameInfoQueryResult.ValueInfo valueInfo, NonmovableObjectArray<?> frameInfoObjectConstants, ConstantAccess constantAccess) {
        }
    }

    public static final class DummyValueInfoAllocator implements FrameInfoDecoder.ValueInfoAllocator {
        public static final DummyValueInfoAllocator SINGLETON = new DummyValueInfoAllocator();

        @Platforms(Platform.HOSTED_ONLY.class)
        private DummyValueInfoAllocator() {
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo newValueInfo() {
            return null;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo[] newValueInfoArray(int len) {
            return null;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public FrameInfoQueryResult.ValueInfo[][] newValueInfoArrayArray(int len) {
            return null;
        }

        @Override
        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public void decodeConstant(FrameInfoQueryResult.ValueInfo valueInfo, NonmovableObjectArray<?> frameInfoObjectConstants, ConstantAccess constantAccess) {
        }
    }
}

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class, other = PartiallyLayerAware.class)
class CodeInfoDecoderCounters {
    private final Counter.Group counters = new Counter.Group(CodeInfoTable.Options.CodeCacheCounters, "CodeInfoDecoder");
    final Counter lookupEntryOffsetCount = new Counter(counters, "lookupEntryOffset", "");
    final Counter loadEntryFlagsCount = new Counter(counters, "loadEntryFlags", "");
    final Counter advanceOffset = new Counter(counters, "advanceOffset", "");
}
