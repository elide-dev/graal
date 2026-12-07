/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright Amazon.com Inc. or its affiliates. All Rights Reserved.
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

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.graalvm.nativeimage.ProcessProperties;
import org.junit.Assert;

import com.oracle.svm.guest.staging.core.heap.GCCause;
import com.oracle.svm.guest.staging.core.heap.Heap;

/**
 * Helpers for the GC tests. Most of them need a small heap (to force frequent GCs and allocation
 * failures) and can hang or crash if a GC bug is present, so they run in a child process.
 */
public final class GCTestSupport {
    private static final String CHILD_PROPERTY = "svm.test.gc.child";
    /**
     * Generous, because -XX:+ShenandoahVerify and aggressive heuristics slow the tests down. Can be
     * lowered with {@code -Dsvm.test.gc.childTimeoutSeconds=<seconds>} to detect hangs faster.
     */
    private static final long CHILD_TIMEOUT_SECONDS = Long.getLong("svm.test.gc.childTimeoutSeconds", 600);

    private GCTestSupport() {
    }

    /**
     * Runs a test in a child process (this image, restricted to {@code testClass} with
     * {@code --run-explicit}) with the VM options of this process except for its heap size
     * options, plus {@code vmOptions}. The child must exit successfully within the timeout.
     *
     * @return {@code true} if the current process is the child for this test, which must then
     *         execute the test body, {@code false} otherwise.
     */
    public static boolean runInChild(Class<?> testClass, String testName, String... vmOptions) throws Exception {
        String id = testClass.getName() + "#" + testName;
        String child = System.getProperty(CHILD_PROPERTY);
        if (child != null) {
            if (child.equals(id)) {
                System.out.println("Running " + id + " in a child process");
                return true;
            }
            return false;
        }

        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!isHeapSizeOption(arg)) {
                command.add(arg);
            }
        }
        command.addAll(List.of(vmOptions));
        command.add("-D" + CHILD_PROPERTY + "=" + id);
        command.add("--run-explicit");
        command.add(testClass.getName());

        File output = File.createTempFile("svm-gc-test-", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start();
            boolean finished = process.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly().waitFor();
            }
            String log = tail(output);
            Assert.assertTrue("Child process did not finish within " + CHILD_TIMEOUT_SECONDS + "s (hang?): " + command + "\n" + log, finished);
            Assert.assertEquals("Child process failed: " + command + "\n" + log, 0, process.exitValue());
            Assert.assertTrue("Child process did not run the test: " + command + "\n" + log, log.contains("Running " + id + " in a child process"));
        } finally {
            Files.deleteIfExists(output.toPath());
        }
        return false;
    }

    private static boolean isHeapSizeOption(String arg) {
        return arg.startsWith("-Xmx") || arg.startsWith("-Xms") || arg.startsWith("-Xmn") || arg.startsWith("-XX:MaxHeapSize=") || arg.startsWith("-XX:MinHeapSize=") ||
                        arg.startsWith("-XX:InitialHeapSize=") || arg.startsWith("-XX:MaxNewSize=");
    }

    private static String tail(File file) throws IOException {
        String log = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        int max = 20_000;
        return log.length() <= max ? log : "...\n" + log.substring(log.length() - max);
    }

    /** Returns a deadline {@code millis} from now, for use with {@link #before}. */
    static long deadline(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    static boolean before(long deadline) {
        return System.nanoTime() - deadline < 0;
    }

    /** A small number of threads, so that the tests do not overload the machine. */
    static int threads(int max) {
        return Math.max(2, Math.min(max, Runtime.getRuntime().availableProcessors()));
    }

    static void fullGC() {
        Heap.getHeap().getGC().collect(GCCause.WhiteBoxTestFullGC);
    }

    /** A short pause between GC requests, so that back-to-back GCs do not starve other threads. */
    static void pause() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Keeps the most recent garbage reachable for a short time, so that the compiler keeps the allocations. */
    static volatile Object sink;

    /** Allocates {@code count} byte arrays of {@code size} bytes that immediately become garbage. */
    static void allocateGarbage(int count, int size) {
        for (int i = 0; i < count; i++) {
            sink = new byte[size];
        }
    }

    /** Runs {@code body} on {@code count} platform threads and rethrows the first failure. */
    static void runThreads(int count, String name, ThreadBody body) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] threads = new Thread[count];
        for (int i = 0; i < count; i++) {
            int index = i;
            threads[i] = new Thread(() -> {
                try {
                    body.run(index);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, name + "-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        rethrow(failure.get());
    }

    static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception e) {
            throw e;
        } else if (failure instanceof Error e) {
            throw e;
        } else if (failure != null) {
            throw new AssertionError(failure);
        }
    }

    @FunctionalInterface
    interface ThreadBody {
        void run(int index) throws Exception;
    }
}
