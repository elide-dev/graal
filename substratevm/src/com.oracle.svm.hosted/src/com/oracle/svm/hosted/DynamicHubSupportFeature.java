/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
import static com.oracle.graal.pointsto.ObjectScanner.ScanReason;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.hub.DynamicHubSupport;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeCompilationAccessImpl;
import com.oracle.svm.hosted.heap.ImageHeapObjectAdder;
import com.oracle.svm.hosted.image.ImageHeapReasonSupport;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;

@AutomaticallyRegisteredFeature
public class DynamicHubSupportFeature implements InternalFeature {
    private ResolvedJavaField referenceMapEncodingField;

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(DynamicHubSupport.class, new DynamicHubSupport());
        GuestImageSingletonSupport.installRuntimeInstance(DynamicHubSupport.class, DynamicHubSupport.class);
    }

    private static JavaConstant currentLayer() {
        GuestAccess guest = GuestAccess.get();
        return guest.invokeStatic(guest.lookupMethod(guest.lookupType(DynamicHubSupport.class), "currentLayer"));
    }

    /** Publish the results of the builder's type assignment and reference map encoding together. */
    public static void installReferenceMaps() {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            DynamicHubSupport data = DynamicHubSupport.currentLayer();
            var install = guest.lookupMethod(guest.lookupType(DynamicHubSupport.class), "install", int.class, int.class, byte[].class);
            guest.invoke(install, currentLayer(), JavaConstant.forInt(data.getMaxTypeId()), JavaConstant.forInt(data.getMaxInterfaceId()),
                            guest.getSnippetReflection().forObject(data.getReferenceMapEncoding()));
        }
    }

    public static JavaConstant referenceMapEncoding() {
        return JVMCIReflectionUtil.readInstanceField(currentLayer(), GuestAccess.get().lookupType(DynamicHubSupport.class), "referenceMapEncoding");
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        ImageHeapObjectAdder.singleton().registerObjectAdder(DynamicHubSupportFeature::addReferenceMapEncodingToImageHeap);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        BeforeAnalysisAccessImpl a = (BeforeAnalysisAccessImpl) access;
        a.registerAsInHeap(DynamicHubSupport.class);
        referenceMapEncodingField = JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupType(DynamicHubSupport.class), "referenceMapEncoding");
        a.registerAsRead(a.getUniverse().lookup(referenceMapEncodingField), "needed by the GC");
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        BeforeCompilationAccessImpl a = (BeforeCompilationAccessImpl) access;
        ScanReason reason = new OtherReason("Manual rescan triggered before compilation from " + DynamicHubSupport.class);
        a.getHeapScanner().rescanFieldConstant(currentLayer(), referenceMapEncodingField, reason);
    }

    /**
     * At runtime, no code directly accesses {@code DynamicHubSupport.referenceMapEncoding}.
     * However, the object referenced by this field must still be included in the image heap because
     * each {@link DynamicHub} contains a heap-base relative offset into that object (see
     * {@link DynamicHub#getReferenceMapCompressedOffset()}). Therefore, we must add this object to
     * the image heap manually.
     */
    private static void addReferenceMapEncodingToImageHeap(NativeImageHeap heap, HostedUniverse hUniverse) {
        JavaConstant singletonConstant = heap.aUniverse.getHeapScanner().getImageHeapConstant(referenceMapEncoding());
        heap.addConstant(singletonConstant, false, ImageHeapReasonSupport.singleton().description("Registered as a required heap constant within DynamicHubSupportFeature"));
    }
}
