/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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

import static junit.framework.TestCase.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.impl.Word;
import org.junit.Test;

import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.FrameInfoQueryResult;
import com.oracle.svm.core.jdk.StackTraceUtils;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.code.CodeInfoImpl;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Tests of {@link com.oracle.svm.core.jdk.StackTraceUtils}.
 */
@NativeImageBuildArgs({
                "--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.graal=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.code=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.c=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.code=ALL-UNNAMED"
})
public class StackTraceTests {

    enum Type {
        GET_CALLER_CLASS,
        GET_STACKTRACE
    }

    static class C {

        static {
            Class<?>[] classes = new SecurityManagerSubclass().getClassContext();
            assertSame(SecurityManagerSubclass.class, classes[0]);
            assertSame(C.class, classes[1]);
            assertSame(B.class, classes[2]);
            assertSame(A.class, classes[3]);
            assertSame(StackTraceTests.class, classes[4]);
            assertTrue(classes.length > 5);
        }

        public static void init() {
        }

        @NeverInline("Starting a stack walk in the caller frame.")
        public static void c(Type type) {
            if (type == Type.GET_CALLER_CLASS) {
                Class<?> callerClass = StackTraceUtils.getCallerClass(KnownIntrinsics.readCallerStackPointer(), false);
                assertSame(B.class, callerClass);
            }
            if (type == Type.GET_STACKTRACE) {
                StackTraceElement[] stackTrace = StackTraceUtils.getCurrentThreadStackTrace(true, KnownIntrinsics.readCallerStackPointer(), Word.nullPointer());
                assertTrue(stackTrace.length > 0);
                assertSame(B.class.getName(), stackTrace[0].getClassName());
                assertSame(A.class.getName(), stackTrace[1].getClassName());
                assertSame(StackTraceTests.class.getName(), stackTrace[2].getClassName());
            }
        }
    }

    static final class B {

        static {
            C.init();
        }

        public static void init() {
        }

        public static void b(Type type) {
            C.c(type);
        }
    }

    static final class A {

        static {
            B.init();
        }

        public static void init() {
        }

        public static void a(Type type) {
            B.b(type);
        }
    }

    static final class SecurityManagerSubclass extends SecurityManager {
        @Override
        @SuppressWarnings({"deprecation"}) // deprecated on JDK 17
        protected Class<?>[] getClassContext() {
            return super.getClassContext();
        }
    }

    @Test
    public void testGetClassContext() {
        A.init();
    }

    @Test
    public void testGetCallerClass() {
        A.a(Type.GET_CALLER_CLASS);
    }

    @Test
    public void testGetStacktrace() {
        A.a(Type.GET_STACKTRACE);
    }

    @Test
    @NeverInline("Keep the caller whose frame information is queried.")
    public void testFilteredFrameLookup() {
        checkCallerFrame();
    }

    @NeverInline("Read the return address of a real call in the test method.")
    private static void checkCallerFrame() {
        CodePointer ip = KnownIntrinsics.readReturnAddress();
        CodeInfo info = CodeInfoTable.lookupImageCodeInfo(ip);
        assertTrue(info.isNonNull());
        FrameInfoQueryResult filtered = CodeInfoTable.lookupCodeInfoQueryResult(info, ip, true).getFrameInfo();
        FrameInfoQueryResult ordinary = CodeInfoTable.lookupCodeInfoQueryResult(info, ip).getFrameInfo();
        assertNotNull(ordinary);
        assertEquals("testFilteredFrameLookup", ordinary.getSourceMethodName());
        if (((CodeInfoImpl) info).getFrameInfoChunkStates().isNonNull() && !ordinary.hasLocalValueInfo()) {
            assertNull(filtered);
            for (FrameInfoQueryResult frame = ordinary; frame != null; frame = frame.getCaller()) {
                assertTrue(frame.getDeoptMethodAddress().isNull());
            }
        } else {
            assertNotNull(filtered);
            assertEquals(ordinary.getSourceMethodName(), filtered.getSourceMethodName());
        }
    }

    @NeverInline("Reuse the same physical return addresses at different stack depths.")
    private static Throwable capture(int depth) {
        return depth == 0 ? new Throwable() : capture(depth - 1);
    }

    @NeverInline("Exercise a different physical call site on the virtual thread.")
    private static Throwable captureOther(int depth) {
        return depth == 0 ? new Throwable() : captureOther(depth - 1);
    }

    private static void checkDeferredBacktraces(boolean other) {
        Throwable[] traces = new Throwable[64];
        for (int i = 0; i < traces.length; i++) {
            traces[i] = other ? captureOther(i % 16) : capture(i % 16);
        }

        for (int i = 0; i < traces.length; i++) {
            StackTraceElement[] trace = traces[i].getStackTrace();
            int count = i % 16 + 1;
            for (int j = 0; j < count; j++) {
                assertEquals(other ? "captureOther" : "capture", trace[j].getMethodName());
            }
            assertEquals("checkDeferredBacktraces", trace[count].getMethodName());
        }
    }

    @Test
    public void testConcurrentDeferredBacktraces() throws Exception {
        FutureTask<Void> other = new FutureTask<>(() -> checkDeferredBacktraces(true), null);
        Thread.ofVirtual().start(other);
        checkDeferredBacktraces(false);
        other.get(30, TimeUnit.SECONDS);
    }
}
