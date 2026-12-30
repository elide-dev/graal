/*
 * Copyright (c) 2021, 2021, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.svm.hosted.option.RuntimeOptionFeature.registerOptionAsRead;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateDiagnostics.DiagnosticThunk;
import com.oracle.svm.core.SubstrateDiagnostics.DiagnosticThunkRegistry;
import com.oracle.svm.core.SubstrateDiagnostics.FatalErrorState;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.option.DiagnosticOptions;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;

@AutomaticallyRegisteredFeature
class SubstrateDiagnosticFeature implements InternalFeature {
    @Override
    public void duringSetup(DuringSetupAccess access) {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            ImageSingletons.add(FatalErrorState.class, new FatalErrorState());
            GuestImageSingletonSupport.installRuntimeInstance(FatalErrorState.class, FatalErrorState.class);

            // Ensure that the diagnostic thunks are initialized.
            DiagnosticThunkRegistry.singleton();
        }
    }

    @Override
    public void beforeAnalysis(Feature.BeforeAnalysisAccess access) {
        // Explicitly mark options as used so that it is possible to specify a value at runtime.
        BeforeAnalysisAccessImpl accessImpl = (BeforeAnalysisAccessImpl) access;
        GuestAccess guest = GuestAccess.get();
        String initial = (String) accessImpl.getImageClassLoader().classLoaderSupport.getHostedOptionParser().getRuntimeValues().get(DiagnosticOptions.DiagnosticDetails);
        if (initial != null) {
            try {
                ImageSingletons.lookup(DiagnosticOptions.class).updateInitialInvocationCounts(initial);
            } catch (IllegalArgumentException e) {
                throw UserError.abort("Invalid option '%s%s=%s'. %s", SubstrateOptionsParser.RUNTIME_OPTION_PREFIX, DiagnosticOptions.DiagnosticDetails.getName(), initial, e.getMessage());
            }
        }
        if (guest.isFullyIsolated() && ImageLayerBuildingSupport.firstImageBuild()) {
            var type = guest.lookupType(DiagnosticOptions.class);
            var settings = JVMCIReflectionUtil.newInstance(type);
            guest.invoke(guest.lookupMethod(type, "initialize", String[].class), settings, guest.asGuestStringArray(DiagnosticThunkRegistry.singleton().thunkNames()));
            if (initial != null) {
                guest.invoke(guest.lookupMethod(type, "updateInitialInvocationCounts", String.class), settings, guest.asGuestString(initial));
            }
            GuestImageSingletonSupport.add(type, settings);
            Class<?>[] thunkTypes = DiagnosticThunkRegistry.singleton().thunkTypes();
            JavaConstant[] thunks = new JavaConstant[thunkTypes.length];
            for (int i = 0; i < thunkTypes.length; i++) {
                thunks[i] = JVMCIReflectionUtil.newInstance(guest.lookupType(thunkTypes[i]));
            }
            var registry = guest.lookupType(DiagnosticThunkRegistry.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), registry, DiagnosticOptions.class, DiagnosticThunk[].class);
            GuestImageSingletonSupport.add(registry, guest.invoke(constructor, null, settings, guest.asArrayConstant(guest.lookupType(DiagnosticThunk.class), thunks)));
        }
        registerOptionAsRead(accessImpl, DiagnosticOptions.class, DiagnosticOptions.DiagnosticDetails.getName());
    }
}
