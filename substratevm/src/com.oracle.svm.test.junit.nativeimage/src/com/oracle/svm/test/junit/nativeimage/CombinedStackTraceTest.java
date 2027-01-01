/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.test.junit.nativeimage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.oracle.svm.core.stack.SubstrateStackIntrospection;
import com.oracle.svm.core.thread.JavaThreads;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.test.api.NativeImageBuildArgs;

import jdk.vm.ci.meta.ResolvedJavaMethod;

@NativeImageBuildArgs({
                "--features=com.oracle.svm.graal.hosted.DeoptimizationFeature",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.stack=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.graal=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.thread=ALL-UNNAMED",
                "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.code.stack=ALL-UNNAMED",
                "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta=ALL-UNNAMED",
})
public class CombinedStackTraceTest {

    @NeverInline("Vary the depth of the host stack independently of the guest visitor limit.")
    private static Throwable capture(int depth, int[] visited) {
        if (depth != 0) {
            return capture(depth - 1, visited);
        }
        return collect(visited);
    }

    @NeverInline("The combined walk must start at our caller.")
    private static Throwable collect(int[] visited) {
        return SubstrateStackIntrospection.tryCaptureGuestAndHostFrames(KnownIntrinsics.readCallerStackPointer(), null, _ -> {
            visited[0]++;
            return Boolean.TRUE;
        });
    }

    @Test
    public void testIndependentGuestLimit() {
        for (int depth : new int[]{0, 1, 12, 3, 90}) {
            int[] visited = {0};
            Throwable captured = capture(depth, visited);
            assertNotNull(captured);
            assertEquals(1, visited[0]);
            // Decode only after all capture calls have returned.
            StackTraceElement[] trace = captured.getStackTrace();
            for (int i = 0; i <= depth; i++) {
                assertEquals("capture", trace[i].getMethodName());
            }
            assertEquals("testIndependentGuestLimit", trace[depth + 1].getMethodName());
        }
    }

    @NeverInline("Start the filtered walk in the test method.")
    private static Throwable captureHostOnly() {
        return SubstrateStackIntrospection.tryCaptureGuestAndHostFrames(KnownIntrinsics.readCallerStackPointer(), new ResolvedJavaMethod[0], _ -> {
            throw new AssertionError("An empty filter must not match a guest frame");
        });
    }

    @Test
    public void testEmptyGuestFilterPreservesHostTrace() {
        Throwable captured = captureHostOnly();
        assertNotNull(captured);
        assertEquals("testEmptyGuestFilterPreservesHostTrace", captured.getStackTrace()[0].getMethodName());
    }

    @Test
    public void testVirtualThreadCapture() throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> {
            int[] visited = {0};
            Throwable captured = capture(3, visited);
            if (JavaThreads.isCurrentThreadVirtual()) {
                assertNull(captured);
                assertEquals(0, visited[0]);
            } else {
                // Bound virtual threads use a platform stack.
                assertNotNull(captured);
                assertEquals(1, visited[0]);
            }
        }, null);
        Thread.ofVirtual().start(task);
        task.get(30, TimeUnit.SECONDS);
    }
}
