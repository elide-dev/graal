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
package com.oracle.svm.core.posix;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.function.CLibrary;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.core.compress.OutlinedDataProvider;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.os.VirtualMemoryProvider;
import com.oracle.svm.core.os.VirtualMemoryProvider.Access;
import com.oracle.svm.core.posix.cosmo.CosmoLibCSupplier;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;
import com.oracle.svm.guest.staging.core.posix.headers.Unistd;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.InitialLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

/** Maps a flat, read-only payload next to the executable without touching its pages. */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = InitialLayerOnly.class)
@CLibrary(value = "libchelper", requireStatic = true)
public final class PosixSidecarDataProvider implements OutlinedDataProvider {
    private static final int SLOT = 64;
    private static final CGlobalData<Pointer> SUFFIXES = CGlobalDataFactory.createBytes(() -> {
        byte[] names = new byte[OutlinedData.ROLE_COUNT * SLOT];
        for (int role = 0; role < OutlinedData.ROLE_COUNT; role++) {
            byte[] name = OutlinedData.getSectionNameBytes(role);
            System.arraycopy(name, 0, names, role * SLOT, name.length);
        }
        return names;
    });

    @CFunction("svm_open_sidecar")
    private static native int openSidecar(Pointer suffix, WordPointer lengthOut);

    @Override
    public Pointer map(int role, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut) {
        int fd = openSidecar(SUFFIXES.get().add(role * SLOT), lengthOut);
        if (fd < 0) {
            return Word.nullPointer();
        }
        try {
            UnsignedWord length = lengthOut.read();
            Pointer base = VirtualMemoryProvider.get().mapFile(Word.nullPointer(), length, Word.signed(fd), Word.zero(), Access.READ);
            mappingStartOut.write(base);
            mappingLengthOut.write(length);
            return base;
        } finally {
            Unistd.NoTransitions.close(fd);
        }
    }

    @Override
    public void unmap(Pointer mappingStart, UnsignedWord mappingLength) {
        VirtualMemoryProvider.get().free(mappingStart, mappingLength);
    }

    @Platforms(Platform.LINUX.class)
    @CFunction(value = "SHA256", transition = Transition.NO_TRANSITION)
    private static native Pointer sha256(Pointer data, UnsignedWord length, Pointer output);

    @Platforms(Platform.DARWIN.class)
    @CFunction(value = "CC_SHA256", transition = Transition.NO_TRANSITION)
    private static native Pointer ccSha256(Pointer data, int length, Pointer output);

    @Override
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean verifyFrame(Pointer frame, int length, byte[] digests, int chunk) {
        Pointer out = UnsafeStackValue.get(OutlinedData.DIGEST_SIZE);
        Pointer result = Platform.includedIn(Platform.DARWIN.class) ? ccSha256(frame, length, out) : sha256(frame, Word.unsigned(length), out);
        if (result.isNull()) {
            return false;
        }
        for (int i = 0; i < OutlinedData.DIGEST_SIZE; i++) {
            if (out.readByte(i) != digests[chunk * OutlinedData.DIGEST_SIZE + i]) {
                return false;
            }
        }
        return true;
    }
}

@AutomaticallyRegisteredFeature
@Platforms({Platform.LINUX.class, Platform.DARWIN.class})
class PosixSidecarDataFeature implements InternalFeature {
    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (OutlinedData.usesSidecars() && !ImageLayerBuildingSupport.buildingImageLayer() && !CosmoLibCSupplier.isSelected()) {
            ImageSingletons.add(OutlinedDataProvider.class, new PosixSidecarDataProvider());
            GuestImageSingletonSupport.installRuntimeInstance(PosixSidecarDataProvider.class, OutlinedDataProvider.class);
        }
    }
}
