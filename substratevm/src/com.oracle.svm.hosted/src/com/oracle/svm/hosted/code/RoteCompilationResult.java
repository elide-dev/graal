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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.deopt.DeoptEntryInfopoint;
import com.oracle.svm.core.graal.code.SharedCompilationResult;
import com.oracle.svm.core.graal.code.SubstrateBackend.SubstrateMarkId;
import com.oracle.svm.core.graal.code.SubstrateCompilationResult;
import com.oracle.svm.core.heap.SubstrateReferenceMap;
import com.oracle.svm.core.snippets.ImplicitExceptions;
import com.oracle.svm.hosted.image.RelocatableBuffer;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.code.CompilationResult;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.DebugInfo;
import jdk.vm.ci.code.VirtualObject;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.code.site.Reference;

/**
 * Relocatable representation of an ordinary hosted compilation, before Native Image assigns
 * addresses. No serialized Java objects, class loading, or image heap pointers. An unsupported
 * patch, debug value, or calling convention makes the entire compilation ineligible.
 */
final class RoteCompilationResult {
    private static final int LIMIT = 1024 * 1024;
    private static final int MAX_FRAMES = 64;

    private RoteCompilationResult() {
    }

    static String key(HostedMethod method) {
        return JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()) + "." + method.getName() + method.getSignature().toMethodDescriptor() + (method.isDeoptTarget() ? "#deopt" : "");
    }

    // Lowering can introduce new calls, e.g., an overflow slow path. Their ABI is not
    // necessarily included in the encoded input graph. Word types can also have a different
    // storage kind than the Java reference kind in the method descriptor.
    private static String methodBinding(HostedMethod method) {
        if (!(method.isOriginalMethod() || method.isDeoptTarget()) || method.isEntryPoint() || method.getCallingConventionKind().isCustom()) {
            return null;
        }
        var owner = method.getDeclaringClass();
        String origin = CompilationGraphFingerprint.origin(owner);
        // ImplicitExceptions has @FactoryMethodMarker and is excluded from general core
        // graph reuse. Lowering can still call its registered slow paths, e.g. for a null
        // getClass receiver. Bind only foreign call targets on the exact guest SDK class.
        if (origin == null && method.isForeignCallTarget() && GuestAccess.get().lookupType(ImplicitExceptions.class).equals(owner.getWrapped().getWrapped())) {
            origin = "sdk/implicit-exception";
        }
        if (origin == null) {
            return null;
        }
        var signature = method.getSignature();
        var result = new StringBuilder(origin).append('/').append(method.getCallingConventionKind().name()).append('/').append(method.getModifiers())
                        .append('/').append(method.hasCalleeSavedRegisters()).append('/').append(method.getCodeSize()).append('/');
        if (!method.isStatic()) {
            result.append(owner.getStorageKind().getTypeChar());
        }
        for (int i = 0; i < signature.getParameterCount(false); i++) {
            result.append(signature.getParameterType(i).getStorageKind().getTypeChar());
        }
        return result.append(')').append(signature.getReturnType().getStorageKind().getTypeChar()).toString();
    }

    private static boolean writeMethod(DataOutputStream out, HostedMethod method) throws IOException {
        String binding = methodBinding(method);
        if (binding == null) {
            return false;
        }
        out.writeUTF(key(method));
        out.writeUTF(binding);
        return true;
    }

    private static HostedMethod readMethod(DataInputStream in, Map<String, HostedMethod> symbols) throws IOException {
        var target = symbols.get(in.readUTF());
        if (target == null || !in.readUTF().equals(methodBinding(target))) {
            throw new IOException("Unresolved method in precompiled code");
        }
        return target;
    }

    static Map<Integer, CompilationResult.CodeAnnotation> callPatches(CompilationResult result) {
        Map<Integer, CompilationResult.CodeAnnotation> patches = new HashMap<>();
        for (var annotation : result.getCodeAnnotations()) {
            // AArch64 emits prologue and epilogue comments even without disassembly enabled.
            // Comments may share a PC with a patch and have no effect on generated code.
            if (annotation instanceof CompilationResult.CodeComment) {
                continue;
            }
            if (!(annotation instanceof HostedPatcher || annotation instanceof HostedImageHeapConstantPatch) || patches.put(annotation.getPosition(), annotation) != null) {
                return null;
            }
        }
        return patches;
    }

    static byte[] encode(HostedMethod method, CompilationResult result, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        String architecture = SubstrateTarget.getArchitecture().getName();
        if (!supported(architecture) || !(result instanceof SharedCompilationResult shared) || result.getTargetCodeSize() <= 0 || result.getTargetCodeSize() > LIMIT ||
                        result.getEntryBCI() != -1 || result.getBytecodeSize() < 0 ||
                        result.getAssumptions() != null || result.getSpeculationLog() != null || result.getCustomStackArea() != null ||
                        result.hasUnsafeAccess() != bindings.unsafeAccess || !result.getSourceMappings().isEmpty() ||
                        result.getDataSection().iterator().hasNext() || result.getMethodDependencies() == null || result.getMethodDependencies().length != 1 ||
                        !method.equals(result.getRootMethod()) || !RoteDeoptTargets.valid(method, result) || shared.hasDeoptSlot() || result instanceof SubstrateCompilationResult) {
            return null;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(result.getTargetCodeSize());
            out.write(result.getTargetCode(), 0, result.getTargetCodeSize());
            out.writeInt(result.getEntryBCI());
            out.writeInt(result.getBytecodeSize());
            out.writeInt(result.getTotalFrameSize());
            out.writeInt(result.getMaxInterpreterFrameSize());
            out.writeInt(SharedCompilationResult.getCodeAlignment(result));
            // The AArch64 backend does not set the separate AMD64 stack frame size.
            if (architecture.equalsIgnoreCase("AMD64")) {
                out.writeInt(shared.getFrameSize());
            }
            out.writeInt(shared.hasFramePointerSaveAreaOffset() ? shared.getFramePointerSaveAreaOffset() : -1);
            out.writeInt(result.getMarks().size());
            for (var mark : result.getMarks()) {
                if (!(mark.id instanceof SubstrateMarkId id)) {
                    return null;
                }
                out.writeInt(mark.pcOffset);
                out.writeUTF(id.name());
            }
            out.writeInt(result.getExceptionHandlers().size());
            for (var handler : result.getExceptionHandlers()) {
                out.writeInt(handler.pcOffset);
                out.writeInt(handler.handlerPos);
            }
            var patches = callPatches(result);
            if (patches == null) {
                return null;
            }
            out.writeInt(result.getInfopoints().size());
            for (var point : result.getInfopoints()) {
                if (method.isDeoptTarget()) {
                    out.writeBoolean(point instanceof DeoptEntryInfopoint);
                    if (point instanceof DeoptEntryInfopoint) {
                        out.writeInt(point.pcOffset);
                        if (!writeDebug(out, point.debugInfo, bindings)) {
                            return null;
                        }
                        continue;
                    }
                }
                if (!(point instanceof Call call) || !(call.target instanceof HostedMethod target) || !target.isOriginalMethod() || target.forceIndirectCall() || !writeMethod(out, target)) {
                    return null;
                }
                if (call.direct) {
                    if (!directCall(patches.remove(call.pcOffset), call, result)) {
                        return null;
                    }
                } else if (!bindings.dispatches.contains(target) || patches.containsKey(call.pcOffset) ||
                                !validDispatchInstruction(architecture, call.pcOffset, call.size, result.getTargetCode(), result.getTargetCodeSize())) {
                    return null;
                }
                out.writeBoolean(call.direct);
                out.writeInt(call.pcOffset);
                out.writeInt(call.size);
                out.writeBoolean(result.isValidCallDeoptimizationState(call));
                out.writeBoolean(call.debugInfo != null);
                if (call.debugInfo != null && !writeDebug(out, call.debugInfo, bindings)) {
                    return null;
                }
            }
            if (!RoteHeapPatches.write(out, result, patches, bindings, architecture) || !patches.isEmpty()) {
                return null;
            }
        }
        if (bytes.size() > LIMIT) {
            return null;
        }
        byte[] archive = bytes.toByteArray();
        if (bindings.staticFields != null && !bindings.staticFields.normalize(result, archive)) {
            return null;
        }
        return archive;
    }

    private static boolean writeDebug(DataOutputStream out, DebugInfo info, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        if (info.getCalleeSaveInfo() != null || !info.hasFrame() ||
                        !(info.getReferenceMap() instanceof SubstrateReferenceMap refs) || !refs.hasNoDerivedOffsets()) {
            return false;
        }
        var objects = info.getVirtualObjectMapping();
        if (!RoteVirtualObjects.write(out, objects, bindings == null ? List.of() : bindings.virtualLayouts) || !writeFrame(out, info.frame(), 0, objects, bindings) ||
                        !RoteVirtualObjects.reachable(info.frame(), objects)) {
            return false;
        }
        var iterator = refs.getOffsets();
        while (iterator.hasNext()) {
            out.writeBoolean(true);
            out.writeBoolean(iterator.isNextCompressed());
            out.writeInt(iterator.nextInt());
        }
        out.writeBoolean(false);
        return true;
    }

    private static boolean writeFrame(DataOutputStream out, BytecodeFrame frame, int depth, VirtualObject[] objects, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        out.writeBoolean(frame != null);
        if (frame == null) {
            return true;
        }
        if (depth >= MAX_FRAMES || !writeFrame(out, frame.caller(), depth + 1, objects, bindings) ||
                        !(frame.getMethod() instanceof HostedMethod owner) || !writeMethod(out, owner)) {
            return false;
        }
        out.writeInt(frame.getBCI());
        out.writeInt(frame.numLocals);
        out.writeInt(frame.numStack);
        out.writeBoolean(frame.rethrowException);
        out.writeBoolean(frame.duringCall);
        return RoteFrameValues.write(out, frame, objects, bindings);
    }

    private static BytecodeFrame readFrame(DataInputStream in, Map<String, HostedMethod> symbols, int depth, VirtualObject[] objects, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        if (depth >= MAX_FRAMES) {
            throw new IOException("Too many inlined frames");
        }
        var caller = readFrame(in, symbols, depth + 1, objects, bindings);
        var owner = readMethod(in, symbols);
        if (!owner.isOriginalMethod() && (bindings == null || !owner.equals(bindings.deoptTarget))) {
            throw new IOException("Unexpected deoptimization frame");
        }
        return RoteFrameValues.read(in, caller, owner, in.readInt(), in.readInt(), in.readInt(), in.readBoolean(), in.readBoolean(), objects, bindings);
    }

    private static DebugInfo readDebug(DataInputStream in, Map<String, HostedMethod> symbols, CompilationGraphFingerprint.Bindings bindings, int totalFrameSize) throws IOException {
        var objects = RoteVirtualObjects.read(in, bindings == null ? List.of() : bindings.virtualLayouts);
        var frame = readFrame(in, symbols, 0, objects, bindings);
        if (frame == null || !RoteVirtualObjects.reachable(frame, objects)) {
            throw new IOException("Missing bytecode frame or unreachable virtual object");
        }
        RoteFrameValues.validateOffsets(frame, objects, totalFrameSize);
        var info = new DebugInfo(frame, objects);
        var refs = new SubstrateReferenceMap();
        int nextMin = -LIMIT;
        while (in.readBoolean()) {
            boolean compressed = in.readBoolean();
            int offset = in.readInt();
            if (offset < nextMin || offset > LIMIT) {
                throw new IOException("Invalid reference map");
            }
            refs.markReferenceAtOffset(offset, compressed);
            nextMin = offset + (compressed ? ObjectLayout.singleton().getReferenceSize() : FrameAccess.uncompressedReferenceSize());
        }
        info.setReferenceMap(refs);
        return info;
    }

    private static int bounded(DataInputStream in, int max) throws IOException {
        int value = in.readInt();
        if (value < 0 || value > max) {
            throw new IOException("Invalid code metadata");
        }
        return value;
    }

    static void decode(HostedMethod method, SharedCompilationResult result, byte[] data, Map<String, HostedMethod> symbols, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        readBody(result, data, symbols, SubstrateTarget.getArchitecture().getName(), bindings);
        if (!RoteDeoptTargets.valid(method, result)) {
            throw new IOException("Invalid deoptimization target frames");
        }
        result.setMethodDependencies(method, List.of());
    }

    static void readBody(SharedCompilationResult result, byte[] data, Map<String, HostedMethod> symbols, String architecture) throws IOException {
        readBody(result, data, symbols, architecture, null);
    }

    private static void readBody(SharedCompilationResult result, byte[] data, Map<String, HostedMethod> symbols, String architecture, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        if (!supported(architecture) || data.length > LIMIT) {
            throw new IOException("Unsupported target or oversized compilation");
        }
        boolean amd64 = architecture.equalsIgnoreCase("AMD64");
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            int size = in.readInt();
            if (size <= 0 || size > in.available() || !amd64 && (size & 3) != 0) {
                throw new IOException("Invalid target code size");
            }
            result.setTargetCode(in.readNBytes(size), size);
            if (in.readInt() != -1) {
                throw new IOException("Unexpected OSR entry in precompiled code");
            }
            result.setEntryBCI(-1);
            result.setHasUnsafeAccess(bindings != null && bindings.unsafeAccess);
            result.setBytecodeSize(bounded(in, Integer.MAX_VALUE));
            int totalFrameSize = bounded(in, LIMIT);
            result.setTotalFrameSize(totalFrameSize);
            int maxInterpreterFrameSize = in.readInt();
            if (maxInterpreterFrameSize < -1 || maxInterpreterFrameSize > LIMIT) {
                throw new IOException("Invalid interpreter frame size");
            }
            result.setMaxInterpreterFrameSize(maxInterpreterFrameSize);
            int alignment = bounded(in, 65536);
            if (Integer.bitCount(alignment) != 1) {
                throw new IOException("Invalid code alignment");
            }
            result.setCodeAlignment(alignment);
            if (amd64) {
                result.setFrameSize(bounded(in, totalFrameSize));
            }
            int framePointer = in.readInt();
            if (framePointer != -1) {
                if (!amd64 || framePointer < 0 || framePointer > totalFrameSize - Long.BYTES) {
                    throw new IOException("Invalid frame pointer save area");
                }
                result.setFramePointerSaveAreaOffset(framePointer);
            }
            boolean hasPrologue = false;
            for (int n = bounded(in, in.available()); n > 0; n--) {
                int pc = bounded(in, size);
                SubstrateMarkId mark;
                try {
                    mark = SubstrateMarkId.valueOf(in.readUTF());
                } catch (IllegalArgumentException e) {
                    throw new IOException("Unknown precompiled code mark", e);
                }
                if (mark == SubstrateMarkId.PROLOGUE_START) {
                    if (hasPrologue || pc == size) {
                        throw new IOException("Invalid prologue start");
                    }
                    hasPrologue = true;
                }
                result.recordMark(pc, mark);
            }
            int handlerCount = bounded(in, in.available() / (2 * Integer.BYTES));
            Map<Integer, Integer> handlers = handlerCount > 1 ? new HashMap<>() : null;
            for (int n = handlerCount; n > 0; n--) {
                int pc = bounded(in, size);
                int handler = bounded(in, size - 1);
                if (handlers != null) {
                    Integer prior = handlers.putIfAbsent(pc, handler);
                    if (prior != null && prior != handler) {
                        throw new IOException("Conflicting exception handlers");
                    }
                }
                result.recordExceptionHandler(pc, handler);
            }
            int callCount = bounded(in, size / (amd64 ? 2 : 4));
            BitSet patched = new BitSet();
            for (int n = callCount; n > 0; n--) {
                if (bindings != null && bindings.deoptTarget != null && in.readBoolean()) {
                    int entryPC = bounded(in, size - 1);
                    result.addInfopoint(new DeoptEntryInfopoint(entryPC, readDebug(in, symbols, bindings, totalFrameSize)));
                    continue;
                }
                HostedMethod target = readMethod(in, symbols);
                if (!target.isOriginalMethod()) {
                    throw new IOException("Invalid call to deoptimization target");
                }
                int kind = in.readUnsignedByte();
                boolean direct = kind == 1;
                int pc = bounded(in, size);
                int length = bounded(in, 6);
                if (kind > 1 || target.forceIndirectCall()) {
                    throw new IOException("Invalid call kind");
                }
                if (direct) {
                    if (!validInstruction(architecture, pc, length, result.getTargetCode(), size)) {
                        throw new IOException("Invalid direct call");
                    }
                } else if (bindings == null || !bindings.dispatches.contains(target) || !validDispatchInstruction(architecture, pc, length, result.getTargetCode(), size)) {
                    throw new IOException("Invalid virtual dispatch");
                }
                claimPatch(patched, pc, length);
                boolean valid = in.readBoolean();
                var call = result.recordCall(pc, length, target, in.readBoolean() ? readDebug(in, symbols, bindings, totalFrameSize) : null, direct);
                if (!valid) {
                    result.recordCallInvalidForDeoptimization(call);
                }
                // Indirect calls keep their live dispatch target for ensureCalleesCompiled,
                // but load the address from the receiver and have no call displacement.
                if (direct) {
                    result.addAnnotation(new CallPatch(pc, length));
                }
            }
            RoteHeapPatches.read(in, result, patched, bindings, amd64);
            if (in.available() != 0) {
                throw new IOException("Trailing target metadata");
            }
        }
    }

    private static boolean supported(String architecture) {
        return architecture.equalsIgnoreCase("AMD64") || architecture.equalsIgnoreCase("AArch64");
    }

    static void claimPatch(BitSet patched, int pc, int length) throws IOException {
        int next = patched.nextSetBit(pc);
        if (next >= 0 && next < pc + length) {
            throw new IOException("Overlapping precompiled patch sites");
        }
        patched.set(pc, pc + length);
    }

    private static boolean directCall(CompilationResult.CodeAnnotation annotation, Call call, CompilationResult result) {
        int pc = call.pcOffset;
        String architecture = SubstrateTarget.getArchitecture().getName();
        if (annotation == null || !validInstruction(architecture, pc, call.size, result.getTargetCode(), result.getTargetCodeSize())) {
            return false;
        }
        if (annotation instanceof CallPatch patch) {
            return patch.size == call.size;
        }
        return !architecture.equalsIgnoreCase("AMD64") || annotation instanceof HostedPatcher.ContiguousOperandPatchSite patch && patch.instructionPosition() == pc &&
                        patch.operandSize() == 4 && patch.operandPosition() == pc + call.size - 4 && patch.nextInstructionPosition() == pc + call.size;
    }

    static boolean validDispatchInstruction(String architecture, int pc, int size, byte[] code, int limit) {
        if (pc < 0 || size < 2 || size > 4 || limit < size || limit > code.length || pc > limit - size) {
            return false;
        }
        // SubstrateAMD64NodeLIRBuilder uses CALL RAX for ordinary Java dispatch.
        // SubstrateAArch64NodeLIRBuilder uses BLR LR. Neither has a relocatable operand.
        if (architecture.equalsIgnoreCase("AMD64")) {
            return size == 2 && code[pc] == (byte) 0xff && code[pc + 1] == (byte) 0xd0;
        }
        return architecture.equalsIgnoreCase("AArch64") && size == 4 && (pc & 3) == 0 &&
                        code[pc] == (byte) 0xc0 && code[pc + 1] == 0x03 && code[pc + 2] == 0x3f && code[pc + 3] == (byte) 0xd6;
    }

    static boolean validInstruction(String architecture, int pc, int size, byte[] code, int limit) {
        if (pc < 0 || size < 4 || size > 6 || limit < size || limit > code.length || pc > limit - size) {
            return false;
        }
        if (architecture.equalsIgnoreCase("AMD64")) {
            // Only rel32 CALL and near conditional branch to a slow path.
            return (size == 5 && code[pc] == (byte) 0xe8 || size == 6 && code[pc] == 0x0f && (code[pc + 1] & 0xf0) == 0x80) &&
                            code[pc + size - 4] == 0 && code[pc + size - 3] == 0 && code[pc + size - 2] == 0 && code[pc + size - 1] == 0;
        }
        return architecture.equalsIgnoreCase("AArch64") && size == 4 && (pc & 3) == 0 &&
                        (code[pc + 3] & 0x7c) == 0x14 && code[pc] == 0 && code[pc + 1] == 0 && code[pc + 2] == 0 && (code[pc + 3] & 3) == 0;
    }

    /** Patches only a relative branch. The normal image layout code chooses any trampoline. */
    static final class CallPatch extends CompilationResult.CodeAnnotation implements HostedPatcher {
        private final int size;

        CallPatch(int pc, int size) {
            super(pc);
            this.size = size;
        }

        @Override
        public void patch(int compStart, int relative, byte[] code) {
            int value;
            if (size == 4) {
                VMError.guarantee((relative & 3) == 0 && relative >= -(1 << 27) && relative < (1 << 27), "Branch out of range");
                value = (code[getPosition() + 3] & 0xfc) << 24 | (relative >> 2 & 0x03ff_ffff);
            } else {
                value = relative - size;
            }
            for (int i = 0; i < 4; i++) {
                code[getPosition() + size - 4 + i] = (byte) (value >>> (8 * i));
            }
        }

        @Override
        public boolean equals(Object obj) {
            return obj == this;
        }

        @Override
        public void relocate(Reference ref, RelocatableBuffer codeBuffer, int compStart) {
            throw VMError.shouldNotReachHere("Direct calls cannot be data relocations");
        }
    }
}
