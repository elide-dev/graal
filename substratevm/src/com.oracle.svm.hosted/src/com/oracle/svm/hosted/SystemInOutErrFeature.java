/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.svm.hosted;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.guest.staging.core.jdk.SystemInOutErrSupport;
import com.oracle.svm.hosted.imagelayer.CrossLayerConstantRegistry;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.access.JavaLangAccess;
import jdk.internal.access.SharedSecrets;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Application classes can cache the standard streams in static or instance fields. Match the
 * original guest stream identities so these references receive the same replacements as the
 * corresponding fields in {@link System}.
 */
@AutomaticallyRegisteredFeature
public class SystemInOutErrFeature implements InternalFeature {
    private final JavaConstant hostedIn;
    private final JavaConstant hostedOut;
    private final JavaConstant hostedErr;
    private final JavaConstant hostedInitialIn;
    private final JavaConstant hostedInitialErr;

    public SystemInOutErrFeature() {
        GuestAccess guest = GuestAccess.get();
        var system = guest.lookupType(System.class);
        hostedIn = JVMCIReflectionUtil.readStaticField(system, "in");
        hostedOut = JVMCIReflectionUtil.readStaticField(system, "out");
        hostedErr = JVMCIReflectionUtil.readStaticField(system, "err");
        JavaConstant langAccess = guest.invokeStatic(guest.lookupMethod(guest.lookupType(SharedSecrets.class), "getJavaLangAccess"));
        var langAccessType = guest.lookupType(JavaLangAccess.class);
        hostedInitialIn = guest.invoke(guest.lookupMethod(langAccessType, "initialSystemIn"), langAccess);
        hostedInitialErr = guest.invoke(guest.lookupMethod(langAccessType, "initialSystemErr"), langAccess);
        if (guest.isFullyIsolated()) {
            // Prime the fixed comparison keys once. Espresso can then reject known type
            // mismatches without requesting a mirror or identity hash for every heap edge.
            var metaAccess = guest.getProviders().getMetaAccess();
            metaAccess.lookupJavaType(hostedIn);
            metaAccess.lookupJavaType(hostedOut);
            metaAccess.lookupJavaType(hostedErr);
            metaAccess.lookupJavaType(hostedInitialIn);
            metaAccess.lookupJavaType(hostedInitialErr);
        }
    }

    private final ResolvedJavaType streamSupport = GuestAccess.get().lookupType(SystemInOutErrSupport.class);
    private JavaConstant runtimeStreams;

    private static final String SYSTEM_IN_KEY_NAME = "System#in";
    private static final String SYSTEM_ERR_KEY_NAME = "System#err";
    private static final String SYSTEM_OUT_KEY_NAME = "System#out";
    private static final String SYSTEM_INITIAL_IN_KEY_NAME = "System#initialIn";
    private static final String SYSTEM_INITIAL_ERR_KEY_NAME = "System#initialErr";

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            runtimeStreams = JVMCIReflectionUtil.newInstance(streamSupport);
            GuestImageSingletonSupport.add(streamSupport, runtimeStreams);
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        NativeImageSystemIOWrappers.singleton().verifySystemOutErrReplacement();
        var accessImpl = (FeatureImpl.DuringSetupAccessImpl) access;
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            if (ImageLayerBuildingSupport.buildingInitialLayer()) {
                var registry = CrossLayerConstantRegistry.singletonOrNull();
                SystemInOutErrSupport runtime = ImageSingletons.lookup(SystemInOutErrSupport.class);
                registry.registerHeapConstant(SYSTEM_IN_KEY_NAME, runtime.in());
                registry.registerHeapConstant(SYSTEM_OUT_KEY_NAME, runtime.out());
                registry.registerHeapConstant(SYSTEM_ERR_KEY_NAME, runtime.err());
                registry.registerHeapConstant(SYSTEM_INITIAL_IN_KEY_NAME, runtime.initialIn());
                registry.registerHeapConstant(SYSTEM_INITIAL_ERR_KEY_NAME, runtime.initialErr());
            }
            // Defer the getters until a stream matches. Access seals the guest's streams against
            // further customization by features.
            accessImpl.registerJVMCIObjectReplacer(this::replaceStreamsWithRuntimeObject);
        } else {
            var registry = CrossLayerConstantRegistry.singletonOrNull();
            accessImpl.registerJVMCIObjectToConstantReplacer(source -> (ImageHeapConstant) replaceStreamsWithLayerConstant(registry, source));
        }
    }

    @Override
    public void cleanup() {
        NativeImageSystemIOWrappers.singleton().verifySystemOutErrReplacement();
    }

    private JavaConstant stream(String getter) {
        GuestAccess guest = GuestAccess.get();
        return guest.invoke(guest.lookupMethod(streamSupport, getter), runtimeStreams);
    }

    private JavaConstant replaceStreamsWithRuntimeObject(JavaConstant object) {
        if (hostedIn.equals(object)) {
            return stream("in");
        } else if (hostedOut.equals(object)) {
            return stream("out");
        } else if (hostedErr.equals(object)) {
            return stream("err");
        } else if (hostedInitialErr.equals(object)) {
            return stream("initialErr");
        } else if (hostedInitialIn.equals(object)) {
            return stream("initialIn");
        } else {
            return object;
        }
    }

    private JavaConstant replaceStreamsWithLayerConstant(CrossLayerConstantRegistry registry, JavaConstant object) {
        if (hostedIn.equals(object)) {
            return registry.getConstant(SYSTEM_IN_KEY_NAME);
        } else if (hostedOut.equals(object)) {
            return registry.getConstant(SYSTEM_OUT_KEY_NAME);
        } else if (hostedErr.equals(object)) {
            return registry.getConstant(SYSTEM_ERR_KEY_NAME);
        } else if (hostedInitialErr.equals(object)) {
            return registry.getConstant(SYSTEM_INITIAL_ERR_KEY_NAME);
        } else if (hostedInitialIn.equals(object)) {
            return registry.getConstant(SYSTEM_INITIAL_IN_KEY_NAME);
        } else {
            return null;
        }
    }
}
