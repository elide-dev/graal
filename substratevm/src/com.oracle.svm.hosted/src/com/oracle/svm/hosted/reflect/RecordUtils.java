/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.reflect;

import java.util.Objects;

import com.oracle.svm.shared.util.VMError;

import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaRecordComponent;
import jdk.vm.ci.meta.ResolvedJavaType;

public final class RecordUtils {

    public static ResolvedJavaMethod[] getRecordComponentAccessorMethods(ResolvedJavaType type) {
        return type.getRecordComponents().stream()
                        .map(ResolvedJavaRecordComponent::getAccessor)
                        .filter(Objects::nonNull)
                        .toArray(ResolvedJavaMethod[]::new);
    }

    public static ResolvedJavaMethod getCanonicalRecordConstructor(ResolvedJavaType type) {
        ResolvedJavaType[] parameterTypes = type.getRecordComponents().stream()
                        .map(component -> component.getType().resolve(type))
                        .toArray(ResolvedJavaType[]::new);
        ResolvedJavaMethod constructor = GuestClassQueries.declaredConstructor(type, parameterTypes);
        VMError.guarantee(constructor != null, "Missing canonical constructor for record %s", type);
        return constructor;
    }
}
