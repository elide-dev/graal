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
package com.oracle.svm.hosted;

import static com.oracle.graal.pointsto.ObjectScanner.OtherReason;

import java.security.CodeSource;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.guest.staging.jdk.ProtectionDomainSupport;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

@AutomaticallyRegisteredFeature
final class ProtectionDomainFeature implements InternalFeature {

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(ProtectionDomainSupport.class, new ProtectionDomainSupport());
        GuestImageSingletonSupport.installRuntimeInstance(ProtectionDomainSupport.class, ProtectionDomainSupport.class);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        Boolean useApplicationCodeSourceLocation = ProtectionDomainSupport.Options.UseApplicationCodeSourceLocation.getValue();
        if (useApplicationCodeSourceLocation == null) {
            /* Option not set explicitly, so use automatic behavior based on reachability. */
            GuestAccess guest = GuestAccess.get();
            access.registerReachabilityHandler(this::enableCodeSource, guest.lookupMethod(guest.lookupType(CodeSource.class), "getLocation"));
        } else if (useApplicationCodeSourceLocation) {
            /* Always enabled. */
            enableCodeSource(null);
        } else {
            /* Always disabled - nothing to do. */
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    void enableCodeSource(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        GuestAccess guest = GuestAccess.get();
        var support = guest.lookupType(ProtectionDomainSupport.class);
        guest.invokeStatic(guest.lookupMethod(support, "enableCodeSource"));
        if (access != null) {
            OtherReason reason = new OtherReason("Manual rescan triggered from " + ProtectionDomainFeature.class);
            var supplier = JVMCIReflectionUtil.getUniqueDeclaredField(support, "executableURLSupplier");
            access.getUniverse().getHeapScanner().rescanFieldConstant(GuestImageSingletonSupport.lookup(support), supplier, reason);
        }
    }
}
