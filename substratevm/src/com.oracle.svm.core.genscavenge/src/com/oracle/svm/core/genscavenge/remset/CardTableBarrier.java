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
package com.oracle.svm.core.genscavenge.remset;

import static com.oracle.svm.core.genscavenge.remset.CardTable.BYTES_COVERED_BY_ENTRY;
import static com.oracle.svm.core.genscavenge.remset.CardTable.CLEAN_ENTRY;
import static com.oracle.svm.core.genscavenge.remset.CardTable.DIRTY_ENTRY;
import static com.oracle.svm.core.genscavenge.remset.CardTable.OLD_ONLY_ENTRY;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.genscavenge.AlignedHeapChunk;
import com.oracle.svm.core.genscavenge.HeapParameters;
import com.oracle.svm.core.genscavenge.graal.BarrierSnippets;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.UnsignedUtils;

import jdk.graal.compiler.api.directives.GraalDirectives;
import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.nodes.extended.BranchProbabilityNode;
import jdk.graal.compiler.replacements.ReplacementsUtil;
import jdk.graal.compiler.replacements.nodes.AssertionNode;

/**
 * Card marking shared by the collector and the inline write barriers. The builder folds the
 * collector's chunk layout and location identity so parsing a barrier in the guest does not need
 * the remembered set singleton or any of the collector's scanning state.
 */
public final class CardTableBarrier {
    private CardTableBarrier() {
    }

    /** Aligned chunks use the card containing the start of the object, even for array writes. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void dirtyCardForAlignedObject(Object object, boolean verifyOnly) {
        Pointer objectPointer = Word.objectToUntrackedPointer(object);
        Pointer chunk = (Pointer) UnsignedUtils.roundDown(objectPointer, Word.unsigned(alignedChunkAlignment()));
        Pointer objectsStart = chunk.add(Word.unsigned(alignedObjectsStartOffset()));
        Pointer table = chunk.add(Word.unsigned(alignedCardTableOffset()));
        dirtyCard(table, memoryOffsetToIndex(objectPointer.subtract(objectsStart)), verifyOnly);
    }

    /** Unaligned arrays use the card containing the written reference. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void dirtyCardForUnalignedObject(Object object, Pointer address, boolean verifyOnly) {
        Pointer objectPointer = Word.objectToUntrackedPointer(object);
        Pointer table = unalignedCardTable(objectPointer);
        dirtyCard(table, memoryOffsetToIndex(address.subtract(objectPointer)), verifyOnly);
    }

    /** Dirty all cards containing the inclusive range of array elements. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void dirtyCardRangeForUnalignedObject(Object object, Pointer startAddress, Pointer endAddress) {
        Pointer objectPointer = Word.objectToUntrackedPointer(object);
        Pointer table = unalignedCardTable(objectPointer);
        UnsignedWord index = memoryOffsetToIndex(startAddress.subtract(objectPointer));
        UnsignedWord endIndex = memoryOffsetToIndex(endAddress.subtract(objectPointer));
        do {
            setDirty(table, index);
            index = index.add(1);
        } while (GraalDirectives.injectIterationCount(10, index.belowOrEqual(endIndex)));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer unalignedCardTable(Pointer objectPointer) {
        // The word immediately preceding the object records its offset from the chunk start.
        UnsignedWord offset = objectPointer.readWord(-objectStartOffsetFieldSize());
        return objectPointer.subtract(offset).add(Word.unsigned(unalignedCardTableOffset()));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static UnsignedWord memoryOffsetToIndex(UnsignedWord offset) {
        return offset.unsignedDivide(BYTES_COVERED_BY_ENTRY);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void dirtyCard(Pointer table, UnsignedWord index, boolean verifyOnly) {
        if (verifyOnly) {
            AssertionNode.assertion(false, readEntry(table, index) == DIRTY_ENTRY, "card must be dirty", "", "", 0L, 0L);
        } else {
            setDirty(table, index);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void setDirty(Pointer table, UnsignedWord index) {
        byte valueBefore = table.readByte(index, cardLocation());
        // Keep the write on the likely path to avoid an extra jump back after the barrier.
        if (BranchProbabilityNode.probability(BranchProbabilityNode.LIKELY_PROBABILITY, valueBefore != DIRTY_ENTRY)) {
            table.writeByte(index, DIRTY_ENTRY, cardLocation());
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int readEntry(Pointer table, UnsignedWord index) {
        byte entry = table.readByte(index, cardLocation());
        if (GraalDirectives.inIntrinsic()) {
            ReplacementsUtil.dynamicAssert(entry == CLEAN_ENTRY || entry == DIRTY_ENTRY || entry == OLD_ONLY_ENTRY, "valid entry");
        } else {
            assert entry == CLEAN_ENTRY || entry == DIRTY_ENTRY || entry == OLD_ONLY_ENTRY;
        }
        return entry;
    }

    @Fold
    static LocationIdentity cardLocation() {
        return BarrierSnippets.CARD_REMEMBERED_SET_LOCATION;
    }

    @Fold
    static long alignedChunkAlignment() {
        return HeapParameters.getAlignedHeapChunkAlignment().rawValue();
    }

    @Fold
    static long alignedObjectsStartOffset() {
        return AlignedHeapChunk.getObjectsStartOffset().rawValue();
    }

    @Fold
    static long alignedCardTableOffset() {
        return AlignedChunkRememberedSet.getCardTableStartOffset().rawValue();
    }

    @Fold
    static long unalignedCardTableOffset() {
        return UnalignedChunkRememberedSet.getCardTableStartOffset().rawValue();
    }

    @Fold
    static int objectStartOffsetFieldSize() {
        return UnalignedChunkRememberedSet.sizeOfObjectStartOffsetField();
    }
}
