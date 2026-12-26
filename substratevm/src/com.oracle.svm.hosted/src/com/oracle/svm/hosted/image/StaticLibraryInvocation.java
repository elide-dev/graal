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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.Platform;

import com.oracle.objectfile.ObjectFile;
import com.oracle.objectfile.macho.MachOSymtab;
import com.oracle.svm.hosted.c.NativeLibraries;
import com.oracle.svm.shared.util.VMError;

/** Combine object files and the members of static dependencies without performing a final link. */
final class StaticLibraryInvocation extends CCLinkerInvocation {
    StaticLibraryInvocation(NativeLibraries nativeLibs, List<ObjectFile.Symbol> symbols) {
        super(AbstractImage.NativeImageKind.STATIC_LIBRARY, nativeLibs, symbols);
    }

    @Override
    String getSymbolName(ObjectFile.Symbol symbol) {
        return symbol instanceof MachOSymtab.Entry entry ? entry.getNameInObject() : symbol.getName();
    }

    @Override
    protected void setOutputKind(List<String> cmd) {
        throw VMError.shouldNotReachHere("No compiler driver for static archives");
    }

    @Override
    public List<String> getCommand() {
        List<String> command = new ArrayList<>();
        switch (ObjectFile.getNativeFormat()) {
            case ELF:
                return List.of("ar", "-M");
            case MACH_O:
                command.addAll(List.of("xcrun", "libtool", "-static", "-o", outputFile.toString()));
                break;
            case PECOFF:
                command.addAll(List.of("lib.exe", "/nologo", "/OUT:" + outputFile));
                break;
            default:
                throw VMError.shouldNotReachHere("Unsupported archive format");
        }
        inputFilenames.forEach(input -> command.add(input.toString()));
        return command;
    }

    /*
     * MRI ADDLIB flattens archives, including members with duplicate names. MRI cannot reliably
     * quote arbitrary paths. Use private aliases so no user-controlled text enters the script.
     */
    Path prepareMRI(ProcessBuilder command) throws IOException {
        Path directory = Files.createTempDirectory(tempDirectory, "archive-");
        StringBuilder script = new StringBuilder("CREATE image.a\n");
        int index = 0;
        for (Path input : inputFilenames) {
            boolean archive = input.getFileName().toString().endsWith(".a");
            String alias = "input" + index++ + (archive ? ".a" : ".o");
            Files.createSymbolicLink(directory.resolve(alias), input.toAbsolutePath());
            script.append(archive ? "ADDLIB " : "ADDMOD ").append(alias).append('\n');
        }
        Path instructions = Files.writeString(directory.resolve("archive.mri"), script.append("SAVE\nEND\n"));
        // GNU ar may load an older LLVMgold plugin to index fat LTO members. If the plugin
        // cannot read the embedded bitcode it silently omits native symbols from the index.
        // Select the native ELF reader while preserving the complete member for LTO links.
        // llvm-ar accepts only -M in MRI mode and ignores the BFD environment setting.
        if (Platform.includedIn(Platform.AMD64.class)) {
            command.environment().putIfAbsent("GNUTARGET", "elf64-x86-64");
        } else if (Platform.includedIn(Platform.AARCH64.class)) {
            command.environment().putIfAbsent("GNUTARGET", "elf64-littleaarch64");
        }
        command.directory(directory.toFile()).redirectInput(instructions.toFile());
        return directory.resolve("image.a");
    }
}
