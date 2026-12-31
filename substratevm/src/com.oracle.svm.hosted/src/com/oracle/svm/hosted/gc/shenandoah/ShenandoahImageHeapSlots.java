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
package com.oracle.svm.hosted.gc.shenandoah;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.Map;

import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahHeap;
import com.oracle.svm.core.gc.shenandoah.ShenandoahImageHeapInfo;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahRegionType;
import com.oracle.svm.core.image.ImageHeapLayoutInfo;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.guest.staging.core.heap.InstanceReferenceMapDecoder;
import com.oracle.svm.guest.staging.hub.HubType;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.image.NativeImageHeap.ObjectInfo;
import com.oracle.svm.hosted.meta.HostedClass;
import com.oracle.svm.hosted.meta.HostedField;

import jdk.vm.ci.meta.JavaKind;

/**
 * Records the layout of ordinary open image regions, including reference slots that are null at
 * build time. Each record contains the used byte count followed by one bit per compressed slot.
 * A zero count requests the normal runtime walk for the entire region.
 */
public final class ShenandoahImageHeapSlots {
    private ShenandoahImageHeapSlots() {
    }

    /** Read the same hub fields as the native collector, once per class in the open regions. */
    private record HubLayout(byte type, int referenceMapCompressedOffset) {
        static HubLayout read(NativeImageHeap heap, ImageHeapLayoutInfo layout, ByteBuffer image, HostedClass clazz) {
            var hub = heap.aUniverse.getHeapScanner().getImageHeapConstant(clazz.getHubConstant());
            int position = Math.toIntExact(heap.getConstantInfo(hub).getOffset() - layout.getStartOffset());
            DynamicHubOffsets offsets = DynamicHubOffsets.forHostedCompilation();
            return new HubLayout(image.get(position + offsets.getHubTypeOffset()), image.getInt(position + offsets.getReferenceMapCompressedOffsetOffset()));
        }
    }

    public static byte[] encode(NativeImageHeap heap, ImageHeapLayoutInfo layout, ByteBuffer image) {
        ShenandoahImageHeapInfo info = ShenandoahHeap.getImageHeapInfo();
        int size = ShenandoahOptions.ShenandoahRegionSize.getValue();
        int regions = info.getNumOpenRegions();
        int first = info.getNumClosedRegions();
        int bytes = size / Integer.BYTES / Byte.SIZE;
        long open = layout.getStartOffset() + (long) first * size;
        BitSet[] slots = new BitSet[regions];
        int[] covered = new int[regions];
        for (int i = 0; i < regions; i++) {
            if (!ShenandoahRegionType.isHumongous(info.getRegionTypes()[first + i])) {
                slots[i] = new BitSet(size / Integer.BYTES);
            }
        }
        Map<HostedClass, HubLayout> hubs = new IdentityHashMap<>();
        for (ObjectInfo object : heap.getObjects()) {
            long offset = object.getOffset() - open;
            if (offset < 0) {
                continue;
            }
            int region = Math.toIntExact(offset / size);
            int start = (int) (offset % size);
            if (slots[region] != null) {
                HubLayout hub = hubs.computeIfAbsent(object.getClazz(), clazz -> HubLayout.read(heap, layout, image, clazz));
                if (object.getSize() > size - start || !record(heap, layout, image, object, hub, slots[region], start)) {
                    slots[region] = null;
                } else {
                    covered[region] += (int) object.getSize();
                }
            }
        }
        ByteBuffer result = ByteBuffer.allocate(Math.multiplyExact(regions, Long.BYTES + bytes)).order(image.order());
        for (int i = 0; i < regions; i++) {
            if (slots[i] != null && covered[i] == size - info.getRegionFreeSpaces()[first + i]) {
                result.position(i * (Long.BYTES + bytes));
                result.putLong(covered[i]);
                result.put(slots[i].toByteArray());
            }
        }
        return result.array();
    }

    private static boolean record(NativeImageHeap heap, ImageHeapLayoutInfo layout, ByteBuffer image, ObjectInfo object, HubLayout hub, BitSet slots, int start) {
        switch (hub.type()) {
            case HubType.INSTANCE:
            case HubType.REFERENCE_INSTANCE:
                // InstanceKlass iterates the hub's map even for hybrid instances.
                // Image references also visit referent and discovered on both root walks.
                if (hub.type() == HubType.REFERENCE_INSTANCE && !recordReferenceFields(heap, object, slots, start)) {
                    return false;
                }
                // Read the emitted instance map. This includes monitor slots and respects excluded fields.
                assert hub.referenceMapCompressedOffset() >= 0;
                long map = (long) hub.referenceMapCompressedOffset() << InstanceReferenceMapDecoder.REFERENCE_MAP_COMPRESSED_OFFSET_SHIFT;
                int position = Math.toIntExact(map - layout.getStartOffset());
                int entries = image.getInt(position);
                if (entries < 0) {
                    return false;
                }
                position += Integer.BYTES;
                for (int i = 0; i < entries; i++) {
                    int offset = image.getInt(position);
                    int count = image.getInt(position + Integer.BYTES);
                    if (!recordRange(slots, start, object.getSize(), offset, count)) {
                        return false;
                    }
                    position += 2 * Integer.BYTES;
                }
                return true;
            case HubType.OBJECT_ARRAY:
                int index = Math.toIntExact(object.getOffset() - layout.getStartOffset());
                int length = image.getInt(index + heap.objectLayout.getArrayLengthOffset());
                return recordRange(slots, start, object.getSize(), ObjectLayoutCompilerSupport.getArrayBaseOffset(heap.objectLayout, JavaKind.Object), length);
            case HubType.PRIMITIVE_ARRAY:
                return true;
            default:
                // Continuations and PODs can need special traversal.
                return false;
        }
    }

    private static boolean recordReferenceFields(NativeImageHeap heap, ObjectInfo object, BitSet slots, int start) {
        int fields = 0;
        var reference = heap.hMetaAccess.lookupJavaType(Reference.class);
        for (HostedField field : object.getClazz().getInstanceFields(true)) {
            if (field.getDeclaringClass().equals(reference) && (field.getName().equals("referent") || field.getName().equals("discovered"))) {
                if (!field.hasLocation() || !recordRange(slots, start, object.getSize(), field.getLocation(), 1)) {
                    return false;
                }
                fields++;
            }
        }
        return fields == 2;
    }

    private static boolean recordRange(BitSet slots, int start, long size, int offset, int count) {
        if (offset < 0 || offset % Integer.BYTES != 0 || count < 0 || offset + (long) count * Integer.BYTES > size) {
            return false;
        }
        int first = (start + offset) / Integer.BYTES;
        slots.set(first, first + count);
        return true;
    }
}
