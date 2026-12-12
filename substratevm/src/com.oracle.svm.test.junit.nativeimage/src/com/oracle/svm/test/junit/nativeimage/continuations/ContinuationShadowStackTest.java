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
 * <li>Deep recursion beyond the shadow stack of a continuation pins it on its carrier: returns,
 * exceptions, stack walks, garbage collections and a {@link StackOverflowError} across the
 * switch.</li>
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
                        "rss_kib=%d ramp_ms=%d release_ms=%d chunks_parked=%d used_parked=%d chunks_after=%d used_after=%d minted=%d mint_calls=%d%n",
                        count, shadowStackActive(), mapsBefore, mapsParked, ssMapsBefore, ssMapsParked, threadsBefore, threadsParked, rss, rampMillis, releaseMillis, chunksParked, usedParked, chunksAfter,
                        allocator != null ? allocator.getUsedSlots() : -1, allocator != null ? allocator.getMintedTokens() : -1, allocator != null ? allocator.getMintCalls() : -1);
        if (allocator != null && shadowStackActive()) {
            Assert.assertTrue("not all threads got a slot: " + usedParked, usedParked >= count);
            /* One mapping per chunk, plus the shadow stacks of new carrier threads. */
            int expectedMaps = chunksParked + (threadsParked - threadsBefore);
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

    /** Deep recursion pins the continuation; everything keeps working across the switch. */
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
        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-D" + CHILD_PROPERTY + "=" + kind);
        command.add("--run-explicit");
        command.add(ContinuationShadowStackTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();
        System.out.println("CSHSTK negative " + kind + " exit=" + exitCode + " cperr=" + output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ","));
        Assert.assertFalse("Corrupted " + kind + " was not detected:\n" + output, output.contains("CHILD SURVIVED"));
        Assert.assertTrue("Child did not fail with a control protection fault (exit code " + exitCode + "):\n" + output,
                        output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ",") && output.contains("Control protection fault"));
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

    private static boolean shadowStackActive() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("x86_Thread_features:")) {
                return List.of(line.substring(line.indexOf(':') + 1).trim().split("\\s+")).contains("shstk");
            }
        }
        return false;
    }
}
