/*
 * Copyright (c) 2015, 2025, Oracle and/or its affiliates. All rights reserved.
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

import org.graalvm.nativeimage.c.struct.RawField;
import org.graalvm.nativeimage.c.struct.RawFieldOffset;
import org.graalvm.nativeimage.c.struct.RawStructure;
import org.graalvm.nativeimage.c.struct.UniqueLocationIdentity;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.genscavenge.HeapChunkHeaders.UnalignedHeader;
import com.oracle.svm.shared.util.VMError;

/** Layout shared by the collector and the allocation snippets for a thread-local allocation buffer. */
@RawStructure
public interface TlabDescriptor extends PointerBase {

    @RawField
    Word getAlignedAllocationStart(LocationIdentity topIdentity);

    @RawField
    void setAlignedAllocationStart(Pointer start, LocationIdentity topIdentity);

    /**
     * List of unaligned chunks which have been allocated by the current thread (since the last
     * collection, typically).
     */
    @RawField
    @UniqueLocationIdentity
    UnalignedHeader getUnalignedChunk();

    @RawField
    @UniqueLocationIdentity
    void setUnalignedChunk(UnalignedHeader chunk);

    @RawField
    Word getAllocationTop(LocationIdentity topIdentity);

    @RawField
    void setAllocationTop(Pointer top, LocationIdentity topIdentity);

    @RawFieldOffset
    static int offsetOfAllocationTop() {
        // replaced
        throw VMError.shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
    }

    @RawField
    Word getAllocationEnd(LocationIdentity endIdentity);

    @RawField
    void setAllocationEnd(Pointer end, LocationIdentity endIdentity);

    @RawFieldOffset
    static int offsetOfAllocationEnd() {
        // replaced
        throw VMError.shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
    }
}
