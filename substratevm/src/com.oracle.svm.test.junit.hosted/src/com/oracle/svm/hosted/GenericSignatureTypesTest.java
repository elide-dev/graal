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
package com.oracle.svm.hosted;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.hosted.reflect.GenericSignatureTypes;

import jdk.graal.compiler.test.AddExports;

@AddExports("org.graalvm.nativeimage.guest/com.oracle.svm.guest.hosted.reflect")
public class GenericSignatureTypesTest {
    interface Marker {
    }

    static class Signatures<E extends Exception & Marker> {
        List<? super List<String>[][]> arrays;

        void run(Integer parameter) throws E {
        }
    }

    static class Recursive<T extends Comparable<T>> {
    }

    @Test
    public void traversesExceptionBoundsIndependentlyOfParameters() throws ReflectiveOperationException {
        var method = Signatures.class.getDeclaredMethod("run", Integer.class);
        Class<?>[][] types = new GenericSignatureTypes().collect(method);
        Assert.assertEquals(1, types.length);
        Assert.assertEquals(Set.of(Integer.class, Exception.class, Marker.class, void.class), Set.copyOf(Arrays.asList(types[0])));
    }

    @Test
    public void tracksArrayDepthSeparatelyFromTypeArguments() throws ReflectiveOperationException {
        var field = Signatures.class.getDeclaredField("arrays");
        Class<?>[][] types = new GenericSignatureTypes().collect(field);
        Assert.assertEquals(3, types.length);
        Assert.assertTrue(Arrays.asList(types[0]).containsAll(List.of(String.class, List.class)));
        Assert.assertEquals(0, types[1].length);
        Assert.assertArrayEquals(new Class<?>[]{List.class}, types[2]);
    }

    @Test
    public void recursiveSignaturesAreDeduplicatedPerAnalysis() {
        GenericSignatureTypes collector = new GenericSignatureTypes();
        Class<?>[][] first = collector.collect(Recursive.class);
        Assert.assertEquals(1, first.length);
        Assert.assertTrue(Arrays.asList(first[0]).contains(Comparable.class));
        Assert.assertEquals(0, collector.collect(Recursive.class).length);
        Assert.assertArrayEquals(first, new GenericSignatureTypes().collect(Recursive.class));
    }
}
