/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.svm.guest.staging.core.jdk;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.security.Provider;
import java.util.Properties;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.singletons.traits.BuiltinTraits.RuntimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.ApplicationLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;

/** Holds the final application-layer state needed by security providers at run time. */
@SingletonTraits(access = RuntimeAccessOnly.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = ApplicationLayerOnly.class)
public final class RuntimeSecurityProviderConfiguration {
    /* These values describe the complete runtime configuration rather than per-layer additions. */
    private final Properties savedInitialSecurityProperties;
    private final Constructor<?> sunECConstructor;

    @Platforms(Platform.HOSTED_ONLY.class)
    public RuntimeSecurityProviderConfiguration(Properties securityProperties) {
        this.savedInitialSecurityProperties = securityProperties;
        this.sunECConstructor = ReflectionUtil.lookupConstructor(ReflectionUtil.lookupClass("sun.security.ec.SunEC"));
    }

    /**
     * Copy the same initial properties used for layer validation. The guest JDK may have its own
     * configuration, and the builder's Properties and reflective constructor cannot cross VMs.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static RuntimeSecurityProviderConfiguration create(String[] keys, String[] values) {
        VMError.guarantee(keys.length == values.length);
        Properties properties = new Properties();
        for (int i = 0; i < keys.length; i++) {
            properties.setProperty(keys[i], values[i]);
        }
        return new RuntimeSecurityProviderConfiguration(properties);
    }

    public static RuntimeSecurityProviderConfiguration singleton() {
        return ImageSingletons.lookup(RuntimeSecurityProviderConfiguration.class);
    }

    public Properties getSavedInitialSecurityProperties() {
        return savedInitialSecurityProperties;
    }

    public Provider allocateSunECProvider() {
        try {
            return (Provider) sunECConstructor.newInstance();
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
            throw VMError.shouldNotReachHere("The SunEC constructor is not present.", e);
        }
    }
}
