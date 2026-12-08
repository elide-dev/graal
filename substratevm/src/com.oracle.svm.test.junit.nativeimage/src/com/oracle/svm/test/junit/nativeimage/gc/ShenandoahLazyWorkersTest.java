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

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.graalvm.nativeimage.Platform;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;

/**
 * Shenandoah creates its GC worker threads before its first GC cycle instead of at isolate startup,
 * and it never creates the safepoint workers, which nothing in Native Image uses. Short-running
 * isolates should not pay for (and, at exit, tear down) a worker per core.
 */
public class ShenandoahLazyWorkersTest {
    /** Linux truncates thread names to 15 characters ("Shenandoah GC Threads#0"). */
    private static final String GC_WORKER = "Shenandoah GC T";
    /** "Safepoint Cleanup Thread#0". */
    private static final String SAFEPOINT_WORKER = "Safepoint Clean";

    @Test
    public void workersStartWithTheFirstGC() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        Assume.assumeTrue("Reads the thread names from /proc", Platform.includedIn(Platform.LINUX.class));
        // A fresh process, in which the test framework did not trigger a GC yet.
        if (!GCTestSupport.runInChild(getClass(), "workersStartWithTheFirstGC")) {
            return;
        }
        Assume.assumeTrue("A GC already ran", collectionCount() == 0);
        Assert.assertEquals("GC workers before the first GC", 0, countThreads(GC_WORKER));
        Assert.assertEquals("safepoint workers", 0, countThreads(SAFEPOINT_WORKER));

        GCTestSupport.fullGC();
        Assert.assertTrue("no GC workers after a GC", countThreads(GC_WORKER) > 0);
        Assert.assertEquals("safepoint workers after a GC", 0, countThreads(SAFEPOINT_WORKER));
        Assert.assertTrue("no GC was counted", collectionCount() > 0);
    }

    private static long collectionCount() {
        long count = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, bean.getCollectionCount());
        }
        return count;
    }

    private static long countThreads(String namePrefix) throws IOException {
        try (Stream<Path> tasks = Files.list(Path.of("/proc/self/task"))) {
            return tasks.filter(task -> {
                try {
                    return Files.readString(task.resolve("comm")).startsWith(namePrefix);
                } catch (IOException e) {
                    return false; // The thread exited.
                }
            }).count();
        }
    }
}
