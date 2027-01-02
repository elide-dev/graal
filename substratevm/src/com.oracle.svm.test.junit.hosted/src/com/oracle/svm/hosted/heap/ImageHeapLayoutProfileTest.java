/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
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
import java.util.Random;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.image.ImageHeapObject;
import com.oracle.svm.core.image.ImageHeapPartition;

import jdk.vm.ci.meta.ResolvedJavaType;

public class ImageHeapLayoutProfileTest {
    private record Entry(int id, int group, int size, boolean hub, boolean hot) {
    }

    private static int pack(List<Entry> entries) {
        return ImageHeapLayoutProfile.pack(entries, Comparator.comparingInt(Entry::group), Entry::hub, Entry::size, Entry::hot);
    }

    @Test
    public void profileInput() {
        Assert.assertEquals(Map.of("[Ljava.lang.String;", 96L), ImageHeapLayoutProfile.readProfile(List.of("# comment", "", "[Ljava.lang.String;\t96")));
        Assert.assertTrue(ImageHeapLayoutProfile.readProfile(List.of()).isEmpty());
        for (String invalid : List.of("A", "\t1", "A\t0", "A\t-1", "A\t1\t2", "A\tNaN")) {
            Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapLayoutProfile.readProfile(List.of(invalid)));
        }
        Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapLayoutProfile.readProfile(List.of("A\t8", "A\t8")));
    }

    @Test
    public void respectBoundaries() {
        List<Entry> entries = new ArrayList<>(List.of(new Entry(0, 1, 8, true, false), new Entry(1, 2, 8, true, true), new Entry(2, 2, 8, true, false),
                        new Entry(3, 2, 8, false, false), new Entry(4, 2, 8, true, true), new Entry(5, 2, 16, true, false), new Entry(6, 2, 8, true, true)));
        Assert.assertEquals(0, pack(entries));
        Assert.assertEquals(List.of(0, 1, 2, 3, 4, 5, 6), entries.stream().map(Entry::id).toList());
    }

    @Test
    public void deterministicAndSizePreserving() {
        Random random = new Random(37);
        List<Entry> input = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            input.add(new Entry(i, i / 100, random.nextInt(3) * 8 + 96, true, random.nextBoolean()));
        }
        List<Entry> result = new ArrayList<>(input);
        Assert.assertTrue(pack(result) > 0);
        Assert.assertEquals(input, result.stream().sorted(Comparator.comparingInt(Entry::id)).toList());
        Assert.assertEquals(input.stream().map(Entry::size).toList(), result.stream().map(Entry::size).toList());
        Assert.assertEquals(input.stream().map(Entry::group).toList(), result.stream().map(Entry::group).toList());
        for (int i = 0; i < 15; i++) {
            int group = i / 3;
            int size = 96 + i % 3 * 8;
            List<Entry> groupResult = result.stream().filter(e -> e.group == group && e.size == size).toList();
            List<Entry> hot = input.stream().filter(e -> e.group == group && e.size == size && e.hot).toList();
            Assert.assertEquals(hot, groupResult.subList(0, hot.size()));
        }
        Assert.assertEquals(0, pack(result));
    }

    @Test
    public void objectProfiles() {
        var profile = ImageHeapObjectPlan.parse(List.of("# plan", "writable\tffffffffffffffff\t0\t7", "writable\tffffffffffffffff\t2\t0"));
        Assert.assertEquals(-1L, profile.get("writable").layout());
        Assert.assertEquals(Map.of(0, 7, 2, 0), profile.get("writable").priorities());
        for (String invalid : List.of("a", "p\t1\t0\t0", "p\t2\t1\t1", "p\t1\t-1\t1", "p\t1\t1\t-1", "p\t1\t1\t2147483647", "p\tX\t1\t0")) {
            Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapObjectPlan.parse(List.of("p\t1\t0\t0", invalid)));
        }
    }

    @Test
    public void objectOrderPreservesGroupsAndColdOrderAcrossSizes() {
        List<Entry> entries = new ArrayList<>(List.of(new Entry(0, 0, 48, true, false), new Entry(1, 0, 24, false, false), new Entry(2, 0, 32, false, true),
                        new Entry(3, 0, 16, false, false), new Entry(4, 0, 40, false, true), new Entry(5, 1, 48, false, true)));
        var group = Comparator.comparingInt(Entry::group).thenComparing(Entry::hub);
        ImageHeapObjectPlan.order(entries, group, e -> e.hot() ? 10 - e.id() : Integer.MAX_VALUE);
        Assert.assertEquals(List.of(0, 4, 2, 1, 3, 5), entries.stream().map(Entry::id).toList());
    }

    /** No address or partition has been assigned when the sorter constructs the index. */
    private record Slot(Object getObject, long getSize) implements ImageHeapObject {
        @Override
        public boolean isDynamicHub() {
            return getObject instanceof Class<?>;
        }

        @Override
        public Object getWrapped() {
            throw new AssertionError();
        }

        @Override
        public ResolvedJavaType getObjectType() {
            throw new AssertionError();
        }

        @Override
        public void setHeapPartition(ImageHeapPartition value) {
            throw new AssertionError();
        }

        @Override
        public void setOffsetInPartition(long value) {
            throw new AssertionError();
        }

        @Override
        public long getOffset() {
            throw new AssertionError();
        }

        @Override
        public ImageHeapPartition getPartition() {
            throw new AssertionError();
        }
    }

    @Test
    public void mapIdsFollowKeysAcrossCollisionChains() {
        var map = new HashMap<String, Integer>();
        map.put("Aa", 1);
        map.put("BB", 2);
        var iterator = map.entrySet().iterator();
        Slot left = new Slot(iterator.next(), 32);
        Slot right = new Slot(iterator.next(), 32);
        Slot middle = new Slot("marker", 24);
        var first = new IdentityHashMap<ImageHeapObject, ImageHeapObjectPlan.Entry>();
        var second = new IdentityHashMap<ImageHeapObject, ImageHeapObjectPlan.Entry>();
        Comparator<ImageHeapObject> group = (a, b) -> 0;
        long layout = ImageHeapObjectPlan.index(List.of(left, middle, right), group, first);
        Assert.assertEquals(layout, ImageHeapObjectPlan.index(List.of(right, middle, left), group, second));
        Assert.assertNotEquals(first.get(left), first.get(right));
        for (Slot slot : List.of(left, middle, right)) {
            Assert.assertEquals(first.get(slot), second.get(slot));
        }
        Assert.assertNotEquals(layout, ImageHeapObjectPlan.index(List.of(left, new Slot("update", 24), right), group, second));
        Assert.assertNotEquals(layout, ImageHeapObjectPlan.index(List.of(left, new Slot("marker", 32), right), group, second));
    }

    @Test
    public void portableGroupsRejectChangedMembership() {
        var a = new Slot("a", 24);
        var b = new Slot("b", 24);
        var slots = new IdentityHashMap<ImageHeapObject, ImageHeapObjectPlan.Entry>();
        Comparator<ImageHeapObject> group = (x, y) -> 0;
        ImageHeapObjectPlan.index(List.of(a, b), group, slots);
        String signature = Long.toUnsignedString(slots.get(a).domain(), 16);
        String line = "p\t1\t0\t3\t" + signature + "\t1\t0\t7\t1\t0";
        var plan = ImageHeapObjectPlan.parse(List.of(line)).get("p");
        ImageHeapObjectPlan.index(List.of(b, a), group, slots);
        Assert.assertEquals(Map.of(1, 3), ImageHeapObjectPlan.match(plan, List.of(b, a), slots));
        var duplicate = new Slot("a", 24);
        ImageHeapObjectPlan.index(List.of(duplicate, b, a), group, slots);
        Assert.assertTrue(ImageHeapObjectPlan.match(plan, List.of(duplicate, b, a), slots).isEmpty());
        var resized = new Slot("a", 32);
        ImageHeapObjectPlan.index(List.of(resized, b), group, slots);
        Assert.assertTrue(ImageHeapObjectPlan.match(plan, List.of(resized, b), slots).isEmpty());
        for (String invalid : List.of("p\t1\t1\t3", "p\t1\t1\t3\t" + signature + "\t1\t0\t7\t1\t0", "p\t1\t1\t3\t1\t1\t1", "p\t1\t1\t3\t1\t0\t0")) {
            Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapObjectPlan.parse(List.of(line, invalid)));
        }
    }

    @Test
    public void changedPopulationRequiresAnIndependentNeighborhoodMatch() {
        Assert.assertEquals(0x9ea9102de9b03981L, ImageHeapObjectPlan.neighborhood(new long[]{11, 12, 11}, 2));
        var slots = new IdentityHashMap<ImageHeapObject, ImageHeapObjectPlan.Entry>();
        Comparator<ImageHeapObject> group = (x, y) -> 0;
        List<ImageHeapObject> objects = new ArrayList<>();
        objects.add(new Slot("a", 24));
        for (int i = 0; i < 16; i++) {
            objects.add(new Slot("neighbor", 24));
        }
        ImageHeapObjectPlan.index(objects, group, slots);
        long[] keys = objects.stream().mapToLong(obj -> slots.get(obj).domain()).toArray();
        String prefix = "p\t1\t0\t3\t" + Long.toHexString(keys[0]) + "\t1\t0\t" + Long.toHexString(ImageHeapObjectPlan.neighborhood(keys, 0));
        var plan = ImageHeapObjectPlan.parse(List.of(prefix + "\t1\t0")).get("p");
        Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapObjectPlan.parse(List.of(prefix + "\t2\t0")));
        Assert.assertThrows(IllegalArgumentException.class, () -> ImageHeapObjectPlan.parse(List.of(prefix + "\t1\t1")));
        objects.add(new Slot("a", 24));
        ImageHeapObjectPlan.index(objects, group, slots);
        Assert.assertEquals(Map.of(0, 3), ImageHeapObjectPlan.match(plan, objects, slots));
        objects.set(16, new Slot("changed", 24));
        ImageHeapObjectPlan.index(objects, group, slots);
        Assert.assertTrue(ImageHeapObjectPlan.match(plan, objects, slots).isEmpty());
    }
}
