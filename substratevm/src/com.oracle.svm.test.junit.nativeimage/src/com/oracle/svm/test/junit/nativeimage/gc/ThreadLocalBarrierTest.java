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

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.IsolateThread;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;

/**
 * Regression test for GC barriers on object-typed VM thread locals, which live outside the heap: a
 * card barrier for a volatile store into such a thread local marked a card for a non-heap address
 * and crashed. A thread stores fresh objects into a thread local while GCs run and reads them back.
 */
public class ThreadLocalBarrierTest {
    /** Initialized at image build time, because thread locals must be created at build time. */
    static final class ThreadLocals {
        static final FastThreadLocalObject<Object> OBJECT = FastThreadLocalFactory.createObject(Object.class, "ThreadLocalBarrierTest.OBJECT");
    }

    @Test
    public void objectThreadLocalStores() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "objectThreadLocalStores", "-Xmx64m")) {
            return;
        }
        IsolateThread thread = CurrentIsolate.getCurrentThread();
        Object[] keep = new Object[16];
        for (int i = 0; i < 200_000; i++) {
            Object value = new byte[256];
            keep[i & 15] = value;
            ThreadLocals.OBJECT.setVolatile(thread, value);
            Assert.assertSame(value, ThreadLocals.OBJECT.get(thread));
            if ((i & 4095) == 0) {
                ThreadLocals.OBJECT.set(thread, value);
                GCTestSupport.fullGC();
                Assert.assertSame("thread local lost its value in a GC", value, ThreadLocals.OBJECT.get(thread));
            }
        }
        ThreadLocals.OBJECT.set(thread, null);
    }
}
