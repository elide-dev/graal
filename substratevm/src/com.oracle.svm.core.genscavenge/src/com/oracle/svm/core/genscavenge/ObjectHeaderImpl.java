/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.genscavenge;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.heap.ReferenceAccess;
import com.oracle.svm.core.thread.VMOperation;
import com.oracle.svm.guest.staging.core.genscavenge.GenScavengeObjectHeader;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;

/** Operations that require the collector's forwarding, marking and heap verification services. */
public final class ObjectHeaderImpl extends GenScavengeObjectHeader {
    @Platforms(Platform.HOSTED_ONLY.class)
    ObjectHeaderImpl() {
        super(HeapParameters.configuration().hasShift());
    }

    @GuestFold
    public static ObjectHeaderImpl getObjectHeaderImpl() {
        ObjectHeaderImpl oh = HeapImpl.getObjectHeaderImpl();
        assert oh != null;
        return oh;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    void setIdentityHashInField(Object o) {
        assert VMOperation.isGCInProgress();
        VMError.guarantee(isIdentityHashFieldOptional());
        UnsignedWord oldHeader = readHeaderFromObject(o);
        UnsignedWord inFieldState = IDHASH_STATE_IN_FIELD.shiftLeft(IDHASH_STATE_SHIFT);
        UnsignedWord newHeader = oldHeader.and(IDHASH_STATE_BITS.not()).or(inFieldState);
        writeHeaderToObject(o, newHeader);
        assert hasOptionalIdentityHashField(readHeaderFromObject(o));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isProducedHeapChunkZapped(UnsignedWord header) {
        if (getReferenceSize() == Integer.BYTES) {
            return header.equal(HeapParameters.getProducedHeapChunkZapInt());
        } else {
            return header.equal(HeapParameters.getProducedHeapChunkZapWord());
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isConsumedHeapChunkZapped(UnsignedWord header) {
        if (getReferenceSize() == Integer.BYTES) {
            return header.equal(HeapParameters.getConsumedHeapChunkZapInt());
        } else {
            return header.equal(HeapParameters.getConsumedHeapChunkZapWord());
        }
    }

    /**
     * Mark an object, either for {@link CompactingOldGeneration}, or also in copying collections
     * for objects in aligned chunks with pinned objects.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static void setMarked(Object o) {
        UnsignedWord header = getObjectHeaderImpl().readHeaderFromObject(o);
        assert header.and(FORWARDED_OR_MARKED2_BIT).equal(0) : "forwarded or already marked";
        /*
         * The remembered bit is already set if the object was in the old generation before, or
         * unset if it was only just absorbed from the young generation, in which case we set it.
         */
        writeHeaderToObject(o, header.or(MARKED_BITS));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static void unsetMarkedAndKeepRememberedSetBit(Object o) {
        UnsignedWord header = getObjectHeaderImpl().readHeaderFromObject(o);
        assert isMarkedHeader(header);
        writeHeaderToObject(o, header.and(FORWARDED_OR_MARKED2_BIT.not()));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void unsetMarkedAndClearRememberedSetBit(Object o) {
        UnsignedWord header = getObjectHeaderImpl().readHeaderFromObject(o);
        assert isMarkedHeader(header);
        writeHeaderToObject(o, header.and(MARKED_BITS.not()));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isMarked(Object o) {
        return isMarkedHeader(getObjectHeaderImpl().readHeaderFromObject(o));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    static boolean isPointerToForwardedObject(Pointer p) {
        Word header = getObjectHeaderImpl().readHeaderFromPointer(p);
        return isForwardedHeader(header);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Object getForwardedObject(Pointer ptr) {
        return getForwardedObject(ptr, readHeaderFromPointer(ptr));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Object getForwardedObject(Pointer ptr, UnsignedWord header) {
        assert isForwardedHeader(header);
        if (hasShift()) {
            // References compressed with shift have no bits to spare, so the forwarding
            // reference is stored separately, after the object header
            ObjectLayout layout = ObjectLayout.singleton();
            assert layout.isAligned(getHubOffset()) && (2 * getReferenceSize()) <= layout.getAlignment() : "Forwarding reference must fit after hub";
            int forwardRefOffset = getHubOffset() + getReferenceSize();
            return ReferenceAccess.singleton().readObjectAt(ptr.add(forwardRefOffset), true);
        } else {
            return ReferenceAccess.singleton().uncompressReference(clearBits(header));
        }
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public UnsignedWord getForwardedObjectOriginalSizeInlineInGC(Pointer p, UnsignedWord header) {
        assert isForwardedHeader(header);
        if (hasShift()) {
            return header.and(ESSENTIAL_BITS.not());
        }
        assert !isIdentityHashFieldOptional() : "object size can have changed when copying";
        Object forwarded = getForwardedObject(p, header);
        return LayoutEncoding.getSizeFromObjectInlineInGC(forwarded);
    }

    /** In an Object, install a forwarding pointer to a different Object. */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void installForwardingPointer(Object original, Object copy) {
        assert !isPointerToForwardedObject(Word.objectToUntrackedPointer(original));
        UnsignedWord forwardWord = encodeForwardWord(original, copy);
        ObjectAccess.writeLong(original, getHubOffset(), forwardWord.rawValue());
        assert isPointerToForwardedObject(Word.objectToUntrackedPointer(original));
    }

    /**
     * Encodes the word to write to the start of an object to forward to its copy. This may include
     * more than just the header as read or written by methods such as {@link #readHeaderFromObject}
     * or {@link #writeHeaderToObject}.
     */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static UnsignedWord encodeForwardWord(Object original, Object copy) {
        UnsignedWord result;
        UnsignedWord compressedCopy = ReferenceAccess.singleton().getCompressedRepresentation(copy);
        if (hasShift()) {
            /*
             * Compression with a shift uses all bits of a reference, so store the forwarding
             * pointer in the location following the hub pointer.
             *
             * Optional identity hash codes are supported in this mode, so we encode the object's
             * original size before it is copied and forwarded in the header. This size is typically
             * needed for sweeping and compaction.
             */
            UnsignedWord originalSize = LayoutEncoding.getSizeFromObjectInlineInGC(original);
            result = compressedCopy.shiftLeft(32);
            assert result.and(originalSize).equal(0);
            result = result.or(originalSize);
        } else {
            result = compressedCopy;
        }

        assert result.and(ESSENTIAL_BITS).equal(0);
        return result.or(FORWARDED_OR_MARKED2_BIT);
    }

    @Fold
    static boolean hasShift() {
        return ReferenceAccess.singleton().getCompressEncoding().hasShift();
    }
}
