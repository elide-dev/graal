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
package com.oracle.svm.hosted.compress;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.objectfile.BasicProgbitsSectionImpl;
import com.oracle.objectfile.ObjectFile;
import com.oracle.svm.core.compress.CompressedBlob;
import com.oracle.svm.core.compress.CompressedBlobOptions;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.core.compress.XXH64;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;

/**
 * Build-time side of {@link OutlinedData}: collects outlined blobs per role and writes every role
 * that has blobs as a non-allocated section of the image file (stage A). Blobs must be outlined
 * before the image is written, i.e., before {@link Feature#beforeImageWrite}.
 */
@AutomaticallyRegisteredFeature
public final class OutlinedDataFeature implements InternalFeature {
    private record Entry(int kind, byte[] bytes, long rawLength, int flags, int[] chunkEnds) {
    }

    private static final List<List<Entry>> ROLES = new ArrayList<>();
    private static boolean written;

    static {
        for (int role = 0; role < OutlinedData.ROLE_COUNT; role++) {
            ROLES.add(new ArrayList<>());
        }
    }

    /**
     * Returns a copy of {@code blob} whose stored bytes are outlined into the given role, or
     * {@code blob} itself if outlining is disabled for this image.
     */
    public static CompressedBlob outline(CompressedBlob blob, int role, int kind) {
        return outline(blob, 0, role, kind);
    }

    /**
     * Outlines the stored bytes of the chunks from {@code firstChunk} on into the given role; the
     * chunks before stay in the image heap. Returns the blob unchanged if outlined data is disabled.
     */
    public static synchronized CompressedBlob outline(CompressedBlob blob, int firstChunk, int role, int kind) {
        if (!OutlinedData.isEnabled()) {
            return blob;
        }
        VMError.guarantee(!written, "Outlined data was already written");
        byte[] bytes = blob.getStoredBytes(firstChunk);
        int flags;
        if (blob.isAllRaw(firstChunk)) {
            flags = OutlinedData.FLAG_RAW;
        } else {
            flags = OutlinedData.FLAG_ZSTD | (blob.getDictionary() != null ? OutlinedData.FLAG_DICTIONARY : 0);
        }
        List<Entry> entries = ROLES.get(role);
        int index = entries.size();
        int[] chunkEnds = new int[blob.getChunkCount() - firstChunk];
        for (int chunk = 0; chunk < chunkEnds.length; chunk++) {
            chunkEnds[chunk] = blob.getStoredChunkEnd(firstChunk, firstChunk + chunk);
        }
        entries.add(new Entry(kind, bytes, blob.getUncompressedLength() - blob.getChunkStart(firstChunk), flags, chunkEnds));
        return blob.toOutlined(OutlinedData.makeReference(role, index), firstChunk);
    }

    @Override
    public void beforeImageWrite(BeforeImageWriteAccess access) {
        synchronized (OutlinedDataFeature.class) {
            written = true;
        }
        ObjectFile objectFile = ((FeatureImpl.BeforeImageWriteAccessImpl) access).getImage().getObjectFile();
        byte[] imageId = OutlinedData.getHostedImageId();
        for (int role = 0; role < OutlinedData.ROLE_COUNT; role++) {
            List<Entry> entries = ROLES.get(role);
            if (entries.isEmpty()) {
                continue;
            }
            VMError.guarantee(objectFile.getByteOrder() == ByteOrder.LITTLE_ENDIAN, "Outlined data requires a little-endian target");
            byte[] content = buildRoleFile(role, entries, imageId);
            objectFile.newUserDefinedSection(OutlinedData.getSectionName(role), OutlinedData.BODY_ALIGNMENT, new BasicProgbitsSectionImpl(content) {
                @Override
                public boolean isLoadable() {
                    return false;
                }
            });
            if (CompressedBlobOptions.PrintHeapBlobCompression.getValue()) {
                long stored = 0;
                for (Entry entry : entries) {
                    stored += entry.bytes.length;
                }
                LogUtils.info(String.format("Outlined data: role %s: %d blobs, %,d stored bytes, section %s of %,d bytes", OutlinedData.getRoleName(role), entries.size(), stored,
                                OutlinedData.getSectionName(role), content.length));
            }
        }
    }

    /** Lays out header, directory and page-aligned bodies, see {@link OutlinedData}. */
    static byte[] buildRoleFile(int role, List<Entry> entries, byte[] imageId) {
        long directoryEnd = OutlinedData.HEADER_SIZE + (long) entries.size() * OutlinedData.ENTRY_SIZE;
        /* The chunk hash tables follow the directory, so that the header pages hold all metadata. */
        long[] chunkHashes = new long[entries.size()];
        long position = directoryEnd;
        for (int i = 0; i < entries.size(); i++) {
            chunkHashes[i] = position;
            position += entries.get(i).chunkEnds.length * 8L;
        }
        long[] offsets = new long[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            position = alignUp(position, OutlinedData.BODY_ALIGNMENT);
            offsets[i] = position;
            position += entries.get(i).bytes.length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(position)).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putLong(OutlinedData.HEADER_MAGIC, OutlinedData.MAGIC);
        buffer.putInt(OutlinedData.HEADER_VERSION, OutlinedData.VERSION);
        buffer.putInt(OutlinedData.HEADER_ROLE, role);
        buffer.put(OutlinedData.HEADER_IMAGE_ID, imageId);
        buffer.putInt(OutlinedData.HEADER_BLOB_COUNT, entries.size());
        buffer.putInt(OutlinedData.HEADER_ENTRY_SIZE, OutlinedData.ENTRY_SIZE);
        buffer.putLong(OutlinedData.HEADER_DIRECTORY_OFFSET, OutlinedData.HEADER_SIZE);
        buffer.putLong(OutlinedData.HEADER_TOTAL_LENGTH, position);
        buffer.putInt(OutlinedData.HEADER_FILE_FLAGS, 0);
        buffer.putInt(OutlinedData.HEADER_BODY_ALIGNMENT, OutlinedData.BODY_ALIGNMENT);
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            int at = OutlinedData.HEADER_SIZE + i * OutlinedData.ENTRY_SIZE;
            buffer.putInt(at + OutlinedData.ENTRY_KIND, entry.kind);
            buffer.putInt(at + OutlinedData.ENTRY_ID, i);
            buffer.putLong(at + OutlinedData.ENTRY_OFFSET, offsets[i]);
            buffer.putLong(at + OutlinedData.ENTRY_LENGTH, entry.bytes.length);
            buffer.putLong(at + OutlinedData.ENTRY_RAW_LENGTH, entry.rawLength);
            buffer.putInt(at + OutlinedData.ENTRY_FLAGS, entry.flags);
            buffer.putInt(at + OutlinedData.ENTRY_CHUNK_COUNT, entry.chunkEnds.length);
            buffer.putLong(at + OutlinedData.ENTRY_CHUNK_HASHES, chunkHashes[i]);
            for (int chunk = 0, start = 0; chunk < entry.chunkEnds.length; chunk++) {
                int end = entry.chunkEnds[chunk];
                buffer.putLong(Math.toIntExact(chunkHashes[i] + chunk * 8L), XXH64.hash(entry.bytes, start, end - start, 0));
                start = end;
            }
            buffer.putLong(at + OutlinedData.ENTRY_HASH, XXH64.hash(entry.bytes, 0, entry.bytes.length, 0));
            buffer.putLong(at + OutlinedData.ENTRY_LINK_OFFSET, 0);
            buffer.put(Math.toIntExact(offsets[i]), entry.bytes);
        }
        return buffer.array();
    }

    private static long alignUp(long value, int alignment) {
        return (value + alignment - 1) & -alignment;
    }
}
