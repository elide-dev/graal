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
package com.oracle.svm.core.jdk.localization.substitutions;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.graalvm.nativeimage.hosted.FieldValueTransformer;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.annotate.TargetElement;
import com.oracle.svm.core.jdk.localization.substitutions.modes.ResourceBundlesAtBuildTime;

import sun.util.locale.provider.LocaleProviderAdapter;

@TargetClass(LocaleProviderAdapter.class)
final class Target_sun_util_locale_provider_LocaleProviderAdapter {
    // The builder caches adapters by provider Class identity and the requested locale.
    // Start empty so the JDK populates this cache on demand with runtime lookups.
    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.NewInstance, declClass = ConcurrentHashMap.class) //
    private static ConcurrentMap<?, ?> adapterCache;

    @Alias @TargetElement(onlyWith = ResourceBundlesAtBuildTime.class) //
    @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Custom, declClass = LocaleAdapterInstances.class, isFinal = true) //
    private static Map<?, ?> adapterInstances;
}

/**
 * Keep the initialized providers in enum order. The JDK may lazily install a missing provider
 * with putIfAbsent, so the map must retain atomic updates.
 */
final class LocaleAdapterInstances implements FieldValueTransformer {
    @Override
    @SuppressWarnings("unchecked")
    public Object transform(Object receiver, Object originalValue) {
        var instances = new EnumMap<LocaleProviderAdapter.Type, LocaleProviderAdapter>(LocaleProviderAdapter.Type.class);
        instances.putAll((Map<LocaleProviderAdapter.Type, LocaleProviderAdapter>) originalValue);
        return Collections.synchronizedMap(instances);
    }
}
