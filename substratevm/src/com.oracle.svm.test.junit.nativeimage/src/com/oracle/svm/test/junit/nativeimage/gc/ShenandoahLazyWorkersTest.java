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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.graalvm.nativeimage.Platform;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;

/**
 * Short-running isolates can exit without starting the controller, periodic tasks or GC workers.
 * Native Image never needs the safepoint cleanup workers.
 */
public class ShenandoahLazyWorkersTest {
    /** Linux truncates thread names to 15 characters ("Shenandoah GC Threads#0"). */
    private static final String GC_WORKER = "Shenandoah GC T";
    private static final String CONTROLLER = "Shenandoah Cont";
    private static final String WATCHER = "VM Periodic Tas";
    /** "Safepoint Cleanup Thread#0". */
    private static final String SAFEPOINT_WORKER = "Safepoint Clean";

    private boolean freshIsolate(String test) throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        Assume.assumeTrue("Reads the thread names from /proc", Platform.includedIn(Platform.LINUX.class));
        // Leave room for test framework allocations below the controller's startup threshold.
        if (!GCTestSupport.runInChild(getClass(), test, "-Xmx256m")) {
            return false;
        }
        Assert.assertEquals("A GC already ran", 0, collectionCount());
        Assert.assertEquals("controller at startup", 0, countThreads(CONTROLLER));
        Assert.assertEquals("watcher at startup", 0, countThreads(WATCHER));
        Assert.assertEquals("GC workers before the first GC", 0, countThreads(GC_WORKER));
        Assert.assertEquals("safepoint workers", 0, countThreads(SAFEPOINT_WORKER));
        return true;
    }

    @Test
    public void exitWithoutGC() throws Exception {
        freshIsolate("exitWithoutGC");
    }

    @Test
    public void workersStartWithTheFirstGC() throws Exception {
        if (freshIsolate("workersStartWithTheFirstGC")) {
            System.gc();
            assertStarted();
        }
    }

    @Test
    public void firstAllocationFailureAtSafepoint() throws Exception {
        if (freshIsolate("firstAllocationFailureAtSafepoint")) {
            // No competing mutators. Normal region acquisition on the VM thread defers startup.
            VMThreadAllocationFailureTest.allocateInVMOperation(true, 0);
            assertStarted();
        }
    }

    @Test
    public void concurrentFirstGC() throws Exception {
        if (!freshIsolate("concurrentFirstGC")) {
            return;
        }
        Thread[] threads = new Thread[GCTestSupport.threads(8)];
        CountDownLatch ready = new CountDownLatch(threads.length);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch collected = new CountDownLatch(threads.length);
        CountDownLatch inspected = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                ready.countDown();
                try {
                    try {
                        start.await();
                        System.gc();
                    } finally {
                        collected.countDown();
                    }
                    inspected.await();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
            threads[i].start();
        }
        try {
            ready.await();
            start.countDown();
            collected.await();
            /*
             * Thread.join can return before the native thread disappears from /proc/self/task.
             * Keep the callers alive so the task list stays stable while checking worker names.
             */
            assertStarted();
        } finally {
            start.countDown();
            inspected.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static void assertStarted() throws IOException {
        Assert.assertEquals("controller after a GC", 1, countThreads(CONTROLLER));
        Assert.assertEquals("watcher after a GC", 1, countThreads(WATCHER));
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
