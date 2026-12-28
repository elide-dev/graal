/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.stack;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoDecoder;
import com.oracle.svm.core.code.CodeInfoQueryResult;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.guest.staging.core.code.UntetheredCodeInfo;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.guest.staging.core.heap.ReferenceMapIndex;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.shared.Uninterruptible;

import jdk.internal.misc.Unsafe;

public class JavaFrames {
    private static final Unsafe UNSAFE = Unsafe.getUnsafe();

    /*
     * Capturing both the guest and host stack traces of a Truffle exception visits many of the
     * same return addresses twice. Only cache immutable frame size encodings from the first
     * image code region, where relative IPs are unique for the lifetime of the isolate.
     */
    private static final long[] IMAGE_FRAME_SIZES = new long[512];

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isUnknownFrame(JavaFrame frame) {
        return frame.getIPCodeInfo().isNull() && Deoptimizer.checkEagerDeoptimized(frame) == null;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isEntryPoint(JavaFrame frame) {
        return CodeInfoQueryResult.isEntryPoint(frame.getEncodedFrameSize());
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isInterpreterLeaveStub(JavaFrame frame) {
        if (!InterpreterSupport.isEnabled()) {
            return false;
        }
        return InterpreterSupport.isInInterpreterLeaveStub(frame.getIP());
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isInterpreterNativeDowncallStub(JavaFrame frame) {
        if (!InterpreterSupport.isEnabled()) {
            return false;
        }
        return InterpreterSupport.isInInterpreterNativeDowncallStub(frame.getIP());
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isAnyInterpreterLeaveStub(JavaFrame frame) {
        return isInterpreterLeaveStub(frame) || isInterpreterNativeDowncallStub(frame);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static UnsignedWord getTotalFrameSize(JavaFrame frame) {
        long size = CodeInfoQueryResult.getTotalFrameSize(frame.getEncodedFrameSize());
        assert size > 0;
        return Word.unsigned(size);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getCallerSP(JavaFrame frame) {
        assert frame.getSP().isNonNull();
        return frame.getSP().add(getTotalFrameSize(frame));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void clearData(JavaFrame frame) {
        frame.setSP(Word.nullPointer());
        frame.setIP(Word.nullPointer());
        frame.setIPCodeInfo(Word.nullPointer());
        frame.setIsPendingLazyDeopt(false);

        frame.setEncodedFrameSize(CodeInfoDecoder.INVALID_SIZE_ENCODING);
        frame.setExceptionOffset(CodeInfoQueryResult.NO_EXCEPTION_OFFSET);
        frame.setReferenceMapIndex(ReferenceMapIndex.NO_REFERENCE_MAP);
        frame.setFramePointerSaveAreaOffset(CodeInfoQueryResult.NO_FRAME_POINTER_SAVE_AREA_OFFSET);
    }

    @Uninterruptible(reason = "Prevent deoptimization and GC.", callerMustBe = true)
    public static void setData(JavaFrame frame, Pointer sp, CodePointer ip) {
        setData(frame, sp, ip, false);
    }

    @Uninterruptible(reason = "Prevent deoptimization and GC.", callerMustBe = true)
    static void setData(JavaFrame frame, Pointer sp, CodePointer ip, boolean useFrameSizeCache) {
        frame.setSP(sp);
        frame.setIP(ip);
        frame.setIsPendingLazyDeopt(false);

        DeoptimizedFrame deoptimizedFrame = Deoptimizer.checkEagerDeoptimized(frame);
        if (deoptimizedFrame != null) {
            setEagerlyDeoptimizedData(frame, deoptimizedFrame);
        } else {
            CodePointer returnAddress = ip;
            if (Deoptimizer.checkLazyDeoptimized(ip)) {
                /*
                 * For lazily deoptimized frames, the return address is stored in a reserved slot.
                 * See Deoptimizer.java for details.
                 */
                frame.setIsPendingLazyDeopt(true);
                returnAddress = sp.readWord(0);
                assert returnAddress.isNonNull();
                frame.setIP(returnAddress);
            }

            UntetheredCodeInfo untetheredCodeInfo = CodeInfoTable.lookupCodeInfo(returnAddress);
            frame.setIPCodeInfo(untetheredCodeInfo);

            if (untetheredCodeInfo.isNull()) {
                /* Encountered an unknown frame. */
                frame.setEncodedFrameSize(CodeInfoDecoder.INVALID_SIZE_ENCODING);
                frame.setExceptionOffset(CodeInfoQueryResult.NO_EXCEPTION_OFFSET);
                frame.setReferenceMapIndex(ReferenceMapIndex.NO_REFERENCE_MAP);
                frame.setFramePointerSaveAreaOffset(CodeInfoQueryResult.NO_FRAME_POINTER_SAVE_AREA_OFFSET);
            } else {
                /* Encountered a normal Java frame. */
                if (useFrameSizeCache && untetheredCodeInfo.equal(CodeInfoTable.getFirstImageCodeInfo())) {
                    setImageFrameSize(frame, CodeInfoTable.getFirstImageCodeInfo(), returnAddress);
                } else {
                    Object tether = CodeInfoAccess.acquireTether(untetheredCodeInfo);
                    try {
                        CodeInfo info = CodeInfoAccess.convert(untetheredCodeInfo, tether);
                        CodeInfoAccess.lookupCodeInfo(info, returnAddress, frame);
                    } finally {
                        CodeInfoAccess.releaseTether(untetheredCodeInfo, tether);
                    }
                }
                if (!Deoptimizer.patchesReturnAddresses() && !frame.getIsPendingLazyDeopt()) {
                    setDeoptSlotMarkerData(frame, sp, ip);
                }
            }
        }
    }

    @Uninterruptible(reason = "Prevent deoptimization and GC.", callerMustBe = true)
    private static void setImageFrameSize(JavaFrame frame, CodeInfo info, CodePointer ip) {
        long relativeIP = CodeInfoAccess.relativeIP(info, ip);
        int index = (int) (relativeIP ^ (relativeIP >>> 12)) & (IMAGE_FRAME_SIZES.length - 1);
        long offset = UNSAFE.arrayBaseOffset(long[].class) + index * Long.BYTES;
        /*
         * Publish the tag and size atomically so concurrent walks and hash collisions can only
         * cause misses. Zero denotes an empty slot. Compare the entire relative IP even if it
         * exceeds the 32-bit tag.
         */
        long entry = UNSAFE.getLongOpaque(IMAGE_FRAME_SIZES, offset);
        if (entry != 0 && (entry >>> 32) == relativeIP) {
            /*
             * The other query fields (exception offset, reference map and frame pointer save
             * area) are stale on a hit. Only the private frame of a visitor walk may use this.
             */
            frame.setEncodedFrameSize((int) entry);
            return;
        }

        CodeInfoAccess.lookupCodeInfo(info, ip, frame);
        long size = frame.getEncodedFrameSize();
        if ((relativeIP >>> 32) == 0 && size == (int) size) {
            UNSAFE.putLongOpaque(IMAGE_FRAME_SIZES, offset, (relativeIP << 32) | (size & 0xffff_ffffL));
        }
    }

    /**
     * Without return address patching, the deoptimization slot is the only marker of a deoptimized
     * frame (see {@link Deoptimizer#patchesReturnAddresses()}). Make the frame look exactly like a
     * frame whose return address was patched, so that stack walks need no other changes: an eagerly
     * deoptimized frame gets the eager deoptimization stub as its IP, and a frame that is pending
     * lazy deoptimization keeps its IP.
     */
    @Uninterruptible(reason = "Prevent deoptimization and GC.", callerMustBe = true)
    private static void setDeoptSlotMarkerData(JavaFrame frame, Pointer sp, CodePointer ip) {
        CodePointer virtualIP = Deoptimizer.virtualReturnAddress(sp, ip, frame.getEncodedFrameSize());
        if (virtualIP == ip) {
            return;
        }
        frame.setIP(virtualIP);
        DeoptimizedFrame deoptimizedFrame = Deoptimizer.checkEagerDeoptimized(frame);
        if (deoptimizedFrame != null) {
            setEagerlyDeoptimizedData(frame, deoptimizedFrame);
        } else {
            assert Deoptimizer.checkLazyDeoptimized(virtualIP);
            frame.setIP(ip);
            frame.setIsPendingLazyDeopt(true);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void setEagerlyDeoptimizedData(JavaFrame frame, DeoptimizedFrame deoptimizedFrame) {
        frame.setIPCodeInfo(Word.nullPointer());
        frame.setEncodedFrameSize(deoptimizedFrame.getSourceEncodedFrameSize());
        frame.setExceptionOffset(CodeInfoQueryResult.NO_EXCEPTION_OFFSET);
        frame.setReferenceMapIndex(ReferenceMapIndex.NO_REFERENCE_MAP);
        frame.setFramePointerSaveAreaOffset(CodeInfoQueryResult.NO_FRAME_POINTER_SAVE_AREA_OFFSET);
    }
}
