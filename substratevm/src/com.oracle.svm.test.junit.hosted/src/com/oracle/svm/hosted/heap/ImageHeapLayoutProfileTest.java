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
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Assert;
import org.junit.Test;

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
}
