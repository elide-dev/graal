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
package com.oracle.svm.hosted.heap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

import com.oracle.svm.core.image.ImageHeapObject;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.util.GuestAccess;

/** Standalone heap placement hints. IDs describe the delegate's order, never final addresses. */
final class ImageHeapObjectPlan {
    record Entry(long layout, int id) {
    }

    record Partition(long layout, Map<Integer, Integer> priorities) {
    }

    private ImageHeapObjectPlan() {
    }

    static Map<String, Partition> parse(List<String> lines) {
        Map<String, Partition> result = new HashMap<>();
        int lineNumber = 0;
        for (String line : lines) {
            lineNumber++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columns.length != 4 || columns[0].isBlank()) {
                throw new IllegalArgumentException("Expected partition, layout, object ID and priority at line " + lineNumber);
            }
            long layout = Long.parseUnsignedLong(columns[1], 16);
            int id = Integer.parseInt(columns[2]);
            int priority = Integer.parseInt(columns[3]);
            Partition plan = result.computeIfAbsent(columns[0], _ -> new Partition(layout, new HashMap<>()));
            if (plan.layout != layout || id < 0 || priority < 0 || priority == Integer.MAX_VALUE || plan.priorities.putIfAbsent(id, priority) != null) {
                throw new IllegalArgumentException("Inconsistent layout, invalid priority or duplicate object ID at line " + lineNumber);
            }
        }
        return result;
    }

    /*
     * Collision chains can exchange entries with identical shapes. Assign their IDs in key order
     * without mutating the tables or changing the delegate order for unprofiled objects. Restrict
     * access to JDK implementations with plain field getters. Never invoke user hashCode/toString.
     */
    private static String mapKey(ImageHeapObject object) {
        String type = object.getObjectClass().getName();
        if (type.equals("java.util.HashMap$Node") || type.equals("java.util.concurrent.ConcurrentHashMap$Node")) {
            if (object.getObject() instanceof Map.Entry<?, ?> entry) {
                Object key = entry.getKey();
                if (key instanceof String s) {
                    return "S" + s;
                } else if (key instanceof Class<?> c && !GuestAccess.get().lookupType(c).isHidden()) {
                    return "C" + c.getName();
                }
            }
        }
        return null;
    }

    private record Keyed(int slot, String key, ImageHeapObject object) {
    }

    private static long mix(long state, long value) {
        return (state ^ value) * 0x100000001b3L;
    }

    private static long mix(long state, String text) {
        long result = mix(state, text.length());
        for (int i = 0; i < text.length(); i++) {
            result = mix(result, text.charAt(i));
        }
        return result;
    }

    /** Detect stale profiles using ordered shapes and stable values, excluding runtime identity slots. */
    static long index(List<ImageHeapObject> objects, Comparator<ImageHeapObject> group, Map<ImageHeapObject, Entry> entries) {
        Map<Class<?>, List<Keyed>> nodes = new IdentityHashMap<>();
        long layout = 0xcbf29ce484222325L;
        for (int i = 0; i < objects.size(); i++) {
            ImageHeapObject object = objects.get(i);
            if (i == 0 || group.compare(objects.get(i - 1), object) != 0) {
                layout = mix(layout, i);
            }
            Class<?> type = object.getObjectClass();
            String name = type.getName();
            int suffix = name.indexOf("/0x");
            layout = mix(mix(layout, suffix < 0 ? name : name.substring(0, suffix)), object.getSize());
            if (type == String.class && object.getObject() instanceof String s) {
                layout = mix(layout, s);
            } else if (type == Class.class && object.getObject() instanceof DynamicHub hub && !hub.isHidden()) {
                layout = mix(layout, hub.getName());
            } else {
                String key = mapKey(object);
                if (key != null) {
                    layout = mix(layout, i);
                    nodes.computeIfAbsent(type, _ -> new ArrayList<>()).add(new Keyed(i, key, object));
                }
            }
        }
        List<Keyed> keyed = new ArrayList<>();
        for (List<Keyed> chain : nodes.values()) {
            int[] slots = chain.stream().mapToInt(Keyed::slot).toArray();
            chain.sort(Comparator.comparing(Keyed::key));
            for (int i = 0; i < slots.length; i++) {
                Keyed item = chain.get(i);
                keyed.add(new Keyed(slots[i], item.key, item.object));
            }
        }
        keyed.sort(Comparator.comparingInt(Keyed::slot));
        for (Keyed item : keyed) {
            layout = mix(layout, item.key);
        }
        for (int i = 0; i < objects.size(); i++) {
            entries.put(objects.get(i), new Entry(layout, i));
        }
        for (Keyed item : keyed) {
            entries.put(item.object, new Entry(layout, item.slot));
        }
        return layout;
    }

    /** Stable sort within contiguous runs. Never move a hub, large object or GC group across another group. */
    static <T> void order(List<T> objects, Comparator<T> group, ToIntFunction<T> priority) {
        int start = 0;
        while (start < objects.size()) {
            int end = start + 1;
            while (end < objects.size() && group.compare(objects.get(start), objects.get(end)) == 0) {
                end++;
            }
            objects.subList(start, end).sort(Comparator.comparingInt(priority));
            start = end;
        }
    }
}
