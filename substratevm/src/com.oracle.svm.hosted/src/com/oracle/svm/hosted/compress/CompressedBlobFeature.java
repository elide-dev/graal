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
package com.oracle.svm.hosted.compress;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.GuestRuntimeHooks;
import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.core.code.RuntimeMetadataEncoding;
import com.oracle.svm.core.compress.CompressedBlob;
import com.oracle.svm.core.compress.CompressedBlobOptions;
import com.oracle.svm.core.compress.HeapBlobCompression;
import com.oracle.svm.core.compress.HeapBlobProfile;
import com.oracle.svm.core.compress.ZstdDictionary;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.Resources;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

/**
 * Makes {@link BlobCompressor} available to core code through {@link HeapBlobCompression}, and
 * lets images that store blobs compressed record a {@link HeapBlobProfile}.
 */
@AutomaticallyRegisteredFeature
public final class CompressedBlobFeature implements InternalFeature {
    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(HeapBlobCompression.class, new BlobCompressor());
        if (CompressedBlobOptions.includeProfiling() && BlobCompressor.isEnabled() && !ImageLayerBuildingSupport.buildingImageLayer()) {
            ImageSingletons.add(HeapBlobProfile.class, new HeapBlobProfile());
            GuestImageSingletonSupport.installRuntimeInstance(HeapBlobProfile.class, HeapBlobProfile.class);
            registerProfileSource(ImageCodeInfo.HeapBlobProfileSource.class);
            registerProfileSource(RuntimeMetadataEncoding.HeapBlobProfileSource.class);
            registerProfileSource(Resources.HeapBlobProfileSource.class);
        }
    }

    /** Construct each recorder in the VM that owns the data it will read at tear down. */
    public static void registerProfileSource(Class<? extends HeapBlobProfile.Source> source) {
        if (HeapBlobProfile.isSupported()) {
            GuestAccess guest = GuestAccess.get();
            var register = guest.lookupMethod(guest.lookupType(HeapBlobProfile.class), "addSource", HeapBlobProfile.Source.class);
            guest.invoke(register, null, JVMCIReflectionUtil.newInstance(guest.lookupType(source)));
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (BlobCompressor.isEnabled()) {
            /*
             * Blobs are created after the analysis, so their types must be known up front even when
             * no reachable code reads a compressed blob of some kind (e.g. resources in libgraal).
             */
            access.registerAsInHeap(CompressedBlob.class);
            access.registerAsInHeap(CompressedBlob[].class);
            access.registerAsInHeap(ZstdDictionary.class);
        }
        if (HeapBlobProfile.isSupported()) {
            GuestRuntimeHooks.addTearDownHook(HeapBlobProfile.TearDownHook.class);
        }
    }

    @Override
    public void afterHeapLayout(AfterHeapLayoutAccess access) {
        BlobCompressor.printStats();
        BlobCompressor.reportUnmatchedProfileEntries();
    }
}
