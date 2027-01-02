/*
 * Copyright (c) 2017, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.invoke;

import java.lang.invoke.MethodType;
import java.lang.reflect.Member;
import java.util.Comparator;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.util.AbstractImageHeapList;
import com.oracle.svm.guest.staging.util.ImageHeapList;

/** Operations on method-handle caches that must use the image VM's objects and class identities. */
@Platforms(Platform.HOSTED_ONLY.class)
public final class MethodHandleCaches {
    private MethodHandleCaches() {
    }

    /** Keep descriptor ordering and the canonical MethodType objects in the image VM. */
    public static AbstractImageHeapList<MethodType> initialMethodTypes() {
        return ImageHeapList.create(MethodType.class, Comparator.comparing(MethodType::toMethodDescriptorString));
    }

    public static Member lookupMember(Member member, MethodType methodType, boolean constructor) {
        Class<?> declaringClass = member.getDeclaringClass();
        try {
            if (methodType == null) {
                return declaringClass.getDeclaredField(member.getName());
            }
            if (constructor) {
                return declaringClass.getDeclaredConstructor(methodType.parameterArray());
            }
            return declaringClass.getDeclaredMethod(member.getName(), methodType.parameterArray());
        } catch (NoSuchMethodException | NoSuchFieldException e) {
            /* Internal, malformed or illegal member names do not require registration. */
            return null;
        }
    }

    public static Object[] entries(Map<?, ?> cache) {
        return cache.entrySet().toArray();
    }
}
