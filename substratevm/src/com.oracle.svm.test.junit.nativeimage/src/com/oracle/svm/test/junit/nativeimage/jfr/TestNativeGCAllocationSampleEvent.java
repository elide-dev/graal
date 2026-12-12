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
package com.oracle.svm.test.junit.nativeimage.jfr;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.graalvm.nativeimage.ImageInfo;
import org.junit.BeforeClass;
import org.junit.Test;

import com.oracle.svm.core.jfr.HasJfrSupport;
import com.oracle.svm.shared.NeverInline;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** Allocation sample coverage that does not depend on serial-collector TLAB internals. */
public class TestNativeGCAllocationSampleEvent {
    private static volatile Object allocated;

    @BeforeClass
    public static void checkForJFR() {
        assumeTrue("skipping JFR tests", !ImageInfo.inImageCode() || HasJfrSupport.get());
    }

    @Test
    public void instanceAndArraySamplesHaveTypesWeightsAndStacks() throws Exception {
        Path path = Files.createTempFile("allocation-samples", ".jfr");
        try {
            try (Recording recording = new Recording()) {
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace();
                recording.start();
                allocatePayloads();
                allocateArrays();
                recording.stop();
                recording.dump(path);
            }
            validateEvents(RecordingFile.readAllEvents(path));
        } finally {
            allocated = null;
            Files.deleteIfExists(path);
        }
    }

    /** The throttle caps samples near the configured rate (elide-dev/graal#323). */
    @Test
    public void samplesHonorTheThrottle() throws Exception {
        Path path = Files.createTempFile("allocation-samples-throttled", ".jfr");
        try {
            long start;
            long elapsedNanos;
            try (Recording recording = new Recording()) {
                recording.enable("jdk.ObjectAllocationSample").with("throttle", THROTTLE_PER_SECOND + "/s");
                recording.start();
                start = System.nanoTime();
                do {
                    allocatePayloads();
                    allocateArrays();
                    elapsedNanos = System.nanoTime() - start;
                } while (elapsedNanos < 1_000_000_000L);
                recording.stop();
                recording.dump(path);
            }
            long samples = RecordingFile.readAllEvents(path).stream().filter(event -> event.getEventType().getName().equals("jdk.ObjectAllocationSample")).count();
            /* The throttler can carry unused budget between windows, so allow headroom. */
            double seconds = elapsedNanos / 1e9 + 1;
            long limit = (long) (THROTTLE_PER_SECOND * seconds * 2);
            assertTrue("expected some allocation samples", samples > 0);
            assertTrue("expected at most " + limit + " throttled samples in " + elapsedNanos / 1_000_000 + " ms, got " + samples, samples <= limit);
        } finally {
            allocated = null;
            Files.deleteIfExists(path);
        }
    }

    private static final int THROTTLE_PER_SECOND = 100;

    private static void validateEvents(List<RecordedEvent> events) {
        boolean foundPayload = false;
        boolean foundArray = false;
        for (RecordedEvent event : events) {
            if (!event.getEventType().getName().equals("jdk.ObjectAllocationSample") ||
                            event.getThread().getJavaThreadId() != Thread.currentThread().threadId()) {
                continue;
            }
            String type = event.getClass("objectClass").getName();
            if (type.equals(Payload.class.getName()) || type.equals(byte[].class.getName())) {
                assertTrue("sample weight must be positive", event.getLong("weight") > 0);
                assertNotNull("allocation stack must be recorded", event.getStackTrace());
                /*
                 * Other code on this thread also allocates byte[] while the recording runs (e.g.,
                 * stopping the recording), and whether such an allocation is sampled depends on the
                 * TLAB state. So require a sample from each allocating method, not that every
                 * sample of the type comes from it.
                 */
                String allocator = type.equals(Payload.class.getName()) ? "allocatePayloads" : "allocateArrays";
                boolean fromAllocator = event.getStackTrace().getFrames().stream().anyMatch(frame -> frame.getMethod().getName().equals(allocator));
                foundPayload |= fromAllocator && type.equals(Payload.class.getName());
                foundArray |= fromAllocator && type.equals(byte[].class.getName());
            }
        }
        assertTrue("missing instance allocation samples from allocatePayloads", foundPayload);
        assertTrue("missing array allocation samples from allocateArrays", foundArray);
    }

    @NeverInline("Keep the allocating method in the recorded stack.")
    private static void allocatePayloads() {
        for (int i = 0; i < 1_000_000; i++) {
            allocated = new Payload(i);
        }
    }

    @NeverInline("Keep the allocating method in the recorded stack.")
    private static void allocateArrays() {
        for (int i = 0; i < 64; i++) {
            allocated = new byte[1024 * 1024];
        }
    }

    private static final class Payload {
        final int value;

        Payload(int value) {
            this.value = value;
        }
    }
}
