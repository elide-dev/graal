/*
 * Copyright (c) 2022, 2022, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.reflect.target;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

/**
 * Keep the encodings used by field recomputations in the VM that owns the reflection objects.
 * Equal copies of a member share the encodings of its root.
 *
 * GR-71595: Check consistency of the encoded data across layers.
 */
@Platforms(Platform.HOSTED_ONLY.class)
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public final class EncodedRuntimeMetadataSupplier {
    private record Encodings(byte[] annotations, byte[] typeAnnotations, byte[] parameterAnnotations, byte[] parameters, byte[] annotationDefault) {
    }

    private static final Encodings EMPTY = new Encodings(null, null, null, null, null);
    private final Map<AccessibleObject, Encodings> entries = new HashMap<>();

    public void put(AccessibleObject member, byte[] annotations, byte[] typeAnnotations, byte[] parameterAnnotations, byte[] parameters, byte[] annotationDefault) {
        entries.put(member, new Encodings(annotations, typeAnnotations, parameterAnnotations, parameters, annotationDefault));
    }

    byte[] getAnnotationsEncoding(AccessibleObject object) {
        return entries.getOrDefault(object, EMPTY).annotations();
    }

    byte[] getParameterAnnotationsEncoding(Executable object) {
        return entries.getOrDefault(object, EMPTY).parameterAnnotations();
    }

    byte[] getAnnotationDefaultEncoding(Method object) {
        return entries.getOrDefault(object, EMPTY).annotationDefault();
    }

    byte[] getTypeAnnotationsEncoding(AccessibleObject object) {
        return entries.getOrDefault(object, EMPTY).typeAnnotations();
    }

    byte[] getReflectParametersEncoding(Executable object) {
        return entries.getOrDefault(object, EMPTY).parameters();
    }
}
