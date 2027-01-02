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
package com.oracle.svm.test.junit.nativeimage.gc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;

import org.graalvm.nativeimage.Platform;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Move the only references to live objects across a large array during concurrent marking. Each
 * rotation overwrites enough non-null slots to exercise both SATB enqueue and buffer refill. A
 * shifted compressed-reference image must decode values on enqueue and pass raw values on refill.
 */
@NativeImageBuildArgs({"--initialize-at-build-time=com.oracle.svm.test.junit.nativeimage.gc.ShenandoahSATBBarrierTest$Holder",
                "--initialize-at-build-time=com.oracle.svm.test.junit.nativeimage.gc.ShenandoahSATBBarrierTest$ImageReference"})
public class ShenandoahSATBBarrierTest {
    private static final int SLOTS = 8192;
    private static final int ROTATIONS = 2048;

    // Image references are never discovered, but a subclass can still hold
    // ordinary strong references to objects allocated after image startup.
    private static final class ImageReference extends WeakReference<Object> {
        int[] strong;

        ImageReference() {
            super(null);
        }
    }

    private static final class Holder {
        static final Holder ROOT = new Holder();
        final ImageReference reference = new ImageReference();
        final int[][] slots = new int[SLOTS][];
        int[] value;
    }

    @NeverInline("Only the image objects should keep the new roots alive after this method returns.")
    private static void installRoots(int round) {
        Holder.ROOT.value = new int[]{round};
        Holder.ROOT.reference.strong = new int[]{~round};
        for (int slot = 0; slot < SLOTS; slot += 127) {
            Holder.ROOT.slots[slot] = new int[]{slot + round};
        }
    }

    @Test
    public void lateImageRoots() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && !ShenandoahOptions.isGenerational());
        if (!GCTestSupport.runInChild(getClass(), "lateImageRoots", "-Xmx128m")) {
            return;
        }
        checkLateImageRoots(16384);
    }

    @Test
    public void lateImageRootsWithPageFilter() throws Exception {
        Assume.assumeTrue(Platform.includedIn(Platform.LINUX.class) && SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "lateImageRootsWithPageFilter", "-XX:MinHeapSize=8m", "-XX:InitialHeapSize=64m", "-Xmx128m",
                        "-XX:ShenandoahCollectionPolicy=stw",
                        "-XX:ShenandoahActiveHeapTarget=32m", "-XX:+ShenandoahPreferLowRegions", "-XX:+ShenandoahInitialHeapTHP", "-XX:+ShenandoahImageHeapPageFilter", "-XX:+ShenandoahVerify")) {
            Assert.assertEquals(32L * 1024 * 1024, ShenandoahOptions.ShenandoahActiveHeapTarget.getValue().longValue());
            Assert.assertTrue(ShenandoahOptions.ShenandoahPreferLowRegions.getValue());
            Assert.assertTrue(ShenandoahOptions.ShenandoahImageHeapPageFilter.getValue());
            checkLateImageRoots(4096);
        }
    }

    private static void checkLateImageRoots(int allocations) {
        Assert.assertTrue(Heap.getHeap().isInImageHeap(Holder.ROOT));
        Assert.assertTrue(Heap.getHeap().isInImageHeap(Holder.ROOT.slots));
        Assert.assertTrue(Heap.getHeap().isInImageHeap(Holder.ROOT.reference));
        // Populate the slot maps while the instance fields and the array contain nulls.
        if (ShenandoahOptions.isStopTheWorld() || "stw".equals(ShenandoahOptions.ShenandoahCollectionPolicy.getValue())) {
            GCTestSupport.allocateGarbage(allocations, 16 * 1024);
        }
        System.gc();
        for (int round = 1; round <= 3; round++) {
            installRoots(round);
            GCTestSupport.allocateGarbage(ShenandoahOptions.isStopTheWorld() ? allocations : 4096, 16 * 1024);
            System.gc();
            Assert.assertEquals(round, Holder.ROOT.value[0]);
            Assert.assertEquals(~round, Holder.ROOT.reference.strong[0]);
            Assert.assertNull(Holder.ROOT.reference.get());
            for (int slot = 0; slot < SLOTS; slot += 127) {
                Assert.assertEquals(slot + round, Holder.ROOT.slots[slot][0]);
            }
        }
        Holder.ROOT.value = null;
        Holder.ROOT.reference.strong = null;
        java.util.Arrays.fill(Holder.ROOT.slots, null);
        System.gc();
    }

    @Test
    public void adaptiveDefault() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "adaptiveDefault", "-Xmx128m")) {
            checkCollectionPolicy(true);
        }
    }

    @Test
    public void adaptiveStopTheWorld() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "adaptiveStopTheWorld", "-Xmx128m", "-XX:ShenandoahCollectionPolicy=stw")) {
            checkCollectionPolicy(false);
        }
    }

    private static void checkCollectionPolicy(boolean concurrent) {
        GarbageCollectorMXBean cycles = collector("Shenandoah Cycles");
        GarbageCollectorMXBean pauses = collector("Shenandoah Pauses");
        System.gc();
        Assert.assertTrue(cycles.getCollectionCount() > 0);
        if (concurrent) {
            // Initial and final marking have distinct pauses in a concurrent cycle.
            Assert.assertTrue(pauses.getCollectionCount() > cycles.getCollectionCount());
        } else {
            Assert.assertEquals(cycles.getCollectionCount(), pauses.getCollectionCount());
        }
    }

    @Test
    public void adaptiveExplicit() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "adaptiveExplicit", "-Xmx128m", "-XX:ShenandoahCollectionPolicy=explicit", "-XX:ShenandoahActiveHeapTarget=8m")) {
            GarbageCollectorMXBean cycles = collector("Shenandoah Cycles");
            GCTestSupport.allocateGarbage(3072, 16 * 1024);
            Assert.assertEquals(0, cycles.getCollectionCount());
            System.gc();
            Assert.assertEquals(1, cycles.getCollectionCount());
            // The controller is now running. Neither allocation pressure nor idle time may trigger it.
            GCTestSupport.allocateGarbage(3072, 16 * 1024);
            Thread.sleep(1500);
            Assert.assertEquals(1, cycles.getCollectionCount());
            System.gc();
            Assert.assertEquals(2, cycles.getCollectionCount());
        }
    }

    @Test
    public void adaptiveNoCollection() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "adaptiveNoCollection", "-Xmx128m", "-XX:ShenandoahCollectionPolicy=off")) {
            GarbageCollectorMXBean cycles = collector("Shenandoah Cycles");
            GCTestSupport.allocateGarbage(4096, 16 * 1024);
            System.gc();
            Assert.assertEquals(0, cycles.getCollectionCount());
        }
    }

    private static GarbageCollectorMXBean collector(String name) {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().filter(bean -> bean.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    public void rotateReferences() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isSingleGenerationSATB());
        if (!GCTestSupport.runInChild(getClass(), "rotateReferences", "-Xmx128m")) {
            return;
        }
        GarbageCollectorMXBean cycles = collector("Shenandoah Cycles");
        int[][] slots = new int[SLOTS][];
        for (int i = 0; i < SLOTS; i++) {
            slots[i] = new int[]{i};
        }
        long before = cycles.getCollectionCount();
        for (int round = 0; round < ROTATIONS; round++) {
            GCTestSupport.allocateGarbage(8, 16 * 1024);
            int[] first = slots[0];
            for (int i = 1; i < SLOTS; i++) {
                slots[i - 1] = slots[i];
            }
            slots[SLOTS - 1] = first;
        }
        Assert.assertTrue("Expected collection while rotating references", cycles.getCollectionCount() > before);
        for (int i = 0; i < SLOTS; i++) {
            Assert.assertEquals((i + ROTATIONS) % SLOTS, slots[i][0]);
        }
    }
}
