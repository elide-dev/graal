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
package com.oracle.svm.hosted.image;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.DynamicHubCompanion;

/**
 * Order embedded roots for heap discovery independently of where a compiler first happened to
 * fold a reference. Visit constants with value-based keys before incidental compiler objects.
 * Companion references, in particular, can appear or disappear when class initialization folds.
 * This ordering never changes constant identity, the data section, or the recorded reasons.
 */
final class EmbeddedConstantOrder {
    private EmbeddedConstantOrder() {
    }

    private record Root<K, V>(K constant, V reason, Object value) {
    }

    static <K, V> void forEach(Map<K, V> constants, Function<K, Object> resolve, BiConsumer<K, V> visit) {
        var roots = new ArrayList<Root<K, V>>(constants.size());
        constants.forEach((constant, reason) -> roots.add(new Root<>(constant, reason, resolve.apply(constant))));
        // A stable sort retains method order for opaque objects and equal keys. In particular,
        // two classes with the same binary name in different loaders must remain distinct.
        roots.sort(Comparator.comparing(Root::value, EmbeddedConstantOrder::compare));
        for (var root : roots) {
            visit.accept(root.constant, root.reason);
        }
    }

    private static int kind(Object value) {
        return switch (value) {
            case DynamicHub _ -> 0;
            case String _ -> 1;
            case Enum<?> _ -> 2;
            case byte[] _ -> 3;
            case boolean[] _ -> 4;
            case char[] _ -> 5;
            case short[] _ -> 6;
            case int[] _ -> 7;
            case long[] _ -> 8;
            case float[] _ -> 9;
            case double[] _ -> 10;
            case DynamicHubCompanion _ -> 11;
            case null, default -> 12;
        };
    }

    private static int compare(Object left, Object right) {
        int order = Integer.compare(kind(left), kind(right));
        if (order != 0) {
            return order;
        }
        return switch (left) {
            case DynamicHub hub -> hub.getName().compareTo(((DynamicHub) right).getName());
            case String string -> string.compareTo((String) right);
            case Enum<?> element -> {
                Enum<?> other = (Enum<?>) right;
                int type = element.getDeclaringClass().getName().compareTo(other.getDeclaringClass().getName());
                yield type != 0 ? type : element.name().compareTo(other.name());
            }
            case byte[] bytes -> Arrays.compareUnsigned(bytes, (byte[]) right);
            case boolean[] values -> Arrays.compare(values, (boolean[]) right);
            case char[] values -> Arrays.compare(values, (char[]) right);
            case short[] values -> Arrays.compare(values, (short[]) right);
            case int[] values -> Arrays.compare(values, (int[]) right);
            case long[] values -> Arrays.compare(values, (long[]) right);
            case float[] values -> Arrays.compare(values, (float[]) right);
            case double[] values -> Arrays.compare(values, (double[]) right);
            case DynamicHubCompanion companion -> companion.getDynamicHub().getName().compareTo(((DynamicHubCompanion) right).getDynamicHub().getName());
            case null, default -> 0;
        };
    }
}
