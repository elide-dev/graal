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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Map;

import com.oracle.objectfile.ObjectFile.RelocationKind;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.graal.code.PatchConsumerFactory.HostedPatchConsumerFactory;
import com.oracle.svm.core.graal.nodes.TLABObjectHeaderConstant;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.hosted.code.CompilationGraphFingerprint.Bindings;
import com.oracle.svm.hosted.image.RelocatableBuffer;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.asm.aarch64.AArch64MacroAssembler.MovSequenceAnnotation;
import jdk.graal.compiler.asm.aarch64.AArch64MacroAssembler.MovSequenceAnnotation.MovAction;
import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.code.site.ConstantReference;
import jdk.vm.ci.code.site.Reference;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.VMConstant;

/**
 * Recreate inline references to hubs in the current image. The producer stores the instruction
 * site and a slot in the fingerprinted dictionary. The image writer still selects the address
 * and, for TLAB allocations, computes the collector-specific initial object header.
 */
final class RoteHubPatches {
    private static final int COMPRESSED = 1;
    private static final int HEADER = 2;
    private static final int HEAP_DISPLACEMENT = 4;

    private RoteHubPatches() {
    }

    static boolean write(DataOutputStream out, CompilationResult result, Map<Integer, CompilationResult.CodeAnnotation> patches,
                    Bindings bindings, String architecture) throws IOException {
        boolean amd64 = architecture.equalsIgnoreCase("AMD64");
        if (patches.isEmpty() && result.getDataPatches().isEmpty()) {
            out.writeInt(0);
            return true;
        }
        out.writeInt(patches.size());
        // Uncompressed class constants can be expressed as LEA [heapBase + disp32].
        // These annotations have no corresponding JVMCI DataPatch.
        for (var annotation : result.getCodeAnnotations()) {
            if (annotation instanceof HostedImageHeapConstantPatch patch) {
                int pc = patch.getPosition() - 3;
                int slot = index(bindings, patch.constant);
                if (!amd64 || slot < 0 || CompressibleConstant.isCompressed(patch.constant) ||
                                !validHeapLoad(result.getTargetCode(), result.getTargetCodeSize(), pc, heapBaseEncoding())) {
                    return false;
                }
                patches.remove(patch.getPosition());
                out.writeInt(slot);
                out.writeInt(pc);
                out.writeByte(3);
                out.writeByte(HEAP_DISPLACEMENT);
            }
        }
        for (var data : result.getDataPatches()) {
            if (data.note != null || !(data.reference instanceof ConstantReference ref) || !(ref.getConstant() instanceof JavaConstant constant)) {
                return false;
            }
            boolean header = constant instanceof TLABObjectHeaderConstant;
            JavaConstant hub = header ? ((TLABObjectHeaderConstant) constant).hub() : constant;
            if (!(hub instanceof CompressibleConstant)) {
                return false;
            }
            int slot = index(bindings, hub);
            if (slot < 0) {
                return false;
            }
            int width = header ? constant.getJavaKind().getByteCount() : ObjectLayout.singleton().getReferenceSize();
            if (header == CompressibleConstant.isCompressed(hub)) {
                return false;
            }
            if (header && (width != Heap.getHeap().getObjectHeader().constantHeaderSize() || !hasAllocation(bindings, slot))) {
                return false;
            }
            int pc = data.pcOffset;
            var annotation = patches.remove(pc);
            int offset = 0;
            if (amd64) {
                if (!(annotation instanceof HostedPatcher.ContiguousOperandPatchSite patch) || patch.instructionPosition() != pc ||
                                patch.operandSize() != width || patch.nextInstructionPosition() != patch.operandPosition() + width) {
                    return false;
                }
                offset = patch.operandPosition() - pc;
            } else if (!(annotation instanceof HostedPatcher)) {
                return false;
            }
            if (!validInstruction(amd64, result.getTargetCode(), result.getTargetCodeSize(), pc, offset, width)) {
                return false;
            }
            out.writeInt(slot);
            out.writeInt(pc);
            out.writeByte(offset);
            out.writeByte(header ? HEADER : COMPRESSED);
        }
        return true;
    }

    private static boolean hasAllocation(Bindings bindings, int slot) {
        var hub = bindings.hubs.get(slot);
        for (var layout : bindings.virtualLayouts) {
            if (layout.type().equals(hub)) {
                return true;
            }
        }
        return false;
    }

    private static int index(Bindings bindings, JavaConstant constant) {
        var plain = CompressibleConstant.uncompress(constant);
        for (int i = 0; i < bindings.hubs.size(); i++) {
            if (plain.equals(bindings.reflection.asJavaClass(bindings.hubs.get(i)))) {
                return i;
            }
        }
        return -1;
    }

    static void read(DataInputStream in, CompilationResult result, BitSet patched, Bindings bindings, boolean amd64) throws IOException {
        int count = in.readInt();
        if (count == 0) {
            return;
        }
        if (bindings == null || count < 0 || count > in.available() / 10 || count > result.getTargetCodeSize() / Integer.BYTES) {
            throw new IOException("Invalid number of class references");
        }
        for (int i = 0; i < count; i++) {
            int slot = in.readInt();
            int pc = in.readInt();
            int offset = in.readUnsignedByte();
            int flags = in.readUnsignedByte();
            if (slot < 0 || slot >= bindings.hubs.size() || flags != COMPRESSED && flags != HEADER && flags != HEAP_DISPLACEMENT) {
                throw new IOException("Invalid class reference");
            }
            if (flags == HEAP_DISPLACEMENT) {
                if (!amd64 || offset != 3 || !validHeapLoad(result.getTargetCode(), result.getTargetCodeSize(), pc, heapBaseEncoding())) {
                    throw new IOException("Invalid heap displacement");
                }
                RoteCompilationResult.claimPatch(patched, pc, 7);
                result.addAnnotation(new HostedImageHeapConstantPatch(pc + offset, bindings.reflection.asJavaClass(bindings.hubs.get(slot))));
                continue;
            }
            boolean header = flags == HEADER;
            if (header && !hasAllocation(bindings, slot)) {
                throw new IOException("No virtual allocation for this header");
            }
            int width = header ? Heap.getHeap().getObjectHeader().constantHeaderSize() : ObjectLayout.singleton().getReferenceSize();
            if (!validInstruction(amd64, result.getTargetCode(), result.getTargetCodeSize(), pc, offset, width)) {
                throw new IOException("Invalid class reference instruction");
            }
            RoteCompilationResult.claimPatch(patched, pc, amd64 ? offset + width : width * 2);
            var hub = bindings.reflection.asJavaClass(bindings.hubs.get(slot));
            if (!(hub instanceof CompressibleConstant value) || value.isCompressed()) {
                throw new IOException("Missing live hub");
            }
            JavaConstant encoded = (flags & COMPRESSED) != 0 ? value.compress() : value;
            if (header) {
                encoded = new TLABObjectHeaderConstant(encoded, width);
            }
            if (!(encoded instanceof VMConstant constant)) {
                throw new IOException("Invalid hub constant");
            }
            result.recordDataPatch(pc, new ConstantReference(constant));
            if (amd64) {
                result.addAnnotation(new ImmediatePatch(pc, offset, width));
            } else {
                var actions = new MovAction[width / Short.BYTES];
                Arrays.fill(actions, MovAction.USED);
                HostedPatchConsumerFactory.factory().newConsumer(result).accept(new MovSequenceAnnotation(pc, actions));
            }
        }
    }

    private static int heapBaseEncoding() {
        var register = ReservedRegisters.singleton().getHeapBaseRegister();
        return register == null ? -1 : register.encoding();
    }

    static boolean validHeapLoad(byte[] code, int size, int pc, int heapRegister) {
        if (pc < 0 || size < 7 || size > code.length || pc > size - 7 || heapRegister < 0 || heapRegister > 15 || (heapRegister & 7) == 4) {
            return false;
        }
        // REX.W, optional register extension, LEA, ModRM with a 32-bit displacement.
        return (code[pc] & 0xfb) == (0x48 | (heapRegister >>> 3)) && code[pc + 1] == (byte) 0x8d && (code[pc + 2] & 0xc7) == (0x80 | (heapRegister & 7)) &&
                        code[pc + 3] == 0 && code[pc + 4] == 0 && code[pc + 5] == 0 && code[pc + 6] == 0;
    }

    // Accept only the compare and move instructions used by the AMD64 backend. Check
    // that the patch starts at the immediate, beyond any SIB and displacement bytes.
    private static boolean hasImmediate(byte[] code, int pc, int offset, int width) {
        int pos = pc;
        int end = pc + offset;
        int rex = 0;
        if ((code[pos] & 0xf0) == 0x40) {
            rex = code[pos++] & 0xff;
        }
        if (pos >= end) {
            return false;
        }
        int op = code[pos++] & 0xff;
        if ((op & 0xf8) == 0xb8) {
            return pos == end && width == ((rex & 8) == 0 ? 4 : 8);
        }
        if (width != 4 || (rex & 8) != 0) {
            return false;
        }
        if (op == 0x3d) {
            return pos == end;
        }
        if ((op != 0xc7 && op != 0x81) || pos >= end) {
            return false;
        }
        int modrm = code[pos++] & 0xff;
        if ((modrm & 0x38) != (op == 0xc7 ? 0 : 0x38)) {
            return false;
        }
        int mod = modrm >>> 6;
        int base = modrm & 7;
        if (mod != 3 && base == 4) {
            if (pos >= end) {
                return false;
            }
            base = code[pos++] & 7;
        }
        int displacement = (mod == 2 || mod == 0 && base == 5) ? 4 : mod == 1 ? 1 : 0;
        return pos + displacement == end;
    }

    static boolean validInstruction(boolean amd64, byte[] code, int size, int pc, int offset, int width) {
        if (pc < 0 || size < width || size > code.length || width != Integer.BYTES && width != Long.BYTES) {
            return false;
        }
        if (amd64) {
            if (offset < 1 || offset > 15 - width || pc > size - offset - width || !hasImmediate(code, pc, offset, width)) {
                return false;
            }
            // The assembler emits 0xDEAD for every half-word of the inline operand.
            for (int i = 0; i < width; i += 2) {
                if (code[pc + offset + i] != (byte) 0xad || code[pc + offset + i + 1] != (byte) 0xde) {
                    return false;
                }
            }
            return true;
        }
        if (offset != 0 || (pc & 3) != 0 || pc > size - width * 2) {
            return false;
        }
        // AArch64MacroAssembler emits MOVZ followed by one or three MOVKs to the same register.
        int register = code[pc] & 31;
        if (register == 31) {
            return false;
        }
        for (int i = 0; i < width / 2; i++) {
            int pos = pc + i * 4;
            int actual = (code[pos] & 255) | ((code[pos + 1] & 255) << 8) | ((code[pos + 2] & 255) << 16) | (code[pos + 3] << 24);
            int opcode = (width == 8 ? 0x80000000 : 0) | (i == 0 ? 0x52800000 : 0x72800000);
            if (actual != (opcode | (i << 21) | (0xdead << 5) | register)) {
                return false;
            }
        }
        return true;
    }

    private static final class ImmediatePatch extends CompilationResult.CodeAnnotation implements HostedPatcher {
        private final int offset;
        private final int width;

        ImmediatePatch(int pc, int offset, int width) {
            super(pc);
            this.offset = offset;
            this.width = width;
        }

        @Override
        public void patch(int compStart, int relative, byte[] code) {
            throw VMError.shouldNotReachHere("A hub needs an image heap relocation");
        }

        @Override
        public void relocate(Reference ref, RelocatableBuffer codeBuffer, int compStart) {
            codeBuffer.addRelocationWithoutAddend(compStart + getPosition() + offset, RelocationKind.getDirect(width), ref);
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }
    }
}
