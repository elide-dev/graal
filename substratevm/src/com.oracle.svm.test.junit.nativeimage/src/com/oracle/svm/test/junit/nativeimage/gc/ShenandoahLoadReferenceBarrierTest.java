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

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.shared.NeverInline;

/** Exercise load barriers with several live references and indexed load addresses across GC cycles. */
public class ShenandoahLoadReferenceBarrierTest {
    private static final int COUNT = 4096;

    private static final class Entry {
        final int key;
        final WeakReference<Entry> weak;
        volatile Entry link;

        Entry(int key) {
            this.key = key;
            this.weak = new WeakReference<>(this);
        }
    }

    @NeverInline("Keep the loads and their results in the same method under register pressure.")
    private static int readGroup(Entry[] entries, int base) {
        Entry a = entries[base];
        Entry b = entries[base + 1];
        Entry c = entries[base + 2];
        Entry d = entries[base + 3];
        Entry e = entries[base + 4];
        Entry f = entries[base + 5];
        Entry g = entries[base + 6];
        Entry h = entries[base + 7];
        if (a.weak.get() != a || h.weak.get() != h || entries[base + 8] != null) {
            throw new AssertionError("Strong and weak loads disagree or a null slot changed");
        }
        return a.key + 2 * b.key + 3 * c.key + 4 * d.key + 5 * e.key + 6 * f.key + 7 * g.key + 8 * h.key;
    }

    @NeverInline("Keep the ordered reference load and the subsequent copy across the barrier.")
    private static void copyLink(Entry[] entries, int base) {
        Entry source = entries[base];
        entries[base + 8] = source.link;
        source.link = null;
    }

    @Test
    public void sparseSurvivors() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && (ShenandoahOptions.isSTWEvacuation() || ShenandoahOptions.isStopTheWorld()));
        if (!GCTestSupport.runInChild(getClass(), "sparseSurvivors", "-Xmx128m")) {
            return;
        }
        // Scatter strong and weak references across partially live regions. The live
        // fraction fits easily, but whole-region reclamation alone cannot keep up.
        Entry[] live = new Entry[4096];
        for (int i = 0; i < live.length; i++) {
            live[i] = new Entry(i);
            GCTestSupport.allocateGarbage(16, 8192);
        }
        for (int i = 0; i < live.length; i++) {
            Assert.assertEquals(i, live[i].key);
            Assert.assertSame(live[i], live[i].weak.get());
            Assert.assertTrue(live[i].weak.refersTo(live[i]));
        }
    }

    @Test
    public void indexedLoads() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isSingleGenerationSATB());
        if (!GCTestSupport.runInChild(getClass(), "indexedLoads", "-Xmx128m")) {
            return;
        }
        GarbageCollectorMXBean cycles = ManagementFactory.getGarbageCollectorMXBeans().stream().filter(bean -> bean.getName().equals("Shenandoah Cycles")).findFirst().orElseThrow();
        Entry[] entries = new Entry[COUNT * 9];
        for (int i = 0; i < entries.length; i += 9) {
            // Keep a small live fraction in each region to encourage evacuation.
            GCTestSupport.allocateGarbage(1, 4096);
            for (int j = 0; j < 8; j++) {
                entries[i + j] = new Entry(i + j);
            }
        }
        long before = cycles.getCollectionCount();
        for (int pass = 0; pass < 128; pass++) {
            for (int i = 0; i < entries.length; i += 9) {
                if ((i & 31) == 0) {
                    GCTestSupport.allocateGarbage(1, 16 * 1024);
                }
                Assert.assertEquals(36 * i + 168, readGroup(entries, i));
                Entry target = entries[i + 7];
                entries[i].link = target;
                copyLink(entries, i);
                Assert.assertSame(target, entries[i + 8]);
                copyLink(entries, i);
                Assert.assertNull(entries[i + 8]);
            }
        }
        Assert.assertTrue("Expected at least one concurrent cycle", cycles.getCollectionCount() > before);
    }
}
