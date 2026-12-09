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
package com.oracle.svm.core.genscavenge;

import java.lang.management.MemoryUsage;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.heap.AbstractNonHeapMemoryPoolMXBean;
import com.oracle.svm.core.heap.SubstrateMemoryManagerMXBean;

/**
 * A pool of the image heap of the serial and epsilon GC. The read-only and writable pools cover
 * the corresponding partitions of all image layers. Image heap objects are never collected or
 * moved, so all values are constant and the committed size is the size of the partitions.
 */
public final class ImageHeapMemoryPoolMXBean extends AbstractNonHeapMemoryPoolMXBean {
    public static final String READ_ONLY = "image heap (read-only)";
    public static final String WRITABLE = "image heap (writable)";
    /** The auxiliary image heap, which is mapped at isolate startup (if there is one). */
    public static final String AUXILIARY = "auxiliary image heap";

    private final boolean auxiliary;
    private final boolean readOnly;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ImageHeapMemoryPoolMXBean(String name) {
        super(name, SubstrateMemoryManagerMXBean.IMAGE_HEAP_MANAGER);
        assert name.equals(READ_ONLY) || name.equals(WRITABLE) || name.equals(AUXILIARY) : name;
        this.auxiliary = name.equals(AUXILIARY);
        this.readOnly = name.equals(READ_ONLY);
    }

    @Override
    public MemoryUsage getUsage() {
        long size = getSize().rawValue();
        return new MemoryUsage(size, size, size, size);
    }

    private UnsignedWord getSize() {
        if (auxiliary) {
            /*
             * All instances share this code, so the branch is compiled even when there is no
             * auxiliary pool. Without the folded check, the singleton lookup fails the build
             * wherever auxiliary image heaps are unsupported (Windows, layered images).
             */
            if (!AuxiliaryImageHeap.isPresent()) {
                return Word.zero();
            }
            ImageHeapInfo info = AuxiliaryImageHeap.singleton().getImageHeapInfo();
            if (info == null) {
                return Word.zero();
            }
            return ImageHeapWalker.getReadOnlySize(info).add(ImageHeapWalker.getWritableSize(info));
        }
        UnsignedWord size = Word.zero();
        for (ImageHeapInfo info : HeapImpl.getImageHeapInfos()) {
            size = size.add(readOnly ? ImageHeapWalker.getReadOnlySize(info) : ImageHeapWalker.getWritableSize(info));
        }
        return size;
    }
}
