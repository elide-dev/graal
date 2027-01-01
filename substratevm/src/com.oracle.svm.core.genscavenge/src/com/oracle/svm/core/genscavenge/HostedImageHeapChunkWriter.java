/*
 * Copyright (c) 2020, 2020, Oracle and/or its affiliates. All rights reserved.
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

import java.nio.ByteBuffer;
import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.c.struct.OffsetOf;
import com.oracle.svm.core.genscavenge.remset.RememberedSet;
import com.oracle.svm.core.image.ImageHeapObject;
import com.oracle.svm.guest.staging.core.genscavenge.HeapChunkHeaders.Header;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.core.common.NumUtil;

@Platforms(Platform.HOSTED_ONLY.class)
final class HostedImageHeapChunkWriter implements ImageHeapChunkWriter {
    private final ByteBuffer buffer;
    private final Pointer heapBegin;
    private final int layoutToBufferAddend;

    // Cached header field offsets
    private final int headerSize;
    private final int topOffsetAt;
    private final int endOffsetAt;
    private final int spaceOffsetAt;
    private final int offsetToPreviousChunkAt;
    private final int offsetToNextChunkAt;
    private final RememberedSet rememberedSet = ImageSingletons.lookup(RememberedSet.class);

    HostedImageHeapChunkWriter(ByteBuffer heapBuffer, Pointer heapBegin, long layoutToBufferOffsetAddend) {
        buffer = heapBuffer;
        this.heapBegin = heapBegin;
        layoutToBufferAddend = NumUtil.safeToInt(layoutToBufferOffsetAddend);

        headerSize = SizeOf.get(Header.class);
        topOffsetAt = OffsetOf.get(Header.class, "TopOffset");
        endOffsetAt = OffsetOf.get(Header.class, "EndOffset");
        spaceOffsetAt = OffsetOf.get(Header.class, "Space");
        offsetToPreviousChunkAt = OffsetOf.get(Header.class, "OffsetToPreviousChunk");
        offsetToNextChunkAt = OffsetOf.get(Header.class, "OffsetToNextChunk");
    }

    private int getChunkOffsetInBuffer(int chunkPosition) {
        return chunkPosition + layoutToBufferAddend;
    }

    @Override
    public void initializeAlignedChunk(int chunkPosition, long topOffset, long endOffset, long offsetToPreviousChunk, long offsetToNextChunk) {
        int chunkOffset = getChunkOffsetInBuffer(chunkPosition);
        writeHeader(chunkOffset, topOffset, endOffset, offsetToPreviousChunk, offsetToNextChunk);
    }

    @Override
    public void initializeUnalignedChunk(int chunkPosition, long topOffset, long endOffset, long offsetToPreviousChunk, long offsetToNextChunk, long objectSize) {
        int chunkOffset = getChunkOffsetInBuffer(chunkPosition);
        writeHeader(chunkOffset, topOffset, endOffset, offsetToPreviousChunk, offsetToNextChunk);
        UnalignedHeapChunk.initialize(heapBegin.add(chunkOffset), Word.unsigned(objectSize));
    }

    private void writeHeader(int chunkOffset, long topOffset, long endOffset, long offsetToPreviousChunk, long offsetToNextChunk) {
        for (int i = 0; i < headerSize; i++) {
            assert buffer.get(chunkOffset + i) == 0 : "Header area must be zeroed out";
        }
        buffer.putLong(chunkOffset + topOffsetAt, topOffset);
        buffer.putLong(chunkOffset + endOffsetAt, endOffset);
        putObjectReference(buffer, chunkOffset + spaceOffsetAt, 0);
        buffer.putLong(chunkOffset + offsetToPreviousChunkAt, offsetToPreviousChunk);
        buffer.putLong(chunkOffset + offsetToNextChunkAt, offsetToNextChunk);
    }

    @Override
    public void enableRememberedSetForAlignedChunk(int chunkPosition, List<ImageHeapObject> objects) {
        int chunkOffset = getChunkOffsetInBuffer(chunkPosition);
        rememberedSet.enableRememberedSetForAlignedChunk(heapBegin.add(chunkOffset), chunkPosition, objects);
    }

    @Override
    public void enableRememberedSetForUnalignedChunk(int chunkPosition, long objectSize) {
        int chunkOffset = getChunkOffsetInBuffer(chunkPosition);
        rememberedSet.enableRememberedSetForUnalignedChunk(heapBegin.add(chunkOffset), Word.unsigned(objectSize));
    }

    static void putObjectReference(ByteBuffer buffer, int offset, long value) {
        switch (ObjectLayout.singleton().getReferenceSize()) {
            case Integer.BYTES:
                buffer.putInt(offset, NumUtil.safeToInt(value));
                break;
            case Long.BYTES:
                buffer.putLong(offset, value);
                break;
            default:
                VMError.shouldNotReachHere("Unsupported reference size");
        }
    }
}
