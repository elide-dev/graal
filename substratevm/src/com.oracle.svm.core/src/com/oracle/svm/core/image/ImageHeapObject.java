/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.image;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.core.heap.ObjectHeader;

import jdk.vm.ci.meta.ResolvedJavaType;

public interface ImageHeapObject extends ObjectHeader.PartitionedObject {
    long getSize();

    Object getWrapped();

    Object getObject();

    /** Whether this object holds class metadata, independent of the VM that owns it. */
    boolean isDynamicHub();

    @Platforms(Platform.HOSTED_ONLY.class)
    ResolvedJavaType getObjectType();

    void setHeapPartition(ImageHeapPartition value);

    void setOffsetInPartition(long value);

    /** Returns the heap-base relative offset of this object. */
    long getOffset();

    @Override
    ImageHeapPartition getPartition();

    /**
     * Returns true if the object is written without an identity hash code slot because its
     * identity hash code is derived from its immutable value at run time (see
     * {@code ObjectHeader#hasIdentityHashFromValue}).
     */
    @Override
    default boolean isIdentityHashCodeFromValue() {
        return false;
    }
}
