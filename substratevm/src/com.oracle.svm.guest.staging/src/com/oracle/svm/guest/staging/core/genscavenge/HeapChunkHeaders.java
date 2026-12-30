/*
 * Copyright (c) 2015, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.util.function.IntUnaryOperator;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.struct.RawField;
import org.graalvm.nativeimage.c.struct.RawFieldAddress;
import org.graalvm.nativeimage.c.struct.RawFieldOffset;
import org.graalvm.nativeimage.c.struct.RawStructure;
import org.graalvm.nativeimage.c.struct.UniqueLocationIdentity;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.SignedWord;
import org.graalvm.word.UnsignedWord;

import com.oracle.svm.guest.staging.core.c.struct.PinnedObjectField;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

/** Heap chunk layouts shared by the serial and epsilon collectors. */
public final class HeapChunkHeaders {
    private HeapChunkHeaders() {
    }

    /** The owning space is pinned in the image heap. Its implementation still lives in the builder. */
    public interface ChunkSpace {
    }

    /** Snapshot of the heap chunk padding option for layout in the guest. */
    @Platforms(Platform.HOSTED_ONLY.class)
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    public record PaddingConfiguration(int bytes) {
    }

    public static final class HeaderPaddingSizeProvider implements IntUnaryOperator {
        @Override
        public int applyAsInt(int operand) {
            assert operand == 0 : "padding structure does not declare any fields";
            /* Raw structure layout also runs for collectors that do not use these chunks. */
            return ImageSingletons.contains(PaddingConfiguration.class) ? ImageSingletons.lookup(PaddingConfiguration.class).bytes() : 0;
        }
    }

    @RawStructure(sizeProvider = HeaderPaddingSizeProvider.class)
    private interface HeaderPadding extends PointerBase {
    }

    /**
     * The header of a chunk. All locations are given as offsets relative to the start of this
     * chunk, including the links to the previous and next chunk in the linked list in which this
     * chunk is inserted. This is necessary because the runtime addresses are not yet known for the
     * chunks in the image heap, and relocations need to be avoided.
     */
    @RawStructure
    public interface Header<T extends Header<T>> extends HeaderPadding {
        /**
         * Offset of the memory available for allocation, i.e., the end of the last allocated object
         * in the chunk.
         */
        @RawField
        UnsignedWord getTopOffset(LocationIdentity topIdentity);

        @RawField
        void setTopOffset(UnsignedWord newTop, LocationIdentity topIdentity);

        @RawFieldOffset
        static int offsetOfTopOffset() {
            // replaced
            throw VMError.shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
        }

        /** Offset of the limit of memory available for allocation. */
        @RawField
        @UniqueLocationIdentity
        UnsignedWord getEndOffset();

        @RawField
        @UniqueLocationIdentity
        void setEndOffset(UnsignedWord newEnd);

        /**
         * The owning space resides in the image heap. Its address stays valid even though the GC
         * does not scan references in heap chunk headers.
         */
        @RawField
        @UniqueLocationIdentity
        @PinnedObjectField
        ChunkSpace getSpace();

        @RawField
        @UniqueLocationIdentity
        @PinnedObjectField
        void setSpace(ChunkSpace newSpace);

        /**
         * Address offset of the previous HeapChunk relative to this chunk's address in a
         * doubly-linked list of chunks.
         */
        @RawField
        @UniqueLocationIdentity
        SignedWord getOffsetToPreviousChunk();

        @RawField
        @UniqueLocationIdentity
        void setOffsetToPreviousChunk(SignedWord newPrevious);

        /**
         * Address offset of the next HeapChunk relative to this chunk's address in a doubly-linked
         * list of chunks.
         */
        @RawField
        @UniqueLocationIdentity
        SignedWord getOffsetToNextChunk();

        @RawField
        @UniqueLocationIdentity
        void setOffsetToNextChunk(SignedWord newNext);

        @RawField
        UnsignedWord getIdentityHashSalt(LocationIdentity identity);

        @RawField
        void setIdentityHashSalt(UnsignedWord value, LocationIdentity identity);
    }

    /**
     * Fixed header of an aligned chunk. The remembered set implementation determines the sizes
     * of the card table and first object table that follow the header.
     */
    @RawStructure
    public interface AlignedHeader extends Header<AlignedHeader> {
        /**
         * The number of explicit pinnings of objects in this chunk. This is at least the number of
         * pinned objects, but higher when an object is pinned more than once.
         *
         * This value is not maintained for {@linkplain #getAllPinned() all-pinned} chunks.
         */
        @RawField
        int getObjectPinCount();

        @RawField
        void setObjectPinCount(int value);

        @RawFieldAddress
        Pointer addressOfObjectPinCount();

        /**
         * Whether all objects in this chunk are pinned. This does not automatically make them
         * reachable, but a collection must never move them, and instead sweep this chunk.
         *
         * This value never changes for a chunk once it is used for allocation, until it is freed or
         * recycled.
         */
        @RawField
        boolean getAllPinned();

        @RawField
        void setAllPinned(boolean value);
    }

    /**
     * Fixed header of an unaligned chunk. The remembered set implementation determines whether
     * a card table and an object start offset follow the header.
     */
    @RawStructure
    public interface UnalignedHeader extends Header<UnalignedHeader> {
    }
}
