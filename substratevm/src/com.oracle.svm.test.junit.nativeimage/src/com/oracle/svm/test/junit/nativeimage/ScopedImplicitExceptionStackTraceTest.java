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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Tests that {@code -H:ReduceImplicitExceptionStackTraceInformationIncludes} and
 * {@code -H:ReduceImplicitExceptionStackTraceInformationExcludes} scope the implicit exception
 * metadata reduction to the compilation units whose declaring class they select, and that all other
 * compilation units keep the precise exception message and the inlined frames.
 */
@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:-ReduceImplicitExceptionStackTraceInformation",
                "-H:ReduceImplicitExceptionStackTraceInformationIncludes=com.oracle.svm.test.junit.nativeimage.ScopedImplicitExceptionStackTraceTest$Reduced,*ImplicitExceptionTargetGen",
                "-H:ReduceImplicitExceptionStackTraceInformationExcludes=com.oracle.svm.test.junit.nativeimage.ScopedImplicitExceptionStackTraceTest$ReducedButExcluded",
                "-H:-UnlockExperimentalVMOptions",
})
public class ScopedImplicitExceptionStackTraceTest {

    static final String IMPRECISE_MESSAGE_PREFIX = "Stack trace is imprecise";

    @FunctionalInterface
    interface ArrayLoad {
        int load(int[] array, int index);
    }

    static final class Inlined {
        @AlwaysInline("The scope is decided by the compilation unit the access is inlined into.")
        static int load(int[] array, int index) {
            return array[index];
        }
    }

    static final class Reduced {
        @NeverInline("Separate compilation unit, selected by the includes.")
        static int load(int[] array, int index) {
            return Inlined.load(array, index);
        }
    }

    /** Matched by the includes, but the excludes take precedence. */
    static final class ReducedButExcluded {
        @NeverInline("Separate compilation unit, selected by the includes and the excludes.")
        static int load(int[] array, int index) {
            return Inlined.load(array, index);
        }
    }

    static final class Kept {
        @NeverInline("Separate compilation unit, not selected.")
        static int load(int[] array, int index) {
            return Inlined.load(array, index);
        }
    }

    private static ArrayIndexOutOfBoundsException outOfBounds(ArrayLoad load) {
        try {
            load.load(new int[3], 5);
        } catch (ArrayIndexOutOfBoundsException e) {
            return e;
        }
        fail("expected an ArrayIndexOutOfBoundsException");
        return null;
    }

    private static void assertReduced(ArrayIndexOutOfBoundsException e, Class<?> rootClass) {
        assertTrue(e.getMessage(), e.getMessage().startsWith(IMPRECISE_MESSAGE_PREFIX));
        /* The inlined frame of Inlined.load is dropped, the compiled method is the top frame. */
        StackTraceElement top = e.getStackTrace()[0];
        assertEquals(rootClass.getName(), top.getClassName());
        assertEquals("load", top.getMethodName());
    }

    private static void assertKept(ArrayIndexOutOfBoundsException e, Class<?> rootClass) {
        assertEquals("Index 5 out of bounds for length 3", e.getMessage());
        StackTraceElement[] stackTrace = e.getStackTrace();
        assertEquals(Inlined.class.getName(), stackTrace[0].getClassName());
        assertEquals(rootClass.getName(), stackTrace[1].getClassName());
    }

    @Test
    public void includedClassIsReduced() {
        assertReduced(outOfBounds(Reduced::load), Reduced.class);
    }

    @Test
    public void includedSuffixMatchesTopLevelAndNestedClasses() {
        assertReduced(outOfBounds(ScopedImplicitExceptionTargetGen::load), ScopedImplicitExceptionTargetGen.class);
        assertReduced(outOfBounds(ScopedImplicitExceptionTargetGen.Nested::load), ScopedImplicitExceptionTargetGen.Nested.class);
    }

    @Test
    public void excludedClassKeepsFullInformation() {
        assertKept(outOfBounds(ReducedButExcluded::load), ReducedButExcluded.class);
    }

    @Test
    public void otherClassKeepsFullInformation() {
        ArrayIndexOutOfBoundsException e = outOfBounds(Kept::load);
        assertKept(e, Kept.class);
        assertFalse(e.getMessage().startsWith(IMPRECISE_MESSAGE_PREFIX));
    }
}
