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
package com.oracle.svm.hosted.image;

import org.graalvm.nativeimage.Platform;

import com.oracle.svm.core.ShadowStackLimitations;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.pltgot.PLTGOTOptions;
import com.oracle.svm.shared.c.libc.GLibC;
import com.oracle.svm.shared.c.libc.LibCBase;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.SubstrateOptionsParser;

/**
 * Build-time support for hardware shadow stacks ({@code -H:CFI=HW} on AMD64, see
 * {@link SubstrateControlFlowIntegrity#useShadowStack()}): rejects configurations that are not
 * supported yet.
 */
@AutomaticallyRegisteredFeature
public class ShadowStackFeature implements InternalFeature {

    @Override
    public void duringSetup(DuringSetupAccess access) {
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return;
        }
        String option = SubstrateOptionsParser.commandArgument(SubstrateControlFlowIntegrity.Options.CFI, SubstrateControlFlowIntegrity.CFIOptions.HW.name());
        UserError.guarantee(Platform.includedIn(Platform.LINUX.class) && LibCBase.targetLibCIs(GLibC.class),
                        "%s (shadow stacks) requires Linux with glibc: glibc enables the shadow stack at startup.", option);
        checkNotYetSupported(option);
    }

    /**
     * The temporary limitations listed in {@link ShadowStackLimitations}. Continuations are not
     * checked here: they are disabled instead, see
     * {@link SubstrateControlFlowIntegrity#continuationsSupported()}.
     */
    private static void checkNotYetSupported(String option) {
        String suffix = " not supported with %s (shadow stacks) yet.";
        UserError.guarantee(ShadowStackLimitations.DEOPTIMIZATION_SUPPORTED || !DeoptimizationSupport.enabled(),
                        "Deoptimization (runtime compilation, for example Truffle or Ristretto) is" + suffix, option);
        UserError.guarantee(ShadowStackLimitations.RUNTIME_CLASS_LOADING_SUPPORTED || !RuntimeClassLoading.isSupported(),
                        "Runtime class loading (%s) is" + suffix, SubstrateOptionsParser.commandArgument(RuntimeClassLoading.Options.RuntimeClassLoading, "+"), option);
        UserError.guarantee(ShadowStackLimitations.LAYERED_IMAGES_SUPPORTED || !ImageLayerBuildingSupport.buildingImageLayer(),
                        "Layered images are" + suffix, option);
        UserError.guarantee(ShadowStackLimitations.PLT_GOT_SUPPORTED || !PLTGOTOptions.EnablePLTGOT.getValue(),
                        "Calls through the PLT/GOT (%s) are" + suffix, SubstrateOptionsParser.commandArgument(PLTGOTOptions.EnablePLTGOT, "+"), option);
    }
}
