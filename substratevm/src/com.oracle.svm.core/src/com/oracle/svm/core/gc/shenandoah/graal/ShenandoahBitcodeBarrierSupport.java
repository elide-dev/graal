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
package com.oracle.svm.core.gc.shenandoah.graal;

import static com.oracle.svm.core.gc.shenandoah.ShenandoahConstants.GC_STATE_HAS_FORWARDED;
import static com.oracle.svm.core.gc.shenandoah.ShenandoahConstants.GC_STATE_MARKING;
import static com.oracle.svm.core.gc.shenandoah.ShenandoahConstants.GC_STATE_WEAK_ROOTS;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.HAS_SIDE_EFFECT;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;
import com.oracle.svm.core.gc.shenandoah.ShenandoahHeap;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.config.ObjectLayout;

/**
 * Barrier entries for a backend without architecture-specific Shenandoah LIR operations. A raw
 * address is valid only for the duration of an uninterruptible call. The GC state belongs to the
 * current mutator, which may still be absent during isolate creation.
 */
public final class ShenandoahBitcodeBarrierSupport {
    /** The compiler owns these descriptors. Initializing a barrier target needs no compiler state. */
    public static final class ForeignCalls {
        public static final SubstrateForeignCallDescriptor STRONG = descriptor("strong");
        public static final SubstrateForeignCallDescriptor WEAK = descriptor("weak");
        public static final SubstrateForeignCallDescriptor PHANTOM = descriptor("phantom");
        public static final SubstrateForeignCallDescriptor HEAL = descriptor("heal");
        public static final SubstrateForeignCallDescriptor PRE_VALUE = descriptor("preValue");
        public static final SubstrateForeignCallDescriptor PRE_NARROW = descriptor("preNarrow");
        public static final SubstrateForeignCallDescriptor PRE_WIDE = descriptor("preWide");
        public static final SubstrateForeignCallDescriptor CARD = descriptor("card");

        public static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS = {STRONG, WEAK, PHANTOM, HEAL, PRE_VALUE, PRE_NARROW, PRE_WIDE, CARD};

        private static SubstrateForeignCallDescriptor descriptor(String name) {
            return SnippetRuntime.findForeignCall(ShenandoahBitcodeBarrierSupport.class, name, HAS_SIDE_EFFECT);
        }

        private ForeignCalls() {
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean active(int mask) {
        return CurrentIsolate.getCurrentThread().isNonNull() && (ShenandoahHeap.barrierAndAllocationDataTL.getAddress().readByte(ShenandoahConstants.gcStateOffsetRel()) & mask) != 0;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean present(Word value) {
        return value.isNonNull() && value.rawValue() != CurrentIsolate.getIsolate().rawValue();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Object strong(Object obj, Word address) {
        Word value = Word.objectToUntrackedWord(obj);
        if (present(value) && active(GC_STATE_HAS_FORWARDED)) {
            Pointer map = ShenandoahHeap.barrierAndAllocationDataTL.getAddress().readWord(ShenandoahConstants.csetMapOffsetRel());
            if (map.readByte(value.unsignedShiftRight(ShenandoahConstants.logOfHeapRegionGrainBytes())) != 0) {
                return ShenandoahBarrierSupport.loadReferenceBarrier(obj, address);
            }
        }
        return obj;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Object weak(Object obj, Word address) {
        if (present(Word.objectToUntrackedWord(obj)) && active(GC_STATE_HAS_FORWARDED | GC_STATE_WEAK_ROOTS)) {
            return ShenandoahBarrierSupport.loadReferenceBarrierWeak(obj, address);
        }
        return obj;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Object phantom(Object obj, Word address) {
        if (present(Word.objectToUntrackedWord(obj)) && active(GC_STATE_HAS_FORWARDED | GC_STATE_WEAK_ROOTS)) {
            return ShenandoahBarrierSupport.loadReferenceBarrierPhantom(obj, address);
        }
        return obj;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void heal(Word address) {
        if (active(GC_STATE_HAS_FORWARDED)) {
            ShenandoahBarrierSupport.loadReferenceBarrierHeal(address);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void preValue(Word value) {
        if (active(GC_STATE_MARKING) && present(value)) {
            ShenandoahBarrierSupport.preWriteBarrierWide(value);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void preWide(Word address) {
        if (active(GC_STATE_MARKING)) {
            Word previous = address.readWord(0);
            if (present(previous)) {
                ShenandoahBarrierSupport.preWriteBarrierWide(previous);
            }
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void preNarrow(Word address) {
        if (active(GC_STATE_MARKING)) {
            // Some isolate configurations store an eight-byte offset from the heap base.
            Word previous = ObjectLayout.singleton().getReferenceSize() == Integer.BYTES ? Word.unsigned(address.readInt(0)) : address.readWord(0);
            if (previous.isNonNull()) {
                ShenandoahBarrierSupport.preWriteBarrierNarrow(previous);
            }
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void card(Word address) {
        if (CurrentIsolate.getCurrentThread().isNonNull()) {
            Pointer base = ShenandoahHeap.barrierAndAllocationDataTL.getAddress().readWord(ShenandoahConstants.cardTableOffsetRel());
            if (base.isNonNull()) {
                Pointer card = base.add(address.unsignedShiftRight(ShenandoahConstants.cardTableShift()));
                if (card.readByte(0) != ShenandoahConstants.dirtyCardValue()) {
                    card.writeByte(0, ShenandoahConstants.dirtyCardValue());
                }
            }
        }
    }
}
