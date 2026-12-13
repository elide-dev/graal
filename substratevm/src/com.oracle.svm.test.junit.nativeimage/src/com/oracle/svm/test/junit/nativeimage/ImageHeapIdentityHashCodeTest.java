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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

import org.graalvm.nativeimage.VMRuntime;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeClassInitialization;
import org.junit.Test;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Identity hash codes of image heap objects must be the same at run time as at build time, both for
 * objects with an identity hash code slot and for strings without one, whose identity hash code is
 * derived from their value (see {@code ImageHeapValueIdentityHashCodes}). Identity-hashed
 * collections that are built at build time must keep working at run time.
 */
@NativeImageBuildArgs({
                "--features=com.oracle.svm.test.junit.nativeimage.ImageHeapIdentityHashCodeTest$TestFeature",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.identityhashcode=ALL-UNNAMED",
})
public class ImageHeapIdentityHashCodeTest {
    static final int COUNT = 64;

    /** Build-time state, assigned by {@link TestFeature}. */
    public static final class State {
        /** Strings hashed before the image builder sees them: they keep their slot. */
        static String[] early;
        static int[] earlyHashes;
        static Map<String, Integer> earlyIdentityMap;

        /**
         * Strings hashed only after the image builder has seen them (during analysis): typically
         * with a value-derived identity hash code.
         */
        static String[] late;
        static int[] lateHashes;
        static Map<String, Integer> lateIdentityMap;

        /** Strings never hashed at build time. */
        static String[] plain;
        static Map<String, Integer> plainValueMap;

        /** A string with hash code zero: its hash code cannot be used, so it keeps its slot. */
        static String empty;

        /** Objects with Object.hashCode(), hashed at build time. */
        static Object[] objects;
        static int[] objectHashes;
        static Map<Object, Integer> objectIdentityMap;
        static Map<Object, Integer> objectHashMap;
    }

    public static final class TestFeature implements Feature {
        public TestFeature() {
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, TestFeature.class, false, "org.graalvm.nativeimage.builder",
                            "com.oracle.svm.hosted", "com.oracle.svm.core.identityhashcode");
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, TestFeature.class, false, "org.graalvm.nativeimage.pointsto", "com.oracle.graal.pointsto");
        }

        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            RuntimeClassInitialization.initializeAtBuildTime(State.class);

            State.early = new String[COUNT];
            State.earlyHashes = new int[COUNT];
            State.earlyIdentityMap = new IdentityHashMap<>();
            State.late = new String[COUNT];
            State.plain = new String[COUNT];
            State.plainValueMap = new HashMap<>();
            State.objects = new Object[COUNT];
            State.objectHashes = new int[COUNT];
            State.objectIdentityMap = new IdentityHashMap<>();
            State.objectHashMap = new HashMap<>();
            for (int i = 0; i < COUNT; i++) {
                String early = "early-" + i;
                State.early[i] = early;
                State.earlyHashes[i] = System.identityHashCode(early);
                State.earlyIdentityMap.put(early, i);

                State.late[i] = "late-" + i;

                String plain = "plain-" + i;
                State.plain[i] = plain;
                State.plainValueMap.put(plain, i);

                Object object = new Object();
                State.objects[i] = object;
                State.objectHashes[i] = System.identityHashCode(object);
                State.objectIdentityMap.put(object, i);
                State.objectHashMap.put(object, i);
            }
            State.empty = new String(new char[0]);
        }

        @Override
        public void duringAnalysis(DuringAnalysisAccess a) {
            if (State.lateIdentityMap != null) {
                return;
            }
            /* By now, the image builder has seen the late strings. */
            int[] lateHashes = new int[COUNT];
            Map<String, Integer> lateIdentityMap = new IdentityHashMap<>();
            for (int i = 0; i < COUNT; i++) {
                lateHashes[i] = System.identityHashCode(State.late[i]);
                lateIdentityMap.put(State.late[i], i);
            }
            State.lateHashes = lateHashes;
            State.lateIdentityMap = lateIdentityMap;

            DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
            OtherReason reason = new OtherReason("ImageHeapIdentityHashCodeTest");
            try {
                access.rescanRoot(State.class.getDeclaredField("lateHashes"), reason);
                access.rescanRoot(State.class.getDeclaredField("lateIdentityMap"), reason);
            } catch (NoSuchFieldException e) {
                throw new AssertionError(e);
            }
            access.requireAnalysisIteration();
        }
    }

    private static boolean valueDerivedLayout() {
        return ObjectLayout.singleton().isIdentityHashFieldOptional();
    }

    private static void assertStableIdentityHashCode(Object obj, int expected) {
        assertEquals(expected, System.identityHashCode(obj));
        assertEquals(expected, obj == null ? 0 : identityHashCodeViaObject(obj));
    }

    /** {@link Object#hashCode()} on a receiver whose class does not override it. */
    private static int identityHashCodeViaObject(Object obj) {
        return obj instanceof String ? System.identityHashCode(obj) : obj.hashCode();
    }

    /** Checks that a value-derived identity hash code is the one the image builder installed. */
    private static int countValueDerived(String[] strings) {
        int count = 0;
        for (String s : strings) {
            if (IdentityHashCodeSupport.hasIdentityHashCodeFromValue(s)) {
                assertEquals(IdentityHashCodeSupport.identityHashCodeFromValueHash(s.hashCode()), System.identityHashCode(s));
                count++;
            }
        }
        return count;
    }

    @Test
    public void stringsHashedBeforeTheBuilderKeepTheirSlot() {
        for (int i = 0; i < COUNT; i++) {
            String s = State.early[i];
            assertFalse(s, IdentityHashCodeSupport.hasIdentityHashCodeFromValue(s));
            assertStableIdentityHashCode(s, State.earlyHashes[i]);
            assertEquals(Integer.valueOf(i), State.earlyIdentityMap.get(s));
            /* A string with the same value is a different key. */
            assertEquals(null, State.earlyIdentityMap.get(new String(s.toCharArray())));
        }
    }

    @Test
    public void stringsHashedAfterTheBuilderMatchTheirBuildTimeHash() {
        assertNotNull(State.lateHashes);
        for (int i = 0; i < COUNT; i++) {
            String s = State.late[i];
            assertStableIdentityHashCode(s, State.lateHashes[i]);
            assertEquals(Integer.valueOf(i), State.lateIdentityMap.get(s));
            assertEquals(null, State.lateIdentityMap.get(new String(s.toCharArray())));
        }
        int valueDerived = countValueDerived(State.late);
        if (valueDerivedLayout()) {
            /* The build-time identity map was filled using value-derived identity hash codes. */
            assertTrue("no late string has a value-derived identity hash code", valueDerived > 0);
        } else {
            assertEquals(0, valueDerived);
        }
    }

    @Test
    public void stringsNeverHashedAtBuildTime() {
        int[] hashes = new int[COUNT];
        for (int i = 0; i < COUNT; i++) {
            String s = State.plain[i];
            hashes[i] = System.identityHashCode(s);
            assertTrue(hashes[i] > 0);
            assertEquals(s.hashCode(), ("plain-" + i).hashCode());
            assertEquals(Integer.valueOf(i), State.plainValueMap.get("plain-" + i));
        }
        int valueDerived = countValueDerived(State.plain);
        if (valueDerivedLayout()) {
            assertTrue("no plain string has a value-derived identity hash code", valueDerived > 0);
        } else {
            assertEquals(0, valueDerived);
        }
        System.gc();
        Map<String, Integer> runtimeIdentityMap = new IdentityHashMap<>();
        for (int i = 0; i < COUNT; i++) {
            assertStableIdentityHashCode(State.plain[i], hashes[i]);
            runtimeIdentityMap.put(State.plain[i], i);
        }
        for (int i = 0; i < COUNT; i++) {
            assertEquals(Integer.valueOf(i), runtimeIdentityMap.get(State.plain[i]));
        }
    }

    @Test
    public void stringWithHashCodeZeroKeepsItsSlot() {
        assertEquals(0, State.empty.hashCode());
        assertFalse(IdentityHashCodeSupport.hasIdentityHashCodeFromValue(State.empty));
        int hash = System.identityHashCode(State.empty);
        System.gc();
        assertStableIdentityHashCode(State.empty, hash);
    }

    @Test
    public void objectsHashedAtBuildTime() {
        System.gc();
        for (int i = 0; i < COUNT; i++) {
            Object o = State.objects[i];
            assertFalse(IdentityHashCodeSupport.hasIdentityHashCodeFromValue(o));
            assertStableIdentityHashCode(o, State.objectHashes[i]);
            assertEquals(Integer.valueOf(i), State.objectIdentityMap.get(o));
            assertEquals(Integer.valueOf(i), State.objectHashMap.get(o));
        }
    }

    /** Walks the whole image heap, which must use the object sizes without a slot. */
    @Test
    public void heapDumpWalksTheImageHeap() throws IOException {
        Path dump = Files.createTempFile("image-heap-identity-hash", ".hprof");
        try {
            Files.delete(dump);
            VMRuntime.dumpHeap(dump.toString(), false);
            assertTrue(Files.size(dump) > 0);
        } finally {
            Files.deleteIfExists(dump);
        }
        /* The image heap is intact. */
        for (int i = 0; i < COUNT; i++) {
            assertEquals("plain-" + i, State.plain[i]);
        }
    }

    @Test
    public void runtimeObjectsAndInternedStrings() {
        String literal = "image heap identity hash literal";
        assertSame(literal, new String(literal.toCharArray()).intern());
        int literalHash = System.identityHashCode(literal);

        String runtime = new String(literal.toCharArray());
        Object object = new Object();
        int runtimeHash = System.identityHashCode(runtime);
        int objectHash = System.identityHashCode(object);
        assertFalse(IdentityHashCodeSupport.hasIdentityHashCodeFromValue(runtime));
        System.gc();
        System.gc();
        assertStableIdentityHashCode(literal, literalHash);
        assertStableIdentityHashCode(runtime, runtimeHash);
        assertStableIdentityHashCode(object, objectHash);
    }
}
