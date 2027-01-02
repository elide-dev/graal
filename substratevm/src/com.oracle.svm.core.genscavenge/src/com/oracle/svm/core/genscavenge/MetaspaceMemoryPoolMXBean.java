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

import com.oracle.svm.core.genscavenge.metaspace.MetaspaceImpl;
import com.oracle.svm.core.heap.AbstractNonHeapMemoryPoolMXBean;
import com.oracle.svm.core.heap.SubstrateMemoryManagerMXBean;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;

/**
 * The metaspace of the serial and epsilon GC (only exists with runtime class loading). The
 * metaspace chunks are allocated on demand within the reserved metaspace address range. Metaspace
 * objects are never collected or moved.
 */
public final class MetaspaceMemoryPoolMXBean extends AbstractNonHeapMemoryPoolMXBean {
    @Platforms(Platform.HOSTED_ONLY.class)
    public MetaspaceMemoryPoolMXBean() {
        super(SubstrateMemoryManagerMXBean.METASPACE_POOL, SubstrateMemoryManagerMXBean.METASPACE_MANAGER);
    }

    @Override
    public boolean isValid() {
        return Metaspace.isSupported();
    }

    @Override
    public MemoryUsage getUsage() {
        // A closed generator can register this bean for an application with class loading.
        // Only the executing VM can supply the pool's usage.
        if (!Metaspace.isSupported()) {
            return null;
        }
        long chunkBytes = MetaspaceImpl.singleton().getChunkBytes().rawValue();
        return new MemoryUsage(0, chunkBytes, chunkBytes, HeapImpl.getReservedMetaspaceSize());
    }
}
