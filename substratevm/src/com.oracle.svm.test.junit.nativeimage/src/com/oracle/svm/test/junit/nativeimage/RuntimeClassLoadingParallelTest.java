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
package com.oracle.svm.test.junit.nativeimage;

import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.classfile.ClassFile.ACC_SUPER;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.classfile.attribute.InnerClassesAttribute;
import java.lang.constant.ClassDesc;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;

@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+RuntimeClassLoading",
})
public class RuntimeClassLoadingParallelTest {
    private static final String A = "parallel.generated.A";
    private static final String B = "parallel.generated.B";
    private static final int TIMEOUT_SECONDS = 30;

    private static final class ParallelLoader extends ClassLoader {
        static {
            if (!registerAsParallelCapable()) {
                throw new AssertionError("Could not register parallel class loader");
            }
        }

        final Map<String, byte[]> classes = new HashMap<>();
        final CountDownLatch arrivals;
        boolean returnNullForB;

        ParallelLoader(int parties) {
            super(RuntimeClassLoadingParallelTest.class.getClassLoader());
            arrivals = new CountDownLatch(parties);
        }

        Object lock(String name) {
            return getClassLoadingLock(name);
        }

        @Override
        public Class<?> loadClass(String name) throws ClassNotFoundException {
            if (returnNullForB && B.equals(name)) {
                return null;
            }
            return super.loadClass(name);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!classes.containsKey(name)) {
                throw new ClassNotFoundException(name);
            }
            // Both name locks must be held before either definition begins.
            rendezvous(arrivals);
            return define(name);
        }

        Class<?> define(String name) {
            byte[] bytes = classes.get(name);
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    private static final class InterruptCheckingThread extends Thread {
        InterruptCheckingThread(Runnable task) {
            super(task);
            setDaemon(true);
        }

        @Override
        public void interrupt() {
            // Monitor entry may temporarily clear the status, but restoring it is a VM operation.
            assertNotSame("VM called Thread.interrupt while holding a monitor", this, Thread.currentThread());
            super.interrupt();
        }
    }

    private static byte[] classBytes(String name, String parent) {
        return ClassFile.of().build(ClassDesc.of(name), builder -> builder.withFlags(ACC_PUBLIC | ACC_SUPER).withSuperclass(ClassDesc.of(parent)));
    }

    private static void rendezvous(CountDownLatch arrivals) {
        arrivals.countDown();
        try {
            assertTrue("Class loading did not make progress", arrivals.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static <T> T result(FutureTask<T> task) throws Exception {
        return task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    public void differentNamesLoadConcurrently() throws Exception {
        ParallelLoader loader = new ParallelLoader(2);
        assertTrue(loader.isRegisteredAsParallelCapable());
        assertNotSame(loader.lock(A), loader.lock(B));
        loader.classes.put(A, classBytes(A, "java.lang.Object"));
        loader.classes.put(B, classBytes(B, "java.lang.Object"));
        var first = new FutureTask<>(() -> Class.forName(A, false, loader));
        var second = new FutureTask<>(() -> Class.forName(B, false, loader));
        Thread.ofPlatform().daemon().start(first);
        Thread.ofVirtual().start(second);
        assertSame(result(first), loader.loadClass(A));
        assertSame(result(second), loader.loadClass(B));
    }

    @Test
    public void competingSupertypeLoadsDetectCircularityAndAllowRetry() throws Exception {
        ParallelLoader loader = new ParallelLoader(2);
        loader.classes.put(A, classBytes(A, B));
        loader.classes.put(B, classBytes(B, A));
        var first = new FutureTask<>(() -> assertThrows(ClassCircularityError.class, () -> Class.forName(A, false, loader)));
        var second = new FutureTask<>(() -> assertThrows(ClassCircularityError.class, () -> Class.forName(B, false, loader)));
        Thread.ofPlatform().daemon().start(first);
        Thread.ofVirtual().start(second);
        result(first);
        result(second);

        loader.classes.put(B, classBytes(B, "java.lang.Object"));
        assertSame(loader.loadClass(A).getSuperclass(), loader.loadClass(B));
    }

    @Test
    public void concurrentDefinitionsPublishOneClass() throws Exception {
        ParallelLoader loader = new ParallelLoader(0);
        loader.classes.put(A, classBytes(A, "java.lang.Object"));
        CountDownLatch attempts = new CountDownLatch(2);
        var first = definition(loader, attempts);
        var second = definition(loader, attempts);
        Thread.ofPlatform().daemon().start(first);
        Thread.ofVirtual().start(second);
        Class<?> a = result(first);
        Class<?> b = result(second);
        assertTrue((a == null) != (b == null));
        assertSame(a == null ? b : a, Class.forName(A, false, loader));
    }

    private static FutureTask<Class<?>> definition(ParallelLoader loader, CountDownLatch attempts) {
        return new FutureTask<>(() -> {
            rendezvous(attempts);
            try {
                return loader.define(A);
            } catch (LinkageError duplicate) {
                assertSame(LinkageError.class, duplicate.getClass());
                return null;
            }
        });
    }

    @Test
    public void missingSupertypeUsesInternalName() throws Exception {
        ParallelLoader loader = new ParallelLoader(0);
        loader.classes.put(A, classBytes(A, B));
        loader.returnNullForB = true;
        assertEquals(B.replace('.', '/'), assertThrows(NoClassDefFoundError.class, () -> loader.loadClass(A)).getMessage());
        loader.returnNullForB = false;
        NoClassDefFoundError missing = assertThrows(NoClassDefFoundError.class, () -> loader.loadClass(A));
        assertEquals(B.replace('.', '/'), missing.getMessage());
        assertTrue(missing.getCause() instanceof ClassNotFoundException);
        loader.classes.put(B, classBytes(B, "java.lang.Object"));
        assertSame(loader.loadClass(A).getSuperclass(), loader.loadClass(B));
    }

    @Test
    public void rejectInvalidLoaderResults() {
        ClassLoader loader = new ClassLoader() {
            @Override
            public Class<?> loadClass(String name) {
                return "int".equals(name) ? int.class : Object.class;
            }
        };
        assertThrows(ClassNotFoundException.class, () -> Class.forName("int", false, loader));
        assertThrows(ClassNotFoundException.class, () -> Class.forName(A, false, loader));
    }

    @Test
    public void superclassFinalityUsesClassFileFlags() throws Exception {
        ParallelLoader loader = new ParallelLoader(0);
        // Like a nested Kotlin enum with constant-specific class bodies, the InnerClasses entry
        // can say final even though the superclass itself permits subclasses.
        ClassDesc nested = ClassDesc.of(B + "$Nested");
        loader.classes.put(B, classBytes(B, "java.lang.Object"));
        loader.classes.put(B + "$Nested", ClassFile.of().build(nested, builder -> {
            builder.withFlags(ACC_PUBLIC | ACC_SUPER);
            builder.with(InnerClassesAttribute.of(InnerClassInfo.of(nested, Optional.of(ClassDesc.of(B)), Optional.of("Nested"), ACC_PUBLIC | ACC_STATIC | ACC_FINAL)));
        }));
        loader.classes.put(A, classBytes(A, B + "$Nested"));
        Class<?> superclass = loader.loadClass(B + "$Nested");
        assertTrue(Modifier.isFinal(superclass.getModifiers()));
        assertSame(superclass, loader.loadClass(A).getSuperclass());
    }

    @Test
    public void interruptedWaiterSeesPublishedClassAndKeepsInterrupt() throws Exception {
        for (boolean virtual : new boolean[]{false, true}) {
            ParallelLoader loader = new ParallelLoader(0);
            loader.classes.put(A, classBytes(A, "java.lang.Object"));
            var waiter = new FutureTask<>(() -> {
                Class<?> loaded = Class.forName(A, false, loader);
                // Checkstyle: allow Thread.isInterrupted
                assertTrue(Thread.currentThread().isInterrupted());
                // Checkstyle: disallow Thread.isInterrupted
                return loaded;
            });
            Class<?> published;
            synchronized (loader.lock(A)) {
                Thread thread = virtual ? Thread.ofVirtual().unstarted(waiter) : new InterruptCheckingThread(waiter);
                thread.start();
                long deadline = System.nanoTime() + Duration.ofSeconds(TIMEOUT_SECONDS).toNanos();
                while (thread.getState() != Thread.State.BLOCKED) {
                    assertFalse("Waiter did not block on the name lock", waiter.isDone() || System.nanoTime() - deadline >= 0);
                    Thread.sleep(1);
                }
                thread.interrupt();
                published = loader.loadClass(A);
            }
            assertSame(published, result(waiter));
        }
    }
}
