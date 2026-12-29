/*
 * Copyright (c) 2022, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.api.dsl.test;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.Node;

@DisableStateBitWidthModfication
public class SuppressWarningTest {

    @SuppressWarnings({"unused", "truffle-inlining"})
    public abstract static class DeprecatedTestNode extends Node {

        abstract int execute(int v);

        /*
         * Suppress deprecated warning with deprecated.
         */
        @SuppressWarnings("deprecated")
        @Specialization(guards = {"deprecatedGuard(v)", "v == 0"})
        int s0(int v) {
            return v;
        }

        /*
         * Suppress deprecated warning with all.
         */
        @SuppressWarnings("all")
        @Specialization(guards = {"deprecatedGuard(v)", "v == 1"})
        int s1(int v) {
            return v;
        }

        @Specialization
        int s2(int v) {
            return v;
        }

        @Deprecated
        static boolean deprecatedGuard(int v) {
            return true;
        }

    }

    @SuppressWarnings({"unused", "truffle-inlining"})
    public abstract static class DeprecationTestNode extends Node {

        abstract int execute(int v);

        /*
         * Suppress deprecation warning with "deprecation".
         */
        @SuppressWarnings("deprecation")
        @Specialization(guards = {"deprecatedGuard(v)", "v == 0"})
        int s0(int v) {
            return v;
        }

        /*
         * Suppress deprecation warning with "all".
         */
        @SuppressWarnings("all")
        @Specialization(guards = {"deprecatedGuard(v)", "v == 1"})
        int s1(int v) {
            return v;
        }

        @Specialization
        int s2(int v) {
            return v;
        }

        @Deprecated
        static boolean deprecatedGuard(int v) {
            return true;
        }

    }

    @Deprecated(since = "25.7", forRemoval = true)
    public static final class RemovalType {
        final int value;

        public RemovalType(int value) {
            this.value = value;
        }
    }

    @SuppressWarnings({"unused", "truffle-inlining", "removal"})
    public abstract static class RemovalTypeTestNode extends Node {

        abstract Object execute(Object v);

        @Specialization
        RemovalType doRemoval(RemovalType v) {
            return v;
        }

        @Specialization
        int doRemovalArray(RemovalType[] v) {
            return v.length;
        }

        @Specialization
        int doPrimitive(int v) {
            return v + 1;
        }

        @Specialization
        String doGeneric(Object v) {
            return String.valueOf(v);
        }
    }

    @SuppressWarnings({"unused", "truffle-inlining", "truffle-neverdefault"})
    public abstract static class RemovalMethodTestNode extends Node {

        abstract int execute(int v);

        @SuppressWarnings("removal")
        @Specialization(guards = {"removalGuard(v)", "v == 0"})
        int s0(int v, @SuppressWarnings("removal") @Cached("removalBias(v)") int bias) {
            return v + bias;
        }

        @Deprecated(since = "25.7", forRemoval = true)
        @Specialization(guards = "v == 1")
        int s1(int v) {
            return v + 10;
        }

        @Specialization
        int s2(int v) {
            return v;
        }

        @Deprecated(since = "25.7", forRemoval = true)
        static boolean removalGuard(int v) {
            return v >= 0;
        }

        @Deprecated(since = "25.7", forRemoval = true)
        static int removalBias(int v) {
            return v + 42;
        }
    }

    @Test
    @SuppressWarnings("removal")
    public void testForRemovalSuppressWarnings() {
        RemovalTypeTestNode typeNode = SuppressWarningTestFactory.RemovalTypeTestNodeGen.create();
        RemovalType sample = new RemovalType(7);
        assertEquals(sample, typeNode.execute(sample));
        assertEquals(2, typeNode.execute(new RemovalType[]{sample, sample}));
        assertEquals(6, typeNode.execute(5));
        assertEquals("ok", typeNode.execute("ok"));

        RemovalMethodTestNode methodNode = SuppressWarningTestFactory.RemovalMethodTestNodeGen.create();
        assertEquals(42, methodNode.execute(0));
        assertEquals(11, methodNode.execute(1));
        assertEquals(3, methodNode.execute(3));

        RemovalTypeStandaloneNode standaloneTypeNode = RemovalTypeStandaloneNodeGen.create();
        assertEquals(sample, standaloneTypeNode.execute(sample));
        assertEquals(10, standaloneTypeNode.execute(9));

        RemovalMethodStandaloneNode standaloneMethodNode = RemovalMethodStandaloneNodeGen.create();
        assertEquals(42, standaloneMethodNode.execute(0));
        assertEquals(5, standaloneMethodNode.execute(5));
    }

}

@SuppressWarnings({"unused", "truffle-inlining", "removal"})
abstract class RemovalTypeStandaloneNode extends Node {

    abstract Object execute(Object v);

    @Specialization
    SuppressWarningTest.RemovalType doRemoval(SuppressWarningTest.RemovalType v) {
        return v;
    }

    @Specialization
    int doPrimitive(int v) {
        return v + 1;
    }
}

@SuppressWarnings({"unused", "truffle-inlining", "truffle-neverdefault"})
abstract class RemovalMethodStandaloneNode extends Node {

    abstract int execute(int v);

    @SuppressWarnings("removal")
    @Specialization(guards = {"removalGuard(v)", "v == 0"})
    int doGuarded(int v) {
        return v + 42;
    }

    @Specialization
    int doFallback(int v) {
        return v;
    }

    @Deprecated(since = "25.7", forRemoval = true)
    static boolean removalGuard(int v) {
        return v >= 0;
    }
}
