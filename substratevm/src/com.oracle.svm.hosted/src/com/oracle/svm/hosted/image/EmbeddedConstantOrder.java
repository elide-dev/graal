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

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.DynamicHubCompanion;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.Constant;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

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
        constants.forEach((constant, reason) -> roots.add(new Root<>(constant, reason, key(resolve.apply(constant)))));
        // A stable sort retains method order for opaque objects and equal keys. In particular,
        // two classes with the same binary name in different loaders must remain distinct.
        roots.sort(Comparator.comparing(Root::value, EmbeddedConstantOrder::compare));
        for (var root : roots) {
            visit.accept(root.constant, root.reason);
        }
    }

    private record HubKey(String name) {
    }

    private record CompanionKey(String name) {
    }

    private record EnumKey(String declaringClass, String name) {
    }

    /*
     * Only value keys cross the VM boundary. Keep the original constant and reason even when
     * two loaders define the same name or a simulated object has no backing guest value.
     */
    static final class GuestKeys implements Function<Constant, Object> {
        private final GuestAccess guest = GuestAccess.get();
        private final ResolvedJavaType hub = DynamicHubUtils.guestType();
        private final ResolvedJavaType companion = guest.lookupType(DynamicHubCompanion.class);
        private final ResolvedJavaMethod getName = guest.lookupMethod(hub, "getName");
        private final ResolvedJavaMethod getHub = guest.lookupMethod(companion, "getDynamicHub");

        @Override
        public Object apply(Constant constant) {
            if (!(constant instanceof JavaConstant object) || !object.getJavaKind().isObject() || object.isNull()) {
                return null;
            }
            JavaConstant value = object instanceof ImageHeapConstant image ? image.getHostedObject() : CompressibleConstant.uncompress(object);
            if (value == null) {
                return null;
            }
            ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(value);
            if (type.equals(hub)) {
                return new HubKey(guest.asHostString(guest.invoke(getName, value)));
            }
            if (type.equals(companion)) {
                return new CompanionKey(guest.asHostString(guest.invoke(getName, guest.invoke(getHub, value))));
            }
            if (type.equals(guest.elements.java_lang_String)) {
                return guest.asHostString(value);
            }
            if (guest.elements.java_lang_Enum.isAssignableFrom(type)) {
                ResolvedJavaType declaring = type.getSuperclass().equals(guest.elements.java_lang_Enum) ? type : type.getSuperclass();
                return new EnumKey(declaring.toClassName(), guest.asHostString(guest.invoke(guest.elements.java_lang_Enum_name, value)));
            }
            if (type.isArray() && type.getComponentType().isPrimitive()) {
                JavaKind kind = type.getComponentType().getJavaKind();
                if (kind == JavaKind.Byte) {
                    return guest.asHostObject(byte[].class, value);
                }
                var reflection = guest.getProviders().getConstantReflection();
                int length = reflection.readArrayLength(value);
                Object array = Array.newInstance(kind.toJavaClass(), length);
                for (int i = 0; i < length; i++) {
                    Array.set(array, i, reflection.readArrayElement(value, i).asBoxedPrimitive());
                }
                return array;
            }
            return null;
        }
    }

    private static Object key(Object value) {
        return switch (value) {
            case DynamicHub hub -> new HubKey(hub.getName());
            case DynamicHubCompanion companion -> new CompanionKey(companion.getDynamicHub().getName());
            case Enum<?> element -> new EnumKey(element.getDeclaringClass().getName(), element.name());
            case null, default -> value;
        };
    }

    private static int kind(Object value) {
        return switch (value) {
            case HubKey _ -> 0;
            case String _ -> 1;
            case EnumKey _ -> 2;
            case byte[] _ -> 3;
            case boolean[] _ -> 4;
            case char[] _ -> 5;
            case short[] _ -> 6;
            case int[] _ -> 7;
            case long[] _ -> 8;
            case float[] _ -> 9;
            case double[] _ -> 10;
            case CompanionKey _ -> 11;
            case null, default -> 12;
        };
    }

    private static int compare(Object left, Object right) {
        int order = Integer.compare(kind(left), kind(right));
        if (order != 0) {
            return order;
        }
        return switch (left) {
            case HubKey hub -> hub.name.compareTo(((HubKey) right).name);
            case CompanionKey companion -> companion.name.compareTo(((CompanionKey) right).name);
            case EnumKey element -> {
                EnumKey other = (EnumKey) right;
                int type = element.declaringClass.compareTo(other.declaringClass);
                yield type != 0 ? type : element.name.compareTo(other.name);
            }
            case String string -> string.compareTo((String) right);
            case byte[] bytes -> Arrays.compareUnsigned(bytes, (byte[]) right);
            case boolean[] values -> Arrays.compare(values, (boolean[]) right);
            case char[] values -> Arrays.compare(values, (char[]) right);
            case short[] values -> Arrays.compare(values, (short[]) right);
            case int[] values -> Arrays.compare(values, (int[]) right);
            case long[] values -> Arrays.compare(values, (long[]) right);
            case float[] values -> Arrays.compare(values, (float[]) right);
            case double[] values -> Arrays.compare(values, (double[]) right);
            case null, default -> 0;
        };
    }
}
