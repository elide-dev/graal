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
package com.oracle.svm.core.jdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;

import org.junit.Test;

import com.oracle.svm.shared.util.ReflectionUtil;

public class SkipListIndexTransformerTest {
    private static final Field HEAD = ReflectionUtil.lookupField(ConcurrentSkipListMap.class, "head");

    @Test
    public void rebuildPreservesBaseNodesAndNavigation() throws IllegalAccessException {
        var transformer = new SkipListIndexTransformer();
        var map = new ConcurrentSkipListMap<Integer, String>(Comparator.reverseOrder());
        assertNull(transformer.transform(map, HEAD.get(map)));
        for (int i = 0; i < 1024; i++) {
            map.put(i, Integer.toString(i));
        }
        var view = map.subMap(501, 20);
        Object old = HEAD.get(map);
        Object head = transformer.transform(map, old);
        assertSame(old, HEAD.get(map));
        assertNotSame(old, head);
        Field base = ReflectionUtil.lookupField(head.getClass(), "node");
        assertSame(base.get(old), base.get(head));
        Field right = ReflectionUtil.lookupField(head.getClass(), "right");
        Field down = ReflectionUtil.lookupField(head.getClass(), "down");
        List<Integer> counts = new ArrayList<>();
        for (Object level = head; level != null; level = down.get(level)) {
            int count = 0;
            for (Object x = right.get(level); x != null; x = right.get(x)) {
                count++;
            }
            counts.add(count);
        }
        assertEquals(List.of(1, 2, 4, 8, 16, 32, 64, 128, 256), counts);
        HEAD.set(map, head);
        for (int i = 0; i < 1024; i++) {
            assertEquals(Integer.toString(i), map.get(i));
        }
        assertEquals(Integer.valueOf(499), view.higherKey(500));
        assertEquals("500", view.remove(500));
        assertNull(map.get(500));
        map.put(500, "updated");
        assertEquals("updated", view.get(500));
        assertEquals(1024, map.size());
    }
}
