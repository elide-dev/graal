/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.sl.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import java.util.concurrent.atomic.AtomicBoolean;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.utilities.TruffleWeakReference;

/** Exercises compiled guest code and weak references across Shenandoah collections. */
public class SLShenandoahCompilationTest extends AbstractSLTest {
    private static final Object INTERPRETED = new Object();

    private static final class Referent {
        final int value;

        Referent(int value) {
            this.value = value;
        }
    }

    private static final class WeakReferenceRootNode extends RootNode {
        @CompilerDirectives.CompilationFinal private final TruffleWeakReference<Referent> reference;

        WeakReferenceRootNode(Referent referent) {
            super(null);
            reference = new TruffleWeakReference<>(referent);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            Referent referent = reference.get();
            CompilerAsserts.partialEvaluationConstant(referent);
            return CompilerDirectives.inCompiledCode() ? referent : INTERPRETED;
        }
    }

    private static Object callCompiled(CallTarget target) {
        for (int attempt = 0; attempt < 10; attempt++) {
            Object result = target.call();
            if (result != INTERPRETED) {
                return result;
            }
        }
        fail("Weak reference root did not execute compiled code");
        return null;
    }

    private static WeakReferenceRootNode compileWithLiveReferent() {
        Referent referent = new Referent(0x452);
        WeakReferenceRootNode root = new WeakReferenceRootNode(referent);
        assertSame(referent, callCompiled(root.getCallTarget()));
        return root;
    }

    private static WeakReferenceRootNode newWeaklyReachableRoot(int value) {
        return new WeakReferenceRootNode(new Referent(value));
    }

    @Test
    public void compilationFinalWeakReferenceSurvivesCollections() throws InterruptedException {
        Assume.assumeTrue(Boolean.getBoolean("com.oracle.truffle.sl.test.shenandoah"));
        assertEquals("runtime", System.getProperty("org.graalvm.nativeimage.imagecode"));
        Context.Builder builder = newContextBuilder();
        builder.option("engine.CompilationFailureAction", "Throw");
        builder.option("engine.BackgroundCompilation", "false");
        builder.option("engine.CompileImmediately", "true");
        try (Context context = builder.build()) {
            context.enter();
            try {
                WeakReferenceRootNode root = compileWithLiveReferent();
                for (int collection = 0; collection < 8; collection++) {
                    System.gc();
                    Object result = callCompiled(root.getCallTarget());
                    if (result != null) {
                        assertEquals(0x452, ((Referent) result).value);
                    }
                }

                AtomicBoolean collecting = new AtomicBoolean(true);
                Thread collector = new Thread(() -> {
                    for (int collection = 0; collection < 24 && collecting.get(); collection++) {
                        System.gc();
                    }
                }, "weak-reference-compile-gc");
                collector.setDaemon(true);
                collector.start();
                try {
                    for (int iteration = 0; iteration < 8; iteration++) {
                        int expected = 0x452 + iteration;
                        WeakReferenceRootNode weakRoot = newWeaklyReachableRoot(expected);
                        Object result = callCompiled(weakRoot.getCallTarget());
                        if (result != null) {
                            assertEquals(expected, ((Referent) result).value);
                        }
                    }
                } finally {
                    collecting.set(false);
                    collector.join();
                }
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void compiledCodeSurvivesCollections() {
        Assume.assumeTrue(Boolean.getBoolean("com.oracle.truffle.sl.test.shenandoah"));
        assertEquals("runtime", System.getProperty("org.graalvm.nativeimage.imagecode"));
        for (int iteration = 0; iteration < 4; iteration++) {
            try (Context context = newContextBuilder().build()) {
                context.eval("sl", "function fac(n) { if (n <= 1) { return 1; } return n * fac(n - 1); }");
                ProxyExecutable collectNow = arguments -> {
                    System.gc();
                    return 1;
                };
                context.eval("sl", "function facGC(n, collect) { if (n <= 1) { return collect(); } return n * facGC(n - 1, collect); }");
                Value collectingFactorial = context.getBindings("sl").getMember("facGC");
                assertEquals(120, collectingFactorial.execute(5, collectNow).asInt());
                Value factorial = context.getBindings("sl").getMember("fac");
                assertEquals(3628800, factorial.execute(10).asInt());
                for (int collection = 0; collection < 4; collection++) {
                    System.gc();
                    assertEquals(3628800, factorial.execute(10).asInt());
                }
            }
            System.gc();
        }
    }
}
