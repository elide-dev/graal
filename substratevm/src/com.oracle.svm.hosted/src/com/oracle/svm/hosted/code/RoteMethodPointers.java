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
package com.oracle.svm.hosted.code;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.BitSet;
import java.util.List;

import org.graalvm.nativeimage.ImageInfo;

import com.oracle.objectfile.ObjectFile.RelocationKind;
import com.oracle.svm.core.graal.code.PatchConsumerFactory.HostedPatchConsumerFactory;
import com.oracle.svm.core.meta.SubstrateMethodPointerConstant;
import com.oracle.svm.hosted.image.RelocatableBuffer;
import com.oracle.svm.hosted.meta.PatchedWordConstant;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.asm.aarch64.AArch64MacroAssembler.AdrpAddMacroInstruction;
import jdk.graal.compiler.code.CompilationResult;
import jdk.vm.ci.code.site.ConstantReference;
import jdk.vm.ci.code.site.Reference;

/**
 * Recreate method references used by guarded dispatch from the live graph dictionary.
 * No address is serialized. CompileQueue follows the recreated data patch to compile the
 * referenced method, and the ordinary image writer resolves its final address.
 */
final class RoteMethodPointers {
    private RoteMethodPointers() {
    }

    static boolean write(DataOutputStream out, List<SubstrateMethodPointerConstant> pointers, SubstrateMethodPointerConstant constant, CompilationResult result,
                    CompilationResult.CodeAnnotation annotation, int pc, boolean amd64) throws IOException {
        int index = pointers.indexOf(constant);
        if (index < 0 || !(annotation instanceof HostedPatcher) || !validInstruction(amd64, result.getTargetCode(), result.getTargetCodeSize(), pc)) {
            return false;
        }
        if (amd64 && (!(annotation instanceof HostedPatcher.ContiguousOperandPatchSite patch) || patch.instructionPosition() != pc ||
                        patch.operandPosition() != pc + 3 || patch.operandSize() != 4 || patch.nextInstructionPosition() != pc + 7)) {
            return false;
        }
        out.writeInt(index);
        out.writeInt(pc);
        out.writeByte(amd64 ? 3 : 0);
        return true;
    }

    static void read(List<SubstrateMethodPointerConstant> pointers, CompilationResult result, BitSet patched, int index, int pc, int offset, boolean amd64) throws IOException {
        if (index < 0 || index >= pointers.size() || offset != (amd64 ? 3 : 0) || !validInstruction(amd64, result.getTargetCode(), result.getTargetCodeSize(), pc)) {
            throw new IOException("Invalid method reference");
        }
        RoteCompilationResult.claimPatch(patched, pc, amd64 ? 7 : 8);
        result.recordDataPatch(pc, new ConstantReference(pointers.get(index)));
        if (amd64) {
            result.addAnnotation(new MethodPatch(pc));
        } else {
            HostedPatchConsumerFactory.factory().newConsumer(result).accept(new AdrpAddMacroInstruction(pc));
        }
    }

    static boolean validInstruction(boolean amd64, byte[] code, int size, int pc) {
        if (pc < 0 || size > code.length || size < (amd64 ? 7 : 8) || pc > size - (amd64 ? 7 : 8)) {
            return false;
        }
        if (amd64) {
            // AMD64LoadMethodRefConstantOp emits LEA r64, [RIP + disp32].
            return (code[pc] & 0xfb) == 0x48 && code[pc + 1] == (byte) 0x8d && (code[pc + 2] & 0xc7) == 5 && word(code, pc + 3) == 0;
        }
        // AArch64LoadMethodRefConstantOp emits ADRP and ADD on the same X register.
        int reg = code[pc] & 31;
        return (pc & 3) == 0 && reg != 31 && word(code, pc) == (0x90000000 | reg) && word(code, pc + 4) == (0x91000000 | reg << 5 | reg);
    }

    private static int word(byte[] code, int pc) {
        return (code[pc] & 255) | (code[pc + 1] & 255) << 8 | (code[pc + 2] & 255) << 16 | code[pc + 3] << 24;
    }

    private static final class MethodPatch extends CompilationResult.CodeAnnotation implements HostedPatcher {
        MethodPatch(int pc) {
            super(pc);
        }

        @Override
        public void patch(int compStart, int relative, byte[] code) {
            throw VMError.shouldNotReachHere("A method constant requires relocation");
        }

        @Override
        public void relocate(Reference ref, RelocatableBuffer codeBuffer, int compStart) {
            // Match AMD64HostedPatcher's RIP-relative relocation for a method pointer.
            var constant = (SubstrateMethodPointerConstant) ((ConstantReference) ref).getConstant();
            Object target = ImageInfo.inImageRuntimeCode() ? new PatchedWordConstant.MethodAddress(constant.getMethod()) : constant.getMethodRef();
            codeBuffer.addRelocationWithAddend(compStart + getPosition() + 3, RelocationKind.getPCRelative(4), -4, target);
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }
    }
}
