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
package com.oracle.svm.test.junit.hosted;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.collections.EconomicMap;
import org.graalvm.word.WordFactory;
import org.junit.Test;

import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.CGlobalDataImpl;
import com.oracle.svm.guest.staging.util.ClassKeyEquivalence;
import com.oracle.svm.guest.staging.util.DeferredKeyMap;
import com.oracle.svm.guest.staging.util.ImageHeapMap.HostedImageHeapMap;

public class ImageHeapMapTest {
    @Test
    public void sealByConvertedKey() {
        var map = new DeferredKeyMap<String, Integer, String>(Integer::valueOf);
        map.putHosted("10", "first");
        map.putHosted("2", "second");
        map.putHosted("010", "last");
        map.seal(Integer::compare);
        var entries = map.getRuntimeEntries();
        var keys = new ArrayList<Integer>();
        while (entries.advance()) {
            keys.add(entries.getKey());
        }
        assertEquals(List.of(2, 10), keys);
        assertEquals("last", map.getRuntime(10));
        assertEquals("second", map.getRuntime(2));
    }

    @Test
    public void orderedSnapshotsIncludeEarlierKeysFromLaterRounds() {
        var snapshot = EconomicMap.<Object, Object> create();
        var hosted = new HostedImageHeapMap<String, Integer>(new ConcurrentHashMap<>(), snapshot, snapshot, Comparator.naturalOrder());
        hosted.put("z", 1);
        hosted.put("b", 2);
        hosted.update();
        assertFalse(hosted.needsUpdate());
        hosted.putIfAbsent("a", 3);
        hosted.put("z", 4);
        assertTrue(hosted.needsUpdate());
        hosted.update();
        assertSame(snapshot, hosted.getRuntimeMap());
        var keys = new ArrayList<>();
        snapshot.getKeys().forEach(keys::add);
        assertEquals(List.of("a", "b", "z"), keys);
        assertEquals(4, snapshot.get("z"));
    }

    @Test
    public void orderingDoesNotDefineEquality() {
        var snapshot = EconomicMap.<Object, Object> create();
        var hosted = new HostedImageHeapMap<String, Integer>(new ConcurrentHashMap<>(), snapshot, snapshot, String.CASE_INSENSITIVE_ORDER);
        hosted.put("x", 1);
        hosted.put("X", 2);
        hosted.update();
        assertEquals(2, snapshot.size());
        assertEquals(1, snapshot.get("x"));
        assertEquals(2, snapshot.get("X"));
    }

    private static CGlobalDataImpl<?> counter(String label) {
        return (CGlobalDataImpl<?>) CGlobalDataFactory.createWord(WordFactory.unsigned(0), null, true, label);
    }

    @Test
    public void globalCountersUseStableLabelsAndReferenceEquality() {
        var first = counter("first");
        var second = counter("second");
        var duplicate = counter("first");
        assertEquals(first.registrationKey(), duplicate.registrationKey());
        assertEquals(first.hashCode(), duplicate.hashCode());
        assertFalse(first.registrationKey().equals(second.registrationKey()));
        assertTrue(first.symbolName == null);
        var snapshot = EconomicMap.<Object, Object> create();
        var hosted = new HostedImageHeapMap<CGlobalDataImpl<?>, Integer>(new ConcurrentHashMap<>(), snapshot, snapshot, Comparator.comparing(CGlobalDataImpl::registrationKey));
        hosted.put(second, 2);
        hosted.put(first, 1);
        hosted.put(duplicate, 3);
        hosted.update();
        assertEquals(3, snapshot.size());
        assertEquals(1, snapshot.get(first));
        assertEquals(2, snapshot.get(second));
        assertEquals(3, snapshot.get(duplicate));
    }

    private static final class TestLoader extends ClassLoader {
        TestLoader(String name) {
            super(name, ImageHeapMapTest.class.getClassLoader());
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    @Test
    public void classSnapshotsKeepSameNamedClassesDistinct() throws IOException {
        byte[] bytes;
        try (var in = ImageHeapMapTest.class.getResourceAsStream("ImageHeapMapTest.class")) {
            bytes = in.readAllBytes();
        }
        var first = new TestLoader("first").define(bytes);
        var last = new TestLoader("last").define(bytes);
        var other = new TestLoader("last").define(bytes);
        var order = ClassKeyEquivalence.order();
        assertTrue(order.compare(first, last) < 0);
        assertEquals(0, order.compare(last, other));
        assertEquals(ClassKeyEquivalence.INSTANCE.hashCode(first), ClassKeyEquivalence.INSTANCE.hashCode(last));

        var snapshot = EconomicMap.<Object, Object> create(ClassKeyEquivalence.INSTANCE);
        var hosted = new HostedImageHeapMap<Class<?>, Object>(new ConcurrentHashMap<>(), snapshot, snapshot, order);
        // Include enough keys to exercise hashed lookup and collision chains.
        for (Class<?> key : List.of(last, other, String.class, Integer.class, Long.class, Byte.class, Boolean.class, Double.class)) {
            hosted.put(key, key);
        }
        hosted.update();
        hosted.put(first, first);
        hosted.update();
        assertEquals(9, snapshot.size());
        for (var key : hosted.getKeys()) {
            assertSame(key, snapshot.get(key));
        }
    }
}
