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
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Standalone heap placement hints. IDs describe the delegate's order, never final addresses. */
final class ImageHeapObjectPlan {
    record Entry(long layout, int id, long domain) {
    }

    record Domain(int count, Map<Integer, Integer> priorities, Map<Long, Domain> neighborhoods) {
        void apply(List<Integer> ids, Map<Integer, Integer> result) {
            if (ids.size() == count) {
                priorities.forEach((ordinal, priority) -> result.put(ids.get(ordinal), priority));
            }
        }
    }

    record Partition(long layout, Map<Integer, Integer> priorities, Map<Long, Domain> domains) {
    }

    private ImageHeapObjectPlan() {
    }

    static Map<String, Partition> parse(List<String> lines) {
        Map<String, Partition> result = new HashMap<>();
        int columnCount = 0;
        int lineNumber = 0;
        for (String line : lines) {
            lineNumber++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columnCount == 0) {
                columnCount = columns.length;
            }
            if ((columns.length != 4 && columns.length != 10) || columnCount != columns.length || columns[0].isBlank()) {
                throw new IllegalArgumentException("Expected partition, layout, object ID and priority at line " + lineNumber);
            }
            long layout = Long.parseUnsignedLong(columns[1], 16);
            int id = Integer.parseInt(columns[2]);
            int priority = Integer.parseInt(columns[3]);
            Partition plan = result.computeIfAbsent(columns[0], _ -> new Partition(layout, new HashMap<>(), new HashMap<>()));
            if (plan.layout != layout || id < 0 || priority < 0 || priority == Integer.MAX_VALUE || plan.priorities.putIfAbsent(id, priority) != null) {
                throw new IllegalArgumentException("Inconsistent layout, invalid priority or duplicate object ID at line " + lineNumber);
            }
            if (columns.length == 10) {
                Domain domain = parseDomain(plan.domains, columns, 4, priority, lineNumber);
                Domain local = parseDomain(domain.neighborhoods, columns, 7, priority, lineNumber);
                if (local.count > domain.count) {
                    throw new IllegalArgumentException("Neighborhood larger than its group at line " + lineNumber);
                }
            }
        }
        return result;
    }

    private static Domain parseDomain(Map<Long, Domain> groups, String[] columns, int start, int priority, int line) {
        long key = Long.parseUnsignedLong(columns[start], 16);
        int count = Integer.parseInt(columns[start + 1]);
        int index = Integer.parseInt(columns[start + 2]);
        Domain domain = groups.computeIfAbsent(key, _ -> new Domain(count, new HashMap<>(), new HashMap<>()));
        if (domain.count != count || index < 0 || index >= count || domain.priorities.putIfAbsent(index, priority) != null) {
            throw new IllegalArgumentException("Inconsistent object group or invalid index at line " + line);
        }
        return domain;
    }

    /** Keep the radius, boundary markers and mixing order in sync with ci/elide/heap-layout.py. */
    static long neighborhood(long[] signatures, int id) {
        int left = Math.min(id, 16);
        int right = Math.min(signatures.length - id - 1, 16);
        long h = mix(mix(0xcbf29ce484222325L, left), right);
        for (int i = id - left; i <= id + right; i++) {
            h = mix(h, signatures[i]);
        }
        return h;
    }

    /**
     * A change in multiplicity invalidates all ordinals in that group. In that case, use only
     * independently matched neighborhoods. Both levels use pre-layout ID order, including
     * key-ordered map entries. Never interpret a stale partition offset as an object identity.
     */
    static Map<Integer, Integer> match(Partition plan, List<ImageHeapObject> objects, Map<ImageHeapObject, Entry> entries) {
        long[] signatures = new long[objects.size()];
        for (ImageHeapObject object : objects) {
            Entry entry = entries.get(object);
            signatures[entry.id] = entry.domain;
        }
        Map<Long, List<Integer>> matches = new HashMap<>();
        for (int id = 0; id < signatures.length; id++) {
            long key = signatures[id];
            if (plan.domains.containsKey(key)) {
                matches.computeIfAbsent(key, _ -> new ArrayList<>()).add(id);
            }
        }
        Map<Integer, Integer> result = new HashMap<>();
        matches.forEach((key, ids) -> {
            Domain domain = plan.domains.get(key);
            if (ids.size() == domain.count) {
                domain.apply(ids, result);
            } else {
                Map<Long, List<Integer>> local = new HashMap<>();
                for (int id : ids) {
                    long signature = neighborhood(signatures, id);
                    if (domain.neighborhoods.containsKey(signature)) {
                        local.computeIfAbsent(signature, _ -> new ArrayList<>()).add(id);
                    }
                }
                local.forEach((signature, subset) -> domain.neighborhoods.get(signature).apply(subset, result));
            }
        });
        return result;
    }

    /*
     * Collision chains can exchange entries with identical shapes. Assign their IDs in key order
     * without mutating the tables or changing the delegate order for unprofiled objects. Restrict
     * access to JDK implementations with plain field getters. Never invoke user hashCode/toString.
     */
    private static JavaConstant isolatedConstant(ImageHeapObject object) {
        if (object instanceof NativeImageHeap.ObjectInfo info && GuestAccess.get().isFullyIsolated()) {
            return info.getConstant().getHostedObject();
        }
        return null;
    }

    private static String typeName(ImageHeapObject object) {
        return object instanceof NativeImageHeap.ObjectInfo ? object.getObjectType().toClassName() : object.getObject().getClass().getName();
    }

    // Isolated heap objects must never be unwrapped as arbitrary builder objects. Copy only
    // the stable values used by the layout profile, leaving other objects identified by shape.
    private static Object profileValue(ImageHeapObject object) {
        if (!(object instanceof NativeImageHeap.ObjectInfo) || !GuestAccess.get().isFullyIsolated()) {
            return object.getObject();
        }
        JavaConstant constant = isolatedConstant(object);
        if (constant == null || constant.isNull()) {
            return null;
        }
        GuestAccess guest = GuestAccess.get();
        var reflection = guest.getProviders().getConstantReflection();
        if (object.isDynamicHub()) {
            return reflection.asJavaType(constant);
        }
        return switch (typeName(object)) {
            case "java.lang.String" -> guest.asHostString(constant);
            case "java.lang.Integer", "java.lang.Long" -> reflection.unboxPrimitive(constant).asBoxedPrimitive();
            case "[B" -> object.getSize() < 65536 ? guest.asHostObject(byte[].class, constant) : null;
            case "[I" -> object.getSize() < 65536 ? guest.asHostObject(int[].class, constant) : null;
            default -> guest.lookupType(Enum.class).isInstance(constant)
                            ? guest.asHostString(JVMCIReflectionUtil.readInstanceField(constant, guest.lookupType(Enum.class), "name")) : null;
        };
    }

    private static String mapKey(ImageHeapObject object) {
        String type = typeName(object);
        if (type.equals("java.util.HashMap$Node") || type.equals("java.util.concurrent.ConcurrentHashMap$Node")) {
            if (object instanceof NativeImageHeap.ObjectInfo && GuestAccess.get().isFullyIsolated()) {
                JavaConstant node = isolatedConstant(object);
                if (node == null || node.isNull()) {
                    return null;
                }
                GuestAccess guest = GuestAccess.get();
                var key = JVMCIReflectionUtil.readInstanceField(node, guest.getProviders().getMetaAccess().lookupJavaType(node), "key");
                if (guest.elements.java_lang_String.isInstance(key)) {
                    return "S" + guest.asHostString(key);
                }
                var keyType = guest.getProviders().getConstantReflection().asJavaType(key);
                return keyType != null && !keyType.isHidden() ? "C" + keyType.toClassName() : null;
            }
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

    /*
     * Use the type and size of the image object and at most three inclusion edges. Stop at a
     * known value or a named static field. Do not store raw paths or call application methods.
     */
    static long domain(ImageHeapObject object) {
        long h = 0xcbf29ce484222325L;
        ImageHeapObject current = object;
        for (int depth = 0; depth < 4; depth++) {
            h = mix(h, normalized(typeName(current)));
            if (depth == 0) {
                h = mix(h, object.getSize());
            }
            Object value = profileValue(current);
            if (current.isDynamicHub() && value instanceof ResolvedJavaType hubType) {
                return mix(h, normalized(hubType.toClassName()));
            }
            if (current.isDynamicHub() && value instanceof DynamicHub hub) {
                return mix(h, normalized(hub.getName()));
            }
            if (value instanceof String text) {
                return mix(h, text);
            }
            if (value instanceof Enum<?> e) {
                return mix(h, e.name());
            }
            if (value instanceof Integer n) {
                return mix(h, n.longValue());
            }
            if (value instanceof Long n) {
                return mix(h, n.longValue());
            }
            String key = mapKey(current);
            if (key != null) {
                return mix(h, key);
            }
            if (depth == 0 && current.getSize() < 65536) {
                if (value instanceof byte[] bytes) {
                    for (byte b : bytes) {
                        h = mix(h, b);
                    }
                    return h;
                }
                if (value instanceof int[] ints) {
                    for (int i : ints) {
                        h = mix(h, i);
                    }
                    return h;
                }
            }
            if (!(current instanceof NativeImageHeap.ObjectInfo info)) {
                break;
            }
            Object parent = info.getMainReason();
            if (parent instanceof ImageHeapObject source) {
                current = source;
            } else if (parent instanceof HostedField field) {
                return mix(h, field.format("%H.%n"));
            } else {
                break;
            }
        }
        return h;
    }

    private static String normalized(String name) {
        int suffix = name.indexOf("/0x");
        return suffix < 0 ? name : name.substring(0, suffix);
    }

    /** Detect stale profiles using ordered shapes and stable values, excluding runtime identity slots. */
    static long index(List<ImageHeapObject> objects, Comparator<ImageHeapObject> group, Map<ImageHeapObject, Entry> entries) {
        Map<Object, List<Keyed>> nodes = new IdentityHashMap<>();
        long layout = 0xcbf29ce484222325L;
        for (int i = 0; i < objects.size(); i++) {
            ImageHeapObject object = objects.get(i);
            if (i == 0 || group.compare(objects.get(i - 1), object) != 0) {
                layout = mix(layout, i);
            }
            String name = typeName(object);
            Object value = object.isDynamicHub() || name.equals("java.lang.String") ? profileValue(object) : null;
            int suffix = name.indexOf("/0x");
            layout = mix(mix(layout, suffix < 0 ? name : name.substring(0, suffix)), object.getSize());
            if (value instanceof String s) {
                layout = mix(layout, s);
            } else if (object.isDynamicHub() && value instanceof ResolvedJavaType hubType && !hubType.isHidden()) {
                layout = mix(layout, hubType.toClassName());
            } else if (object.isDynamicHub() && value instanceof DynamicHub hub && !hub.isHidden()) {
                layout = mix(layout, hub.getName());
            } else {
                String key = mapKey(object);
                if (key != null) {
                    layout = mix(layout, i);
                    nodes.computeIfAbsent(object instanceof NativeImageHeap.ObjectInfo ? object.getObjectType() : object.getObject().getClass(), _ -> new ArrayList<>()).add(new Keyed(i, key, object));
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
            entries.put(objects.get(i), new Entry(layout, i, domain(objects.get(i))));
        }
        for (Keyed item : keyed) {
            entries.put(item.object, new Entry(layout, item.slot, domain(item.object)));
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
