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
package com.oracle.svm.test.junit.nativeimage.foreign;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;

import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorSpecies;

/** Ensures that out-of-line heap segment bridges remain valid with shared arena checks enabled. */
@NativeImageBuildArgs({
                "--add-modules=jdk.incubator.vector",
                "-H:+UnlockExperimentalVMOptions",
                "-H:+VectorAPISupport",
                "-H:+SharedArenaSupport",
                "-H:MaxNodesInTrivialMethod=0",
                "-H:MaxNodesInTrivialLeafMethod=0",
                "-H:-UnlockExperimentalVMOptions"
})
public class HeapSegmentVectorAPITest {
    @Test
    public void testHeapByteVectorsWithSharedArenaReachable() {
        try (Arena arena = Arena.ofShared()) {
            Assert.assertTrue(arena.scope().isAlive());
            // Haswell cannot expand 512-bit byte vectors, so this exercises the JDK accessor call.
            VectorSpecies<Byte> species = ByteVector.SPECIES_512;
            int length = species.length();
            byte[] bytes = new byte[length * 2];
            for (int i = 0; i < length; i++) {
                bytes[i] = (byte) (i - 64);
            }
            MemorySegment segment = MemorySegment.ofArray(bytes);
            ByteVector loaded = ByteVector.fromMemorySegment(species, segment, 0, ByteOrder.nativeOrder());
            loaded.neg().intoMemorySegment(segment, length, ByteOrder.nativeOrder());
            for (int i = 0; i < length; i++) {
                Assert.assertEquals((byte) (i - 64), bytes[i]);
                Assert.assertEquals((byte) -(i - 64), bytes[length + i]);
            }
        }
    }
}
