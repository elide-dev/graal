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
package com.oracle.svm.test.junit.nativeimage.continuations;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.heap.StoredContinuationAccess;
import com.oracle.svm.core.thread.ContinuationInternals;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator;
import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.core.thread.Target_jdk_internal_vm_Continuation;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.heap.StoredContinuation;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Virtual threads on continuation shadow stacks ({@code -H:CFI=HW}, see
 * {@link ContinuationShadowStack}). Runs in every image with continuations; the shadow stack
 * specific checks need an active shadow stack ({@code GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK} on a
 * CPU and kernel with user shadow stacks).
 * <ul>
 * <li>Many parked virtual threads at varying depths: the number of memory mappings stays small
 * (system property {@value #THREADS_PROPERTY}, default {@value #DEFAULT_THREADS}).</li>
 * <li>Deep recursion beyond the slot of a continuation continues on larger segments (chained):
 * returns, exceptions, stack walks, garbage collections, yields and a {@link StackOverflowError}
 * across the switches, also through three chain levels and with exhausted segments (pinned).</li>
 * <li>Slot exhaustion: starting a virtual thread fails with an {@link OutOfMemoryError}.</li>
 * <li>Negatives (child processes, active shadow stack only): a corrupted return address in frozen
 * frames and a corrupted resume token both fault.</li>
 * </ul>
 */
public class ContinuationShadowStackTest {
    static final String THREADS_PROPERTY = "svm.test.cshstk.threads";
    static final int DEFAULT_THREADS = 20000;
    private static final String CHILD_PROPERTY = "svm.test.cshstk.child";
    /** si_code SEGV_CPERR: a control protection fault raised by the shadow stack. */
    private static final int SEGV_CPERR = 10;

    @TargetClass(className = "java.lang.VirtualThread")
    static final class Target_java_lang_VirtualThread_ContinuationShadowStackTest {
        @Alias //
        Target_jdk_internal_vm_Continuation cont;
    }

    @Before
    public void setUp() {
        Assume.assumeTrue("Continuations are not supported", ContinuationSupport.isSupported());
    }

    /** Child processes only run their negative test. */
    private static boolean isChild() {
        return System.getProperty(CHILD_PROPERTY) != null;
    }

    private static Target_jdk_internal_vm_Continuation continuationOf(Thread thread) {
        Object t = thread;
        return ((Target_java_lang_VirtualThread_ContinuationShadowStackTest) t).cont;
    }

    @Test
    public void manyParkedThreads() throws Throwable {
        if (isChild()) {
            return;
        }
        int count = Integer.getInteger(THREADS_PROPERTY, DEFAULT_THREADS);
        CountDownLatch parked = new CountDownLatch(count);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger sum = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] threads = new Thread[count];
        int mapsBefore = countMaps();
        int ssMapsBefore = countShadowStackMaps();
        int threadsBefore = countThreads();
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            int depth = 10 + i % 31;
            threads[i] = Thread.ofVirtual().unstarted(() -> {
                try {
                    sum.addAndGet(parkAtDepth(depth, parked, release));
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
            threads[i].start();
        }
        Assert.assertTrue("threads did not park", parked.await(10, TimeUnit.MINUTES));
        long rampMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        int mapsParked = countMaps();
        int ssMapsParked = countShadowStackMaps();
        int threadsParked = countThreads();
        long rss = rssKiB();
        ContinuationShadowStackAllocator allocator = ContinuationShadowStack.enabled() ? ContinuationShadowStack.getAllocator() : null;
        int chunksParked = allocator != null ? allocator.getChunkCount() : -1;
        int segmentMapsParked = segmentMappings();
        long usedParked = allocator != null ? allocator.getUsedSlots() : -1;

        long releaseStart = System.nanoTime();
        release.countDown();
        for (Thread t : threads) {
            t.join();
        }
        long releaseMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseStart);
        /* A joined thread may still be unmounting from its carrier, which frees its slot. */
        for (int i = 0; i < 1000 && allocator != null && allocator.getUsedSlots() != 0; i++) {
            Thread.sleep(10);
        }
        if (failure.get() != null) {
            throw failure.get();
        }
        long expected = 0;
        for (int i = 0; i < count; i++) {
            expected += 10 + i % 31;
        }
        Assert.assertEquals(expected, sum.get());
        int chunksAfter = allocator != null ? allocator.getChunkCount() : -1;
        System.out.printf("CSHSTK threads=%d shstk=%b maps_before=%d maps_parked=%d ss_maps_before=%d ss_maps_parked=%d os_threads_before=%d os_threads_parked=%d " +
                        "segment_maps=%d rss_kib=%d ramp_ms=%d release_ms=%d chunks_parked=%d used_parked=%d chunks_after=%d used_after=%d minted=%d mint_calls=%d%n",
                        count, shadowStackActive(), mapsBefore, mapsParked, ssMapsBefore, ssMapsParked, threadsBefore, threadsParked, segmentMapsParked, rss, rampMillis, releaseMillis, chunksParked, usedParked, chunksAfter,
                        allocator != null ? allocator.getUsedSlots() : -1, allocator != null ? allocator.getMintedTokens() : -1, allocator != null ? allocator.getMintCalls() : -1);
        if (allocator != null && shadowStackActive()) {
            Assert.assertTrue("not all threads got a slot: " + usedParked, usedParked >= count);
            /*
             * One mapping per chunk of slots and large segments, one per huge segment (each carrier
             * keeps a spare one), plus the shadow stacks of new carrier threads.
             */
            int expectedMaps = chunksParked + segmentMapsParked + (threadsParked - threadsBefore);
            Assert.assertTrue("too many shadow stack mappings: " + ssMapsParked + " (before " + ssMapsBefore + ", expected at most " + expectedMaps + " more)",
                            ssMapsParked - ssMapsBefore <= expectedMaps);
            Assert.assertEquals(0, allocator.getUsedSlots());
            Assert.assertTrue("chunks not trimmed: " + chunksAfter, chunksAfter <= 4);
        }
    }

    private static int parkAtDepth(int depth, CountDownLatch parked, CountDownLatch release) throws InterruptedException {
        if (depth > 1) {
            return 1 + parkAtDepth(depth - 1, parked, release);
        }
        parked.countDown();
        release.await();
        return 1;
    }

    /** Deep recursion chains to larger segments; everything keeps working across the switch. */
    @NeverInline("Recursion depth must be real.")
    static int parkAt(int depth) {
        if (depth > 0) {
            return 1 + parkAt(depth - 1);
        }
        LockSupport.parkNanos(100_000);
        return 0;
    }

    /**
     * Parks (yields) at every recursion depth up to well beyond the slot, sequentially, so that
     * some yield hits the bound of the slot inside the yield itself (the methods that freeze the
     * frames). Their chained calls must not be frozen: chaining doYield1, whose frame is not
     * frozen, or saving the record of a method called by it, failed with "chained frame without
     * barrier" at one exact depth (112 with the default sizes in a production image).
     */
    @Test
    public void parkAtEveryDepth() throws Throwable {
        if (isChild()) {
            return;
        }
        int slotEntries = ContinuationShadowStack.enabled() ? ContinuationShadowStack.Options.ContinuationShadowStackSize.getValue() / 8 : 256;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int depth = 0; depth < slotEntries + 64; depth++) {
            int d = depth;
            Thread t = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 3; i++) {
                        Assert.assertEquals(d, parkAt(d));
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            });
            t.join();
        }
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    @Test
    public void deepRecursion() throws Throwable {
        if (isChild()) {
            return;
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            int depth = 50 + i * 400;
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    deepWork(depth);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    private static void deepWork(int depth) throws InterruptedException {
        for (int round = 0; round < 3; round++) {
            /* Returns across the switch. */
            Assert.assertEquals(depth, recurse(depth, 0));
            /* Exceptions across the switch, caught above and below it. */
            try {
                recurse(depth, 1);
                Assert.fail("no exception");
            } catch (IllegalStateException e) {
                Assert.assertEquals("bottom", e.getMessage());
                Assert.assertTrue(e.getStackTrace().length > 1);
            }
            Assert.assertEquals(depth, recurseCatching(depth, depth / 2));
            /* Stack walks and a garbage collection while deep. */
            Assert.assertTrue(recurse(depth, 2) > 0);
            /* Parking while deep (pinned, or a yield). */
            Assert.assertEquals(depth, recurse(depth, 3));
            /* Yielding works again afterwards. */
            Thread.yield();
            LockSupport.parkNanos(100_000);
        }
    }

    @NeverInline("Recursion depth must be real.")
    private static int recurse(int depth, int action) {
        if (depth > 1) {
            return 1 + recurse(depth - 1, action);
        }
        switch (action) {
            case 1:
                throw new IllegalStateException("bottom");
            case 2: {
                System.gc();
                int frames = StackWalker.getInstance().walk(s -> (int) s.count());
                Assert.assertTrue("frames " + frames, frames > 1);
                return 1;
            }
            case 3:
                LockSupport.parkNanos(100_000);
                Thread.yield();
                return 1;
            default:
                return 1;
        }
    }

    @NeverInline("Recursion depth must be real.")
    private static int recurseCatching(int depth, int catchDepth) {
        if (depth == catchDepth) {
            try {
                recurse(depth, 1);
                Assert.fail("no exception");
            } catch (IllegalStateException e) {
                return depth;
            }
        }
        return 1 + recurseCatching(depth - 1, catchDepth);
    }

    /** Recursion until the stack itself overflows, then the continuation must still work. */
    @Test
    public void stackOverflow() throws Throwable {
        if (isChild()) {
            return;
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger overflows = new AtomicInteger();
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 3; i++) {
                    try {
                        infinite(0);
                    } catch (StackOverflowError e) {
                        overflows.incrementAndGet();
                    }
                    LockSupport.parkNanos(100_000);
                    Assert.assertEquals(100, recurse(100, 0));
                }
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            }
        });
        t.join();
        if (failure.get() != null) {
            throw failure.get();
        }
        Assert.assertEquals(3, overflows.get());
    }

    @NeverInline("Recursion depth must be real.")
    private static int infinite(int depth) {
        return 1 + infinite(depth + 1);
    }

    /*
     * Negatives: run in a child process (this image, --run-explicit) that must die with a control
     * protection fault.
     */

    @Test
    public void corruptedReturnAddress() throws Exception {
        runNegative("returnAddress");
    }

    @Test
    public void corruptedToken() throws Exception {
        runNegative("token");
    }

    private static void runNegative(String kind) throws Exception {
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals(kind)) {
                negativeChild(kind);
            }
            return;
        }
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        ChildResult result = runChild(kind);
        System.out.println("CSHSTK negative " + kind + " exit=" + result.exitCode + " cperr=" + result.output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ","));
        Assert.assertFalse("Corrupted " + kind + " was not detected:\n" + result.output, result.output.contains("CHILD SURVIVED"));
        Assert.assertTrue("Child did not fail with a control protection fault (exit code " + result.exitCode + "):\n" + result.output,
                        result.output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ",") && result.output.contains("Control protection fault"));
    }

    record ChildResult(int exitCode, String output) {
    }

    /** Runs this test class in a child process (this image, --run-explicit) as {@code kind}. */
    private static ChildResult runChild(String kind, String... extraArgs) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.addAll(List.of(extraArgs));
        command.add("-D" + CHILD_PROPERTY + "=" + kind);
        command.add("--run-explicit");
        command.add(ContinuationShadowStackTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        Assert.assertTrue("child " + kind + " did not finish", process.waitFor(10, TimeUnit.MINUTES));
        return new ChildResult(process.exitValue(), output);
    }

    /**
     * Slot exhaustion: with a single shadow stack mapping (2048 slots of 1 KiB), starting more
     * virtual threads than there are free slots fails with an {@link OutOfMemoryError} in
     * {@link Thread#start} instead of running them pinned (which hangs as soon as all carriers are
     * blocked by pinned parked threads). The threads that did start complete, and their slots can be
     * used again afterwards.
     */
    @Test
    public void exhaustion() throws Exception {
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals("exhaustion")) {
                exhaustionChild();
            }
            return;
        }
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        ChildResult result = runChild("exhaustion", "-XX:ContinuationShadowStackMaxMappings=1");
        System.out.println("CSHSTK exhaustion exit=" + result.exitCode + " " + result.output.lines().filter(l -> l.contains("EXHAUSTION")).toList());
        Assert.assertTrue("child failed (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && result.output.contains("EXHAUSTION OK"));
    }

    private static void exhaustionChild() throws Exception {
        int attempts = 5000;
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger parked = new AtomicInteger();
        AtomicInteger done = new AtomicInteger();
        List<Thread> started = new ArrayList<>();
        OutOfMemoryError oome = null;
        long start = System.nanoTime();
        for (int i = 0; i < attempts && oome == null; i++) {
            Thread t = Thread.ofVirtual().unstarted(() -> {
                parked.incrementAndGet();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                done.incrementAndGet();
            });
            try {
                t.start();
                started.add(t);
            } catch (OutOfMemoryError e) {
                oome = e;
                Assert.assertEquals(Thread.State.TERMINATED, t.getState());
            }
        }
        Assert.assertNotNull("no OutOfMemoryError after " + attempts + " starts", oome);
        Assert.assertTrue(oome.getMessage(), oome.getMessage().contains("continuation shadow stacks exhausted"));
        /* Everything that started can run and park at the same time: no carrier is pinned. */
        while (parked.get() < started.size()) {
            Assert.assertTrue("started threads did not all park", System.nanoTime() - start < TimeUnit.MINUTES.toNanos(5));
            Thread.sleep(10);
        }
        release.countDown();
        for (Thread t : started) {
            t.join();
        }
        Assert.assertEquals(started.size(), done.get());
        ContinuationShadowStackAllocator allocator = ContinuationShadowStack.getAllocator();
        for (int i = 0; i < 1000 && allocator.getUsedSlots() != 0; i++) {
            Thread.sleep(10);
        }
        /* The slots are free again. */
        List<Thread> again = new ArrayList<>();
        for (int i = 0; i < started.size(); i++) {
            again.add(Thread.ofVirtual().start(done::incrementAndGet));
        }
        for (Thread t : again) {
            t.join();
        }
        Assert.assertEquals(2 * started.size(), done.get());
        System.out.println("EXHAUSTION OK started=" + started.size() + " message=" + oome.getMessage());
    }

    /*
     * Chained segments: with small segment sizes (slot 1 KiB, large 4 KiB, huge 16 KiB), deep
     * recursion crosses three chain levels: slot -> large -> huge -> the carrier's shadow stack.
     */

    private static final int KIND_SLOT = 0;
    private static final int KIND_LARGE = 1;
    private static final int KIND_HUGE = 2;
    private static final int KIND_THREAD = 3;

    private static final int ACTION_RETURN = 0;
    private static final int ACTION_THROW = 1;
    private static final int ACTION_WALK = 2;
    private static final int ACTION_PARK = 3;

    /** Shared between the deep virtual thread and the thread that checks it while it is parked. */
    static final class ChainProbe {
        /** firstLevel[n]: the first recursion level at which n methods were chained, else 0. */
        final int[] firstLevel = new int[8];
        /** The kind of the innermost segment at firstLevel[n]. */
        final int[] kindAt = new int[8];
        volatile boolean parked;
        volatile int parkedState;
        final AtomicInteger frozenParks = new AtomicInteger();
        final AtomicInteger pinnedParks = new AtomicInteger();
    }

    @NeverInline("Recursion depth must be real.")
    private static int chainRecurse(int depth, int action, ChainProbe probe, int level) {
        int state = ContinuationShadowStack.getChainState();
        int count = state >> 4;
        if (count < probe.firstLevel.length && probe.firstLevel[count] == 0) {
            probe.firstLevel[count] = level;
            probe.kindAt[count] = state & 15;
        }
        if (depth > 1) {
            return 1 + chainRecurse(depth - 1, action, probe, level + 1);
        }
        switch (action) {
            case ACTION_THROW:
                throw new IllegalStateException("bottom");
            case ACTION_WALK: {
                System.gc();
                int frames = StackWalker.getInstance().walk(st -> (int) st.count());
                Assert.assertTrue("frames " + frames + " at level " + level, frames > level);
                return 1;
            }
            case ACTION_PARK:
                probe.parkedState = state;
                probe.parked = true;
                while (probe.parked) {
                    LockSupport.park();
                }
                return 1;
            default:
                return 1;
        }
    }

    @NeverInline("Recursion depth must be real.")
    private static int chainCatching(int depth, int catchLevel, ChainProbe probe, int level) {
        if (level == catchLevel) {
            try {
                chainRecurse(depth, ACTION_THROW, probe, level);
                Assert.fail("no exception");
            } catch (IllegalStateException e) {
                Assert.assertEquals("bottom", e.getMessage());
                return depth;
            }
        }
        return 1 + chainCatching(depth - 1, catchLevel, probe, level + 1);
    }

    private static void chainWork(ChainProbe probe, int maxDepth, int expectedLevels, boolean exhausted) {
        /* Find the levels at which methods get chained. */
        Assert.assertEquals(maxDepth, chainRecurse(maxDepth, ACTION_RETURN, probe, 1));
        Assert.assertEquals(0, ContinuationShadowStack.getChainState());
        int levels = 0;
        while (levels + 1 < probe.firstLevel.length && probe.firstLevel[levels + 1] != 0) {
            levels++;
        }
        Assert.assertEquals("chain levels " + java.util.Arrays.toString(probe.firstLevel), expectedLevels, levels);
        for (int n = 1; n <= levels; n++) {
            int expectedKind = exhausted ? KIND_THREAD : n;
            Assert.assertEquals("kind of chain level " + n, expectedKind, probe.kindAt[n]);
        }
        for (int round = 0; round < 2; round++) {
            for (int n = 0; n <= levels; n++) {
                int depth = n == 0 ? 20 : probe.firstLevel[n] + 10;
                /* Returns through every barrier. */
                Assert.assertEquals(depth, chainRecurse(depth, ACTION_RETURN, probe, 1));
                /* An exception through every barrier, caught at the top. */
                try {
                    chainRecurse(depth, ACTION_THROW, probe, 1);
                    Assert.fail("no exception");
                } catch (IllegalStateException e) {
                    Assert.assertEquals("bottom", e.getMessage());
                    Assert.assertTrue(e.getStackTrace().length > 1);
                }
                /* Caught right above each barrier and on the innermost segment. */
                for (int k = 1; k <= n; k++) {
                    int catchLevel = probe.firstLevel[k] - 2;
                    Assert.assertEquals(depth, chainCatching(depth, catchLevel, probe, 1));
                }
                Assert.assertEquals(depth, chainCatching(depth, depth - 3, probe, 1));
                /* Stack walks and a garbage collection on the innermost segment. */
                Assert.assertEquals(depth, chainRecurse(depth, ACTION_WALK, probe, 1));
                /* Parking: a yield on owned segments, pinned on the carrier's shadow stack. */
                Assert.assertEquals(depth, chainRecurse(depth, ACTION_PARK, probe, 1));
                Assert.assertEquals(0, ContinuationShadowStack.getChainState());
                Thread.yield();
            }
        }
    }

    /** Runs {@link #chainWork} in a virtual thread and checks it whenever it parks. */
    private static String runChainTest(int maxDepth, int expectedLevels, boolean exhausted) throws Exception {
        ChainProbe probe = new ChainProbe();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                chainWork(probe, maxDepth, expectedLevels, exhausted);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (t.isAlive()) {
            Assert.assertTrue("timeout", System.nanoTime() < deadline);
            if (probe.parked && t.getState() == Thread.State.WAITING) {
                Target_jdk_internal_vm_Continuation cont = continuationOf(t);
                boolean frozen = ContinuationInternals.getStoredContinuation(cont) != null;
                int count = probe.parkedState >> 4;
                int kind = probe.parkedState & 15;
                if (frozen) {
                    probe.frozenParks.incrementAndGet();
                    Assert.assertEquals("frozen chain records", count, ContinuationShadowStack.getFrozenChainLength(cont));
                } else {
                    probe.pinnedParks.incrementAndGet();
                }
                if (shadowStackActive()) {
                    Assert.assertEquals("parked with chain state " + count + "/" + kind + " frozen=" + frozen, kind != KIND_THREAD, frozen);
                }
                probe.parked = false;
                LockSupport.unpark(t);
            }
            Thread.sleep(1);
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return "levels=" + java.util.Arrays.toString(probe.firstLevel) + " kinds=" + java.util.Arrays.toString(probe.kindAt) + " frozenParks=" + probe.frozenParks.get() + " pinnedParks=" +
                        probe.pinnedParks.get();
    }

    /**
     * Deep recursion through three chain levels (slot, large, huge, carrier): returns, exceptions
     * caught above every barrier, stack walks and garbage collections, and parking, which yields
     * on the continuation's own segments and pins on the carrier's shadow stack.
     */
    @Test
    public void chainedSegments() throws Exception {
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals("chain")) {
                System.out.println("CHAIN OK " + runChainTest(6000, 3, false));
            } else if (child.equals("chainExhausted")) {
                System.out.println("CHAIN OK " + runChainTest(3000, 1, true));
            }
            return;
        }
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        ChildResult result = runChild("chain", "-XX:ContinuationShadowStackLargeSize=4096", "-XX:ContinuationShadowStackHugeSize=16384");
        System.out.println("CSHSTK chain exit=" + result.exitCode + " " + result.output.lines().filter(l -> l.contains("CHAIN OK")).toList());
        Assert.assertTrue("child failed (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && result.output.contains("CHAIN OK"));
        /* Large and huge segments exhausted: chained to the carrier's shadow stack, pinned. */
        result = runChild("chainExhausted", "-XX:ContinuationShadowStackMaxMappings=1", "-XX:ContinuationShadowStackMaxHugeMappings=0");
        System.out.println("CSHSTK chainExhausted exit=" + result.exitCode + " " + result.output.lines().filter(l -> l.contains("CHAIN OK")).toList());
        Assert.assertTrue("child failed (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && result.output.contains("CHAIN OK"));
    }

    static final long[] FAT_VALUES = new long[16];
    static long fatBottomSp;
    static volatile boolean fatPark;
    static long fatBottomSsp;

    /**
     * Recursion with large frames: 16 values read before the call (the call orders the reads) are
     * live across it.
     */
    @NeverInline("Recursion depth must be real.")
    static long fatRecursion(int depth) {
        long a0 = FAT_VALUES[0] + depth;
        long a1 = FAT_VALUES[1] + depth;
        long a2 = FAT_VALUES[2] + depth;
        long a3 = FAT_VALUES[3] + depth;
        long a4 = FAT_VALUES[4] + depth;
        long a5 = FAT_VALUES[5] + depth;
        long a6 = FAT_VALUES[6] + depth;
        long a7 = FAT_VALUES[7] + depth;
        long a8 = FAT_VALUES[8] + depth;
        long a9 = FAT_VALUES[9] + depth;
        long a10 = FAT_VALUES[10] + depth;
        long a11 = FAT_VALUES[11] + depth;
        long a12 = FAT_VALUES[12] + depth;
        long a13 = FAT_VALUES[13] + depth;
        long a14 = FAT_VALUES[14] + depth;
        long a15 = FAT_VALUES[15] + depth;
        long r;
        if (depth > 0) {
            r = fatRecursion(depth - 1);
        } else {
            fatBottomSp = KnownIntrinsics.readStackPointer().rawValue();
            fatBottomSsp = ContinuationShadowStack.readShadowStackPointerForTesting();
            if (fatPark) {
                /* Yields with bound records and chain records in the frozen frames. */
                LockSupport.parkNanos(10_000);
            }
            r = 0;
        }
        return r + a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7 + a8 + a9 + a10 + a11 + a12 + a13 + a14 + a15;
    }

    /** Recursion with the smallest frames (16 bytes of stack per shadow stack entry). */
    @NeverInline("Recursion depth must be real.")
    static int thinRecursion(int depth) {
        return depth > 0 ? thinRecursion(depth - 1) + 1 : 0;
    }

    /**
     * The stack overflow slow path lowers the boundary of a segment when frames were larger than
     * the minimum. That lower boundary only holds for the method that hit it and its callees:
     * once they returned, recursion with small frames from a caller must hit the boundary before
     * it gets into the reserve. With the lower boundary kept, small frames went below the slot
     * (into the neighboring slots) before they hit it; the canary checks the reserve at every slow
     * path.
     */
    @Test
    public void boundRestoredAfterReturn() throws Exception {
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals("fatThenThin")) {
                int slotEntries = ContinuationShadowStack.Options.ContinuationShadowStackSize.getValue() / 8;
                AtomicReference<Throwable> failure = new AtomicReference<>();
                Thread t = Thread.ofVirtual().start(() -> {
                    try {
                        for (int i = 0; i < 4; i++) {
                            fatPark = i >= 2;
                            for (int depth = 0; depth < slotEntries + 16; depth += 3) {
                                fatRecursion(depth);
                                if (i == 0 && depth == 30) {
                                    long sp = KnownIntrinsics.readStackPointer().rawValue();
                                    long ssp = ContinuationShadowStack.readShadowStackPointerForTesting();
                                    System.out.println("FAT stack bytes per entry " + (sp - fatBottomSp) / Math.max(1, (ssp - fatBottomSsp) / 8));
                                }
                            }
                            /*
                             * Deep enough to reach a boundary that was lowered by up to 10 times
                             * the slot (large frames) and kept: small frames then pass the slot.
                             */
                            Assert.assertEquals(16 * slotEntries, thinRecursion(16 * slotEntries));
                        }
                    } catch (Throwable e) {
                        failure.set(e);
                    }
                });
                try {
                    t.join();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                if (failure.get() != null) {
                    throw new AssertionError(failure.get());
                }
                System.out.println("BOUND OK");
            }
            return;
        }
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        int reserve = ContinuationShadowStack.Options.ContinuationShadowStackReserve.getValue();
        ChildResult result = runChild("fatThenThin", "-XX:ContinuationShadowStackCheckReserve=" + reserve);
        System.out.println("CSHSTK fatThenThin exit=" + result.exitCode + " " +
                        result.output.lines().filter(l -> l.contains("BOUND OK") || l.contains("FAT stack") || l.contains("reserve violated: shadow stack pointer")).toList());
        Assert.assertTrue("child failed (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && result.output.contains("BOUND OK"));
    }

    /*
     * Audit of the reserve (see docs/CFI.md): code that does not check the stack overflow boundary
     * must fit into the reserve at the bottom of a segment. Each action runs in a virtual thread on
     * a fresh slot (zero when mapped; earlier slots stay in use), and the deepest entry written to
     * the slot is found afterwards (a watermark).
     */

    static volatile boolean hammering;
    static volatile long sink;

    @NeverInline("Recursion depth must be real.")
    static int auditRecurse(int depth) {
        if (depth > 0) {
            return 1 + auditRecurse(depth - 1);
        }
        return 0;
    }

    @NeverInline("Recursion depth must be real.")
    static int auditThrow(int depth) {
        if (depth > 0) {
            return 1 + auditThrow(depth - 1);
        }
        throw new IllegalStateException("audit");
    }

    @NeverInline("A frame of its own, the base of the measurement.")
    static long auditCall(Runnable action) {
        long ssp = ContinuationShadowStack.readShadowStackPointerForTesting();
        action.run();
        return ssp;
    }

    static void spin(long millis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        long x = 0;
        while (System.nanoTime() < end) {
            x += x * 31 + 7;
        }
        sink = x;
    }

    /**
     * Runs {@code action} in a new virtual thread on a fresh slot, and returns the result line. The
     * virtual thread stays parked in {@code keep}, so that its slot is not reused.
     */
    static String audit(String name, Runnable action, List<Thread> keep, CountDownLatch release) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            AtomicReference<String> result = new AtomicReference<>();
            CountDownLatch measured = new CountDownLatch(1);
            Thread t = Thread.ofVirtual().start(() -> {
                try {
                    ContinuationShadowStackAllocator.Slot slot = ContinuationShadowStack.getSlot(continuationOf(Thread.currentThread()));
                    long bottom = slot == null ? 0 : slot.getBottom();
                    long top = slot == null ? 0 : slot.getTop();
                    long ssp = ContinuationShadowStack.readShadowStackPointerForTesting();
                    long before = ContinuationShadowStack.lowestWrittenForTesting(bottom, top);
                    if (bottom == 0 || before < ssp - 64) {
                        /* Not fresh (or not on a slot): try another slot. */
                        result.set(null);
                    } else {
                        long base = auditCall(action);
                        long after = ContinuationShadowStack.lowestWrittenForTesting(bottom, top);
                        result.set(String.format("RESERVE action=%s entries=%d bytes=%d margin=%d", name, (base - after) / 8, base - after, after - bottom));
                    }
                } catch (Throwable e) {
                    e.printStackTrace(System.out);
                    result.set("RESERVE action=" + name + " failed=" + e);
                } finally {
                    measured.countDown();
                }
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            keep.add(t);
            measured.await();
            if (result.get() != null) {
                return result.get();
            }
        }
        return "RESERVE action=" + name + " failed=no fresh slot";
    }

    static void runReserveAudit() throws Exception {
        List<Thread> keep = new ArrayList<>();
        CountDownLatch release = new CountDownLatch(1);
        List<String> lines = new ArrayList<>();
        int reserve = ContinuationShadowStack.Options.ContinuationShadowStackReserve.getValue();
        int slotSize = ContinuationShadowStack.Options.ContinuationShadowStackSize.getValue();
        lines.add(audit("baseline", () -> {
        }, keep, release));
        lines.add(audit("nativeNoTransition", () -> {
            /* clock_gettime, memmove: native calls without a thread state transition. */
            long x = 0;
            byte[] a = new byte[1 << 16];
            byte[] b = new byte[1 << 16];
            for (int i = 0; i < 1000; i++) {
                x += System.nanoTime() + System.currentTimeMillis();
                System.arraycopy(a, 0, b, 1, a.length - 1);
            }
            sink = x;
        }, keep, release));
        lines.add(audit("exception", () -> {
            try {
                throw new IllegalStateException("audit");
            } catch (IllegalStateException e) {
                sink = e.getStackTrace().length;
            }
        }, keep, release));
        /* Safepoint slow paths: another thread collects garbage while this one spins. */
        hammering = true;
        Thread hammer = new Thread(() -> {
            while (hammering) {
                System.gc();
                LockSupport.parkNanos(200_000);
            }
        });
        hammer.start();
        lines.add(audit("safepointSlowPath", () -> spin(300), keep, release));
        /* Stack overflow slow path at the bound of the slot: recursion chains to a large segment. */
        lines.add(audit("stackLimitSlowPathWithSafepoints", () -> {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000);
            while (System.nanoTime() < end) {
                auditRecurse(slotSize / 8 + 50);
            }
        }, keep, release));
        hammering = false;
        hammer.join();
        lines.add(audit("stackLimitSlowPath", () -> auditRecurse(slotSize / 8 + 50), keep, release));
        /* Exceptions thrown at every depth up to the bound: creation and dispatch at the bound. */
        lines.add(audit("exceptionAtBound", () -> {
            for (int d = 0; d < slotSize / 8 + 16; d++) {
                try {
                    sink += auditThrow(d);
                } catch (IllegalStateException e) {
                    sink += d;
                }
            }
        }, keep, release));
        /* The SIGPROF handler of JFR sampling, also at the bound. */
        /* JFR recordings cannot be started on a virtual thread. */
        jdk.jfr.Recording recording = new jdk.jfr.Recording();
        recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1));
        recording.start();
        lines.add(audit("sigprofSampling", () -> {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000);
            while (System.nanoTime() < end) {
                auditRecurse(slotSize / 8 + 50);
            }
        }, keep, release));
        recording.stop();
        recording.close();
        release.countDown();
        for (Thread t : keep) {
            t.join();
        }
        for (String line : lines) {
            System.out.println(line + " reserve=" + reserve);
        }
    }

    /** A segmentation fault on a slot: the crash report runs on the shadow stack of the thread. */
    static void fatalOnSlot() throws Exception {
        Thread t = Thread.ofVirtual().start(() -> {
            System.out.println("FATAL on slot " + (ContinuationShadowStack.getCurrentSegmentBottomForTesting() != 0));
            System.out.flush();
            Pointer address = org.graalvm.word.WordFactory.pointer(8L);
            address.writeLong(0, 42L);
        });
        t.join();
        System.out.println("FATAL not reached");
    }

    /**
     * Measures how deep code without stack overflow checks goes on a slot (see docs/CFI.md), and
     * checks that it fits into the reserve. A segmentation fault on a slot prints the full crash
     * report (from the shadow stack of the thread).
     */
    @Test
    public void reserveAudit() throws Exception {
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals("reserveAudit")) {
                runReserveAudit();
            } else if (child.equals("fatalOnSlot")) {
                fatalOnSlot();
            }
            return;
        }
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        ChildResult result = runChild("reserveAudit");
        List<String> lines = result.output.lines().filter(l -> l.contains("RESERVE action=")).map(l -> l.substring(l.indexOf("RESERVE action="))).toList();
        lines.forEach(l -> System.out.println("CSHSTK " + l));
        Assert.assertTrue("child failed (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && lines.size() == 8);
        for (String line : lines) {
            Assert.assertFalse(line, line.contains("failed="));
            long margin = Long.parseLong(line.replaceAll(".* margin=(-?[0-9]+).*", "$1"));
            Assert.assertTrue("wrote below the slot: " + line, margin >= 0);
        }
        result = runChild("fatalOnSlot");
        boolean report = result.output.contains("Segfault detected") && result.output.contains("Stacktrace for the failing thread");
        System.out.println("CSHSTK fatalOnSlot exit=" + result.exitCode + " report=" + report + " onSlot=" + result.output.contains("FATAL on slot true"));
        Assert.assertTrue(result.output, result.output.contains("FATAL on slot true") && !result.output.contains("FATAL not reached"));
        Assert.assertTrue(result.output, report && result.output.contains("fatalOnSlot"));
        Assert.assertFalse("crash report faulted: " + result.output, result.output.contains("si_code: 10,"));
    }

    /**
     * The debug canary (-XX:ContinuationShadowStackCheckReserve, off by default): with a tiny
     * reserve, checked code legitimately runs below the reserve that the canary verifies, so it
     * must fail fatally; with the real reserve, deep recursion through chained segments, safepoints
     * and JFR sampling must not trigger it, and the reserve audit must stay within 256 bytes of the
     * top of the reserve.
     */
    @Test
    public void reserveCanary() throws Exception {
        if (System.getProperty(CHILD_PROPERTY) != null) {
            return;
        }
        Assert.assertEquals("off by default", 0, (int) ContinuationShadowStack.Options.ContinuationShadowStackCheckReserve.getValue());
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActive());
        int defaultReserve = ContinuationShadowStack.Options.ContinuationShadowStackReserve.getValue();
        ChildResult result = runChild("chain", "-XX:ContinuationShadowStackLargeSize=4096", "-XX:ContinuationShadowStackHugeSize=16384", "-XX:ContinuationShadowStackReserve=64",
                        "-XX:ContinuationShadowStackCheckReserve=" + defaultReserve);
        boolean fired = result.output.contains("Continuation shadow stack reserve violated");
        System.out.println("CSHSTK canary tiny reserve exit=" + result.exitCode + " fired=" + fired + " " +
                        result.output.lines().filter(l -> l.contains("reserve violated: shadow stack pointer")).findFirst().orElse(""));
        Assert.assertTrue("canary did not fire (exit code " + result.exitCode + "):\n" + result.output, fired && result.exitCode != 0 && !result.output.contains("CHAIN OK"));
        result = runChild("chain", "-XX:ContinuationShadowStackLargeSize=4096", "-XX:ContinuationShadowStackHugeSize=16384", "-XX:ContinuationShadowStackCheckReserve=" + defaultReserve);
        System.out.println("CSHSTK canary chain exit=" + result.exitCode + " " + result.output.lines().filter(l -> l.contains("CHAIN OK")).toList());
        Assert.assertTrue("canary fired (exit code " + result.exitCode + "):\n" + result.output, result.exitCode == 0 && result.output.contains("CHAIN OK"));
        /*
         * Not the full reserve: checked code that unchecked code calls at the bound (the
         * allocation in the stack walk of fillInStackTrace, see exceptionAtBound) legitimately
         * runs in the reserve, and chains from there if needed.
         */
        int reserve = ContinuationShadowStack.Options.ContinuationShadowStackReserve.getValue();
        result = runChild("reserveAudit", "-XX:ContinuationShadowStackCheckReserve=" + Math.max(64, reserve - 256));
        System.out.println("CSHSTK canary reserveAudit exit=" + result.exitCode + " lines=" + result.output.lines().filter(l -> l.contains("RESERVE action=")).count());
        Assert.assertTrue("canary fired (exit code " + result.exitCode + "):\n" + result.output,
                        result.exitCode == 0 && !result.output.contains("reserve violated") && result.output.lines().filter(l -> l.contains("RESERVE action=")).count() == 8);
    }

    static final class Victim {
        volatile long returnAddressOffset;
        volatile long returnAddress;
        volatile long otherReturnAddress;
        volatile boolean parked;
    }

    private static void negativeChild(String kind) throws Exception {
        Victim victim = new Victim();
        Thread t = Thread.ofVirtual().start(() -> {
            victimCaller(victim, false);
            victimCaller(victim, true);
            System.out.println("CHILD SURVIVED");
            System.out.flush();
        });
        while (!victim.parked || t.getState() != Thread.State.WAITING) {
            Thread.sleep(10);
        }
        Target_jdk_internal_vm_Continuation cont = continuationOf(t);
        if (kind.equals("returnAddress")) {
            Assert.assertTrue("return address not found in the frozen frames", corruptReturnAddress(ContinuationInternals.getStoredContinuation(cont), victim.returnAddressOffset,
                            victim.returnAddress, victim.otherReturnAddress));
        } else {
            ContinuationShadowStackAllocator.Slot slot = ContinuationShadowStack.getSlot(cont);
            Assert.assertNotNull("no slot", slot);
            Assert.assertTrue(slot.getFrozenToken() != 0);
            /* An entry of the frozen frames, not a token. */
            slot.setFrozenToken(slot.getFrozenToken() + 8);
        }
        LockSupport.unpark(t);
        t.join();
        System.out.println("CHILD SURVIVED");
    }

    @Uninterruptible(reason = "The stored continuation must not move.")
    private static boolean corruptReturnAddress(StoredContinuation stored, long offset, long expected, long replacement) {
        Pointer slot = StoredContinuationAccess.getFramesEnd(stored).subtract((int) offset);
        if (slot.readLong(0) != expected) {
            return false;
        }
        slot.writeLong(0, replacement);
        return true;
    }

    @NeverInline("Two call sites with different return addresses.")
    private static void victimCaller(Victim victim, boolean park) {
        if (park) {
            victimMethod(victim, true);
        } else {
            victimMethod(victim, false);
        }
    }

    @NeverInline("Needs its own frame and return address.")
    private static void victimMethod(Victim victim, boolean park) {
        Pointer callerSp = KnownIntrinsics.readCallerStackPointer();
        CodePointer returnAddress = KnownIntrinsics.readReturnAddress();
        if (!park) {
            victim.otherReturnAddress = returnAddress.rawValue();
            return;
        }
        Pointer baseSp = ContinuationInternals.getBaseSP(continuationOf(Thread.currentThread()));
        /* The return address slot is right below the caller's stack pointer. */
        victim.returnAddressOffset = baseSp.subtract(callerSp).rawValue() + 8;
        victim.returnAddress = returnAddress.rawValue();
        victim.parked = true;
        LockSupport.park();
    }

    private static int countMaps() throws IOException {
        return Files.readAllLines(Path.of("/proc/self/maps")).size();
    }

    /** Counts the shadow stack mappings (flag {@code ss} in smaps): chunks and thread stacks. */
    private static int countShadowStackMaps() throws IOException {
        int count = 0;
        for (String line : Files.readAllLines(Path.of("/proc/self/smaps"))) {
            if (line.startsWith("VmFlags:") && (" " + line.substring("VmFlags:".length()) + " ").contains(" ss ")) {
                count++;
            }
        }
        return count;
    }

    private static int countThreads() throws IOException {
        try (var tasks = Files.list(Path.of("/proc/self/task"))) {
            return (int) tasks.count();
        }
    }

    private static long rssKiB() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("VmRSS:")) {
                return Long.parseLong(line.substring(6).trim().split("\\s+")[0]);
            }
        }
        return -1;
    }

    /** The mappings of large and huge segments. */
    private static int segmentMappings() {
        ContinuationShadowStackAllocator large = ContinuationShadowStack.getLargeAllocator();
        ContinuationShadowStackAllocator huge = ContinuationShadowStack.getHugeAllocator();
        return (large != null ? large.getChunkCount() : 0) + (huge != null ? huge.getChunkCount() : 0);
    }

    private static boolean shadowStackActive() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("x86_Thread_features:")) {
                return List.of(line.substring(line.indexOf(':') + 1).trim().split("\\s+")).contains("shstk");
            }
        }
        return false;
    }
}
