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
package com.oracle.svm.guest.staging.core.genscavenge;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.SharedIntrinsics;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

/**
 * The serial and epsilon collectors share these header operations with allocation, identity hash
 * and barrier snippets. The collector's {@code ObjectHeaderImpl} subclass retains the operations
 * that need GC state and reference compression services unavailable in the guest.
 * <p>
 * The pointer to the hub is either an uncompressed absolute reference or a heap-base-relative
 * reference without a shift. This limits the address space where all hubs must be placed to 32/64
 * bits but due to the object alignment, the 3 least-significant bits can be reserved for the GC.
 *
 * Image heap objects are not marked explicitly, but must be treated differently in some regards. In
 * places where it is necessary to distinguish image heap objects, it is necessary to call
 * {@link Heap#isInImageHeap}.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
public class GenScavengeObjectHeader extends ObjectHeader {
    private static final UnsignedWord UNALIGNED_BIT = Word.unsigned(0b00001);
    private static final UnsignedWord REMSET_OR_MARKED1_BIT = Word.unsigned(0b00010);
    protected static final UnsignedWord FORWARDED_OR_MARKED2_BIT = Word.unsigned(0b00100);
    protected static final UnsignedWord MARKED_BITS = REMSET_OR_MARKED1_BIT.or(FORWARDED_OR_MARKED2_BIT);
    protected static final UnsignedWord ESSENTIAL_BITS = UNALIGNED_BIT.or(MARKED_BITS);

    /**
     * Optional: per-object identity hash code state to avoid a fixed field, initially implicitly
     * initialized to {@link #IDHASH_STATE_UNASSIGNED}.
     */
    protected static final int IDHASH_STATE_SHIFT = 3;
    protected static final UnsignedWord IDHASH_STATE_BITS = Word.unsigned(0b11000);

    @SuppressWarnings("unused") //
    private static final UnsignedWord IDHASH_STATE_UNASSIGNED = Word.unsigned(0b00);
    private static final UnsignedWord IDHASH_STATE_FROM_ADDRESS = Word.unsigned(0b01);
    protected static final UnsignedWord IDHASH_STATE_IN_FIELD = Word.unsigned(0b10);

    /**
     * Only for image heap objects: no identity hash code field, the identity hash code is derived
     * from the object's immutable value (see {@link #hasIdentityHashFromValue}). The state is set
     * by the image builder and never changes at run time: image heap objects are not moved, so no
     * field is ever added.
     */
    private static final UnsignedWord IDHASH_STATE_FROM_VALUE = Word.unsigned(0b11);

    private final int numAlignmentBits;
    private final int referenceSize;
    private final boolean optionalIdentityHash;
    private final int numReservedHubBits;
    private final int numReservedExtraHubBits;

    private final int reservedHubBitsMask;

    @Platforms(Platform.HOSTED_ONLY.class)
    public GenScavengeObjectHeader(boolean hasShift) {
        // The image writer and the guest decoder must use the same header. A generator
        // hosted by another collector may have a different identity hash policy.
        ObjectLayout layout = ObjectLayout.singleton();
        referenceSize = layout.getReferenceSize();
        optionalIdentityHash = layout.isIdentityHashFieldOptional();
        numAlignmentBits = Integer.SIZE - 1 - Integer.numberOfLeadingZeros(layout.getAlignment());
        int numMinReservedHubBits = 3;
        VMError.guarantee(numMinReservedHubBits <= numAlignmentBits, "Minimum set of reserved bits must be provided by object alignment");
        if (optionalIdentityHash) {
            numReservedHubBits = numMinReservedHubBits + 2;
            VMError.guarantee(numReservedHubBits <= numAlignmentBits || hasShift,
                            "With no shift, forwarding references are stored directly in the header (with 64-bit, must be) and we cannot use non-alignment header bits");
        } else {
            numReservedHubBits = numMinReservedHubBits;
        }
        numReservedExtraHubBits = numReservedHubBits - numAlignmentBits;
        reservedHubBitsMask = (1 << numReservedHubBits) - 1;
    }

    @Override
    public int getReservedHubBitsMask() {
        return reservedHubBitsMask;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public Pointer extractPotentialDynamicHubFromHeader(Word header) {
        UnsignedWord hubBits = header.unsignedShiftRight(numReservedHubBits);
        UnsignedWord baseRelativeBits = hubBits.shiftLeft(numAlignmentBits);
        return KnownIntrinsics.heapBase().add(baseRelativeBits);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public Word encodeAsUnmanagedObjectHeader(DynamicHub hub) {
        // Headers in unmanaged memory don't need any GC-specific bits set
        return encodeAsObjectHeader(hub, false, false);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @AlwaysInline(INLINE_INITIALIZE_HEADER_INIT_REASON)
    @Override
    protected void initializeObjectHeader(Pointer objectPointer, Word encodedHub, boolean isArrayLike, MemWriter writer) {
        ObjectLayout ol = ObjectLayout.singleton();
        boolean isIdentityHashFieldInObjectHeader = ol.isIdentityHashFieldInObjectHeader() || ol.isIdentityHashFieldAtTypeSpecificOffset() && isArrayLike;
        if (getReferenceSize() == Integer.BYTES) {
            dynamicAssert(encodedHub.and(Word.unsigned(0xFFFFFFFF00000000L)).isNull(), "hub can only use 32 bits");
            if (isIdentityHashFieldInObjectHeader) {
                /* Use a single 64-bit write to initialize the hub and the identity hashcode. */
                dynamicAssert(ol.getObjectHeaderIdentityHashOffset() == getHubOffset() + 4, "assumed layout to optimize initializing write");
                writer.writeLong(objectPointer, getHubOffset(), encodedHub.rawValue());
            } else {
                writer.writeInt(objectPointer, getHubOffset(), (int) encodedHub.rawValue());
            }
        } else {
            writer.writeWord(objectPointer, getHubOffset(), encodedHub);
            if (isIdentityHashFieldInObjectHeader) {
                writer.writeInt(objectPointer, ol.getObjectHeaderIdentityHashOffset(), 0);
            }
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public Word readHeaderFromPointer(Pointer objectPointer) {
        if (getReferenceSize() == Integer.BYTES) {
            return Word.unsigned(objectPointer.readInt(getHubOffset()));
        }
        return objectPointer.readWord(getHubOffset());
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public Word readHeaderFromObject(Object o) {
        if (getReferenceSize() == Integer.BYTES) {
            return Word.unsigned(ObjectAccess.readInt(o, getHubOffset()));
        }
        return ObjectAccess.readWord(o, getHubOffset());
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public boolean hasOptionalIdentityHashField(Word header) {
        if (SharedIntrinsics.inIntrinsic()) {
            SharedIntrinsics.staticAssert(isIdentityHashFieldOptional(), "use only when hashcode fields are optional");
        } else {
            VMError.guarantee(isIdentityHashFieldOptional(), "use only when hashcode fields are optional");
        }

        UnsignedWord inFieldState = IDHASH_STATE_IN_FIELD.shiftLeft(IDHASH_STATE_SHIFT);
        return header.and(IDHASH_STATE_BITS).equal(inFieldState);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public boolean hasIdentityHashFromValue(Word header) {
        if (!isIdentityHashFieldOptional()) {
            return false;
        }
        UnsignedWord fromValueState = IDHASH_STATE_FROM_VALUE.shiftLeft(IDHASH_STATE_SHIFT);
        return header.and(IDHASH_STATE_BITS).equal(fromValueState);
    }

    @Override
    @Platforms(Platform.HOSTED_ONLY.class)
    public boolean supportsIdentityHashFromValue() {
        return isIdentityHashFieldOptional();
    }

    /**
     * Set bits in an object's header to indicate that it has been assigned an identity hash code
     * that is based on its current address of the time of the call.
     *
     * This (currently) does not need to use atomic instructions because two threads can only modify
     * the header in the same way independent of each other. If this changes in the future by the
     * introduction of other header bits or by changes to the identity hash code states and their
     * transitions, this needs to be reconsidered.
     *
     * Still, this method and the caller that computes the identity hash code need to be
     * uninterruptible (atomic with regard to GC) so that no GC can occur and unexpectedly move the
     * object (changing its potential identity hash code), modify its object header, or introduce an
     * identity hash code field.
     */
    @Uninterruptible(reason = "Prevent a GC interfering with the object's identity hash state.", callerMustBe = true)
    @Override
    public void setIdentityHashFromAddress(Pointer ptr, Word currentHeader) {
        assert isIdentityHashFieldOptional() : "use only when hashcode fields are optional";
        assert !hasIdentityHashFromAddress(currentHeader) : "must not already have a hashcode";

        UnsignedWord fromAddressState = IDHASH_STATE_FROM_ADDRESS.shiftLeft(IDHASH_STATE_SHIFT);
        UnsignedWord newHeader = currentHeader.and(IDHASH_STATE_BITS.not()).or(fromAddressState);
        writeHeaderToObject(ptr.toObjectNonNull(), newHeader);

        assert hasIdentityHashFromAddress(readHeaderFromPointer(ptr));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Override
    public boolean hasIdentityHashFromAddress(Word header) {
        return hasIdentityHashFromAddressInline(header);
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean hasIdentityHashFromAddressInline(Word header) {
        if (SharedIntrinsics.inIntrinsic()) {
            SharedIntrinsics.staticAssert(isIdentityHashFieldOptional(), "use only when hashcode fields are optional");
        } else {
            assert isIdentityHashFieldOptional();
        }

        UnsignedWord fromAddressState = IDHASH_STATE_FROM_ADDRESS.shiftLeft(IDHASH_STATE_SHIFT);
        return header.and(IDHASH_STATE_BITS).equal(fromAddressState);
    }

    @AlwaysInline(value = "Helper method that needs to be optimized away.")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static void dynamicAssert(boolean condition, String msg) {
        if (SharedIntrinsics.inIntrinsic()) {
            SharedIntrinsics.dynamicAssert(condition, msg);
        } else {
            assert condition : msg;
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    protected static void writeHeaderToObject(Object o, WordBase header) {
        if (getReferenceSize() == Integer.BYTES) {
            ObjectAccess.writeInt(o, getHubOffset(), (int) header.rawValue());
        } else {
            ObjectAccess.writeWord(o, getHubOffset(), header);
        }
    }

    @Override
    public Word encodeAsTLABObjectHeader(DynamicHub hub) {
        return encodeAsObjectHeader(hub, false, false);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Word encodeAsObjectHeader(DynamicHub hub, boolean rememberedSet, boolean unaligned) {
        /*
         * All DynamicHub instances are in the native image heap and therefore do not move, so we
         * can convert the hub to a Pointer without any precautions.
         */
        Word result = Word.objectToUntrackedWord(hub).subtract(KnownIntrinsics.heapBase()).shiftLeft(numReservedExtraHubBits);
        if (rememberedSet) {
            result = result.or(REMSET_OR_MARKED1_BIT);
        }
        if (unaligned) {
            result = result.or(UNALIGNED_BIT);
        }
        return result;
    }

    @Override
    public long encodeAsTLABObjectHeader(long hubOffsetFromHeapBase) {
        return hubOffsetFromHeapBase << numReservedExtraHubBits;
    }

    @Override
    public int constantHeaderSize() {
        return referenceSize;
    }

    /** Clear the object header bits from a header. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    protected UnsignedWord clearBits(UnsignedWord header) {
        UnsignedWord mask = Word.unsigned(reservedHubBitsMask);
        return header.and(mask.not());
    }

    /** The image heap writer only needs these partition properties to encode a header (GR-78110). */
    public interface ChunkedPartition {
        boolean needsRememberedSet();

        boolean usesUnalignedChunks();
    }

    @Override
    public long encodeHubPointerForImageHeap(Object obj, long hubOffsetFromHeapBase) {
        long header = hubOffsetFromHeapBase << numReservedExtraHubBits;
        assert (header & reservedHubBitsMask) == 0 : "Object header bits must be zero initially";
        ChunkedPartition partition = (ChunkedPartition) ((PartitionedObject) obj).getPartition();
        if (partition.needsRememberedSet()) {
            header |= REMSET_OR_MARKED1_BIT.rawValue();
        }
        if (partition.usesUnalignedChunks()) {
            header |= UNALIGNED_BIT.rawValue();
        }
        if (optionalIdentityHash) {
            UnsignedWord state = ((PartitionedObject) obj).isIdentityHashCodeFromValue() ? IDHASH_STATE_FROM_VALUE : IDHASH_STATE_IN_FIELD;
            header |= (state.rawValue() << IDHASH_STATE_SHIFT);
        }
        return header;
    }

    @Override
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void verifyDynamicHubOffset(long offsetFromHeapBase) {
        long referenceSizeMask = referenceSize == Integer.BYTES ? 0xFFFF_FFFFL : -1L;
        long encoded = (offsetFromHeapBase << numReservedExtraHubBits) & referenceSizeMask;
        boolean shiftLosesInformation = (encoded >>> numReservedExtraHubBits != offsetFromHeapBase);
        if (shiftLosesInformation) {
            throw VMError.shouldNotReachHere("Hub is too far from heap base for encoding in object header");
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isAlignedObject(Object o) {
        return !isUnalignedObject(o);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isAlignedHeader(UnsignedWord header) {
        return !isUnalignedHeader(header);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isUnalignedObject(Object obj) {
        UnsignedWord header = ObjectHeader.singleton().readHeaderFromObject(obj);
        return isUnalignedHeader(header);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isUnalignedHeader(UnsignedWord header) {
        return header.and(UNALIGNED_BIT).notEqual(0);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static void setRememberedSetBit(Object o) {
        UnsignedWord oldHeader = ObjectHeader.singleton().readHeaderFromObject(o);
        assert oldHeader.and(FORWARDED_OR_MARKED2_BIT).equal(0);
        UnsignedWord newHeader = oldHeader.or(REMSET_OR_MARKED1_BIT);
        writeHeaderToObject(o, newHeader);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean hasRememberedSet(UnsignedWord header) {
        if (!SharedIntrinsics.inIntrinsic()) { // too expensive and not necessary in write barriers
            assert !isMarkedHeader(header) : "cannot use on marked header";
        }
        return header.and(REMSET_OR_MARKED1_BIT).notEqual(0);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isMarkedHeader(UnsignedWord header) {
        return header.and(MARKED_BITS).equal(MARKED_BITS);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static boolean isForwardedHeader(UnsignedWord header) {
        return header.and(MARKED_BITS).equal(FORWARDED_OR_MARKED2_BIT);
    }

    @GuestFold
    public static boolean isIdentityHashFieldOptional() {
        return ObjectLayout.singleton().isIdentityHashFieldOptional();
    }
}
