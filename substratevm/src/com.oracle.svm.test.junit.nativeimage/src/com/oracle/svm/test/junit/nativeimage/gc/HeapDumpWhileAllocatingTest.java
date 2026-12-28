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

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

import org.graalvm.nativeimage.VMRuntime;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.shared.NeverInline;

/**
 * Dumps the heap without a GC before it while other threads allocate, so that with a concurrent GC
 * (Shenandoah, especially with {@code -XX:ShenandoahGCHeuristics=aggressive}) the dump overlaps
 * GC cycles. A heap walk during a concurrent cycle must skip dead and forwarded objects. Each dump
 * is checked to be a well-formed HPROF file down to its last record.
 */
public class HeapDumpWhileAllocatingTest {
    private static final int DUMPS = 5;

    @Test
    public void dumpFromVirtualThread() throws Exception {
        Path dir = Files.createTempDirectory("virtual-heapdump");
        Path file = dir.resolve("dump.hprof");
        try {
            FutureTask<Void> dump = new FutureTask<>(() -> {
                Thread caller = Thread.currentThread();
                Assert.assertTrue(caller.isVirtual());
                for (boolean live : new boolean[]{false, true}) {
                    VMRuntime.dumpHeap(file.toString(), live);
                    Assert.assertSame(caller, Thread.currentThread());
                    checkHprof(file);
                    Files.delete(file);
                }
                return null;
            });
            Thread.startVirtualThread(dump);
            dump.get();
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    @NeverInline("Leave the referent reachable only through the weak reference.")
    private static WeakReference<Object> newWeakReference() {
        return new WeakReference<>(new Object());
    }

    @Test
    public void liveDumpWaitsForCollection() throws Exception {
        Assume.assumeTrue("Shenandoah uses a separate GC controller", SubstrateOptions.useShenandoahGC());
        Path dir = Files.createTempDirectory("live-heapdump");
        Path file = dir.resolve("dump.hprof");
        try {
            WeakReference<Object> reference = newWeakReference();
            VMRuntime.dumpHeap(file.toString(), true);
            Assert.assertTrue("The requested collection must finish before the dump returns", reference.refersTo(null));
            checkHprof(file);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void dumpWhileAllocating() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> allocators = new ArrayList<>();
        for (int t = 0; t < 2; t++) {
            Thread thread = new Thread(() -> {
                Object[] keep = new Object[1024];
                int i = 0;
                while (!stop.get()) {
                    keep[i++ & 1023] = new byte[64 + (i & 255)];
                    if ((i & 7) == 0) {
                        keep[i & 1023] = new Object[]{keep[(i + 1) & 1023], "s" + i};
                    }
                }
            });
            thread.start();
            allocators.add(thread);
        }
        Path dir = Files.createTempDirectory("heapdump-test");
        try {
            for (int d = 0; d < DUMPS; d++) {
                Path file = dir.resolve("dump-" + d + ".hprof");
                VMRuntime.dumpHeap(file.toString(), false);
                checkHprof(file);
                Files.delete(file);
            }
        } finally {
            stop.set(true);
            for (Thread thread : allocators) {
                thread.join();
            }
            Files.deleteIfExists(dir);
        }
    }

    /** Reads the header and walks every top-level record to the end of the file. */
    private static void checkHprof(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file); DataInputStream data = new DataInputStream(new java.io.BufferedInputStream(in))) {
            byte[] magic = "JAVA PROFILE 1.0.2".getBytes(StandardCharsets.US_ASCII);
            byte[] header = new byte[magic.length + 1];
            data.readFully(header);
            for (int i = 0; i < magic.length; i++) {
                Assert.assertEquals("HPROF header of " + file, magic[i], header[i]);
            }
            Assert.assertEquals("HPROF header terminator of " + file, 0, header[magic.length]);
            int idSize = data.readInt();
            Assert.assertTrue("identifier size " + idSize, idSize == 4 || idSize == 8);
            data.readLong(); // timestamp
            int records = 0;
            int tag;
            while ((tag = data.read()) != -1) {
                data.readInt(); // time offset
                long length = Integer.toUnsignedLong(data.readInt());
                long skipped = 0;
                while (skipped < length) {
                    long n = data.skip(length - skipped);
                    if (n <= 0) {
                        Assert.fail("Truncated record with tag " + tag + " in " + file + " after " + records + " records");
                    }
                    skipped += n;
                }
                records++;
            }
            Assert.assertTrue("Too few records in " + file + ": " + records, records > 10);
        }
    }
}
