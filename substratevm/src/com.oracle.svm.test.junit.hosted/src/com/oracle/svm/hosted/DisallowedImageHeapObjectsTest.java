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
package com.oracle.svm.hosted;

import java.io.FileDescriptor;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.lang.management.PlatformManagedObject;
import java.nio.ByteBuffer;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.image.DisallowedImageHeapObjects;

public class DisallowedImageHeapObjectsTest {
    private static void checkRejected(Object object, String expected) {
        String[] violation = DisallowedImageHeapObjects.checkForImage(object, true);
        Assert.assertNotNull(violation);
        Assert.assertEquals(2, violation.length);
        Assert.assertTrue(violation[0], violation[0].contains(expected));
        Assert.assertFalse(violation[1].isBlank());
    }

    @Test
    public void buffersAndDescriptors() {
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(ByteBuffer.allocate(32), true));
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(ByteBuffer.allocateDirect(0), true));
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(FileDescriptor.in, true));
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(new FileDescriptor(), true));
        checkRejected(ByteBuffer.allocateDirect(32), "direct/mapped ByteBuffer");
        checkRejected(ByteBuffer.allocateDirect(32).asIntBuffer(), "direct Buffer");
    }

    @Test
    public void managementBeanOwnership() {
        Assert.assertTrue(DisallowedImageHeapObjects.isManagementFactoryBean(ManagementFactory.getMemoryMXBean()));
        for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
            Assert.assertTrue(DisallowedImageHeapObjects.isManagementFactoryBean(pool));
        }
        PlatformManagedObject applicationBean = () -> null;
        Assert.assertFalse(DisallowedImageHeapObjects.isManagementFactoryBean(applicationBean));
    }

    @Test
    public void generatorState() {
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(ThreadLocalRandom.current(), true));
        checkRejected(new Random(42), "Random/SplittableRandom");
    }

    @Test
    public void memorySegments() {
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(MemorySegment.NULL, true));
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(MemorySegment.ofArray(new int[2]), true));
        Arena arena = Arena.ofConfined();
        MemorySegment.Scope scope = arena.scope();
        try (arena) {
            MemorySegment segment = arena.allocate(16);
            checkRejected(segment, "native MemorySegment");
            checkRejected(scope, "open but closable");
            Assert.assertNull(DisallowedImageHeapObjects.checkForImage(segment, false));
        }
        Assert.assertNull(DisallowedImageHeapObjects.checkForImage(scope, true));
    }
}
