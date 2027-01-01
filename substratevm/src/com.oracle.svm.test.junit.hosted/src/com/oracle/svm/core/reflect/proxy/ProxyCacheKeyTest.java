/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.reflect.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Arrays;

import org.graalvm.collections.EconomicMap;
import org.junit.Test;

import com.oracle.svm.core.reflect.proxy.DynamicProxySupport.ProxyCacheKey;

public class ProxyCacheKeyTest {
    @Test
    public void interfaceOrderIsPartOfTheKey() {
        var a = new ProxyCacheKey(Runnable.class, AutoCloseable.class);
        var b = new ProxyCacheKey(AutoCloseable.class, Runnable.class);
        assertNotEquals(a, b);
        assertEquals(Arrays.hashCode(new String[]{"java.lang.Runnable", "java.lang.AutoCloseable"}), a.hashCode());
        assertTrue(ProxyCacheKey.order().compare(a, b) > 0);
        assertTrue(ProxyCacheKey.order().compare(new ProxyCacheKey(Runnable.class), a) < 0);
        assertEquals(1, new ProxyCacheKey().hashCode());
    }

    public interface Contract {
    }

    private static final class Loader extends ClassLoader {
        Loader() {
            super("test", ProxyCacheKeyTest.class.getClassLoader());
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    @Test
    public void identicalNamesAndHashesDoNotMergeInterfaces() throws IOException {
        byte[] bytes;
        try (var in = Contract.class.getResourceAsStream("ProxyCacheKeyTest$Contract.class")) {
            bytes = in.readAllBytes();
        }
        Class<?> left = new Loader().define(bytes);
        Class<?> right = new Loader().define(bytes);
        var a = new ProxyCacheKey(left);
        var b = new ProxyCacheKey(right);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(0, ProxyCacheKey.order().compare(a, b));
        assertNotEquals(a, b);
        var cache = EconomicMap.<ProxyCacheKey, String> create();
        cache.put(a, "left");
        cache.put(b, "right");
        assertEquals("left", cache.get(new ProxyCacheKey(left)));
        assertEquals("right", cache.get(new ProxyCacheKey(right)));
    }
}
