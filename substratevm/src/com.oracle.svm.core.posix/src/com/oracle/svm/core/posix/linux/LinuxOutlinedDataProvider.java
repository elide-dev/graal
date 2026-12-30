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
package com.oracle.svm.core.posix.linux;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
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
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.core.posix.PosixStat;
import com.oracle.svm.guest.staging.core.posix.headers.Unistd;
import com.oracle.svm.core.posix.cosmo.CosmoLibCSupplier;
import com.oracle.svm.core.util.PointerUtils;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.InitialLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

/**
 * Stage A of {@link OutlinedData} on Linux: every role is a non-allocated ELF section of the image
 * file. The section is found by name through the section header table (which {@code strip} and
 * BOLT keep), then mapped read-only from the image file descriptor that the image heap provider
 * keeps open.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = InitialLayerOnly.class)
public final class LinuxOutlinedDataProvider implements OutlinedDataProvider {
    private static final int EHDR_SIZE = 64;
    private static final int E_SHOFF = 0x28;
    private static final int E_SHENTSIZE = 0x3A;
    private static final int E_SHNUM = 0x3C;
    private static final int E_SHSTRNDX = 0x3E;
    private static final int SHDR_SIZE = 64;
    private static final int SH_NAME = 0;
    private static final int SH_TYPE = 4;
    private static final int SH_FLAGS = 8;
    private static final int SH_OFFSET = 0x18;
    private static final int SH_SIZE = 0x20;
    private static final int SHT_PROGBITS = 1;
    private static final long SHF_ALLOC = 2;
    private static final int MAX_NAME_LENGTH = 64;

    private static final CGlobalData<Pointer> SECTION_NAMES = CGlobalDataFactory.createBytes(LinuxOutlinedDataProvider::createSectionNames);

    @Platforms(Platform.HOSTED_ONLY.class)
    LinuxOutlinedDataProvider() {
    }

    /** One NUL-terminated section name per role, each in a {@link #MAX_NAME_LENGTH} slot. */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static byte[] createSectionNames() {
        byte[] names = new byte[OutlinedData.ROLE_COUNT * MAX_NAME_LENGTH];
        for (int role = 0; role < OutlinedData.ROLE_COUNT; role++) {
            byte[] name = OutlinedData.getSectionNameBytes(role);
            assert name.length <= MAX_NAME_LENGTH;
            System.arraycopy(name, 0, names, role * MAX_NAME_LENGTH, name.length);
        }
        return names;
    }

    @Override
    public Pointer map(int role, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut) {
        int fd = LinuxImageHeapProvider.getImageFileDescriptor();
        if (fd < 0) {
            return Word.nullPointer();
        }
        // Keep ELF buffers valid across carrier changes on the first access from a virtual thread.
        Pointer scratch = UntrackedNullableNativeMemory.malloc(EHDR_SIZE + SHDR_SIZE + MAX_NAME_LENGTH);
        if (scratch.isNull()) {
            return Word.nullPointer();
        }
        try {
            return findAndMapSection(role, fd, scratch, lengthOut, mappingStartOut, mappingLengthOut);
        } finally {
            UntrackedNullableNativeMemory.free(scratch);
        }
    }

    private static Pointer findAndMapSection(int role, int fd, Pointer header, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut) {
        long fileSize = PosixStat.getSize(fd);
        if (fileSize < EHDR_SIZE || !readFully(fd, header, EHDR_SIZE, 0)) {
            return Word.nullPointer();
        }
        /* ELF magic, 64-bit, little-endian. */
        if (header.readInt(0) != 0x464C457F || header.readByte(4) != 2 || header.readByte(5) != 1) {
            return Word.nullPointer();
        }
        long sectionHeaders = header.readLong(E_SHOFF);
        int entrySize = header.readShort(E_SHENTSIZE) & 0xFFFF;
        int count = header.readShort(E_SHNUM) & 0xFFFF;
        int stringTableIndex = header.readShort(E_SHSTRNDX) & 0xFFFF;
        if (entrySize < SHDR_SIZE || count == 0 || stringTableIndex >= count || sectionHeaders <= 0 || sectionHeaders > fileSize ||
                        (long) count * entrySize > fileSize - sectionHeaders) {
            return Word.nullPointer();
        }

        Pointer section = header.add(EHDR_SIZE);
        if (!readFully(fd, section, SHDR_SIZE, sectionHeaders + (long) stringTableIndex * entrySize)) {
            return Word.nullPointer();
        }
        long stringsOffset = section.readLong(SH_OFFSET);
        long stringsSize = section.readLong(SH_SIZE);

        Pointer expected = SECTION_NAMES.get().add(role * MAX_NAME_LENGTH);
        int nameLength = 0;
        while (expected.readByte(nameLength) != 0) {
            nameLength++;
        }
        Pointer name = section.add(SHDR_SIZE);
        for (int i = 0; i < count; i++) {
            if (!readFully(fd, section, SHDR_SIZE, sectionHeaders + (long) i * entrySize)) {
                return Word.nullPointer();
            }
            long nameOffset = section.readInt(SH_NAME) & 0xFFFFFFFFL;
            if (section.readInt(SH_TYPE) != SHT_PROGBITS || (section.readLong(SH_FLAGS) & SHF_ALLOC) != 0 || nameOffset + nameLength + 1 > stringsSize) {
                continue;
            }
            if (!readFully(fd, name, nameLength + 1, stringsOffset + nameOffset) || !equalBytes(name, expected, nameLength + 1)) {
                continue;
            }
            return mapSection(fd, fileSize, section.readLong(SH_OFFSET), section.readLong(SH_SIZE), lengthOut, mappingStartOut, mappingLengthOut);
        }
        return Word.nullPointer();
    }

    private static Pointer mapSection(int fd, long fileSize, long offset, long size, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut) {
        /* Mapping past the end of the file would raise SIGBUS on access. */
        if (offset <= 0 || size <= 0 || offset > fileSize || size > fileSize - offset) {
            return Word.nullPointer();
        }
        UnsignedWord pageSize = VirtualMemoryProvider.get().getGranularity();
        UnsignedWord mappingOffset = PointerUtils.roundDown(Word.unsigned(offset), pageSize);
        UnsignedWord delta = Word.unsigned(offset).subtract(mappingOffset);
        UnsignedWord mappingLength = delta.add(Word.unsigned(size));
        Pointer mapping = VirtualMemoryProvider.get().mapFile(Word.nullPointer(), mappingLength, Word.signed(fd), mappingOffset, Access.READ);
        if (mapping.isNull()) {
            return Word.nullPointer();
        }
        lengthOut.write(Word.unsigned(size));
        mappingStartOut.write(mapping);
        mappingLengthOut.write(mappingLength);
        return mapping.add(delta);
    }

    @Override
    public void unmap(Pointer mappingStart, UnsignedWord mappingLength) {
        VirtualMemoryProvider.get().free(mappingStart, mappingLength);
    }

    private static boolean readFully(int fd, Pointer buffer, int length, long offset) {
        int done = 0;
        while (done < length) {
            long n = Unistd.NoTransitions.pread(fd, buffer.add(done), Word.unsigned(length - done), Word.signed(offset + done)).rawValue();
            if (n <= 0) {
                return false;
            }
            done += (int) n;
        }
        return true;
    }

    private static boolean equalBytes(Pointer a, Pointer b, int length) {
        for (int i = 0; i < length; i++) {
            if (a.readByte(i) != b.readByte(i)) {
                return false;
            }
        }
        return true;
    }
}

/** Installs the Linux provider of outlined data. */
@AutomaticallyRegisteredFeature
class LinuxOutlinedDataProviderFeature implements InternalFeature {
    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        // Layered images keep all blobs in the primary image and never use a mapping provider.
        // The APE linker leaves outlined ELF sections in the separate debug file. Keep JIT and deoptimization data in the image.
        if (!OutlinedData.usesSidecars() && !ImageLayerBuildingSupport.buildingImageLayer() && !CosmoLibCSupplier.isSelected() && !ImageSingletons.contains(OutlinedDataProvider.class)) {
            ImageSingletons.add(OutlinedDataProvider.class, new LinuxOutlinedDataProvider());
            GuestImageSingletonSupport.installRuntimeInstance(LinuxOutlinedDataProvider.class, OutlinedDataProvider.class);
        }
    }
}
