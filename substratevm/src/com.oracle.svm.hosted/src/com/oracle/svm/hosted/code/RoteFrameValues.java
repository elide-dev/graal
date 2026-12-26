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

import org.graalvm.collections.Equivalence;

import com.oracle.graal.pointsto.heap.ImageHeapInstance;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.meta.CompressedNullConstant;
import com.oracle.svm.hosted.meta.HostedMethod;

import jdk.graal.compiler.core.common.LIRKind;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.code.RegisterValue;
import jdk.vm.ci.code.StackLockValue;
import jdk.vm.ci.code.StackSlot;
import jdk.vm.ci.code.VirtualObject;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaValue;
import jdk.vm.ci.meta.PrimitiveConstant;
import jdk.vm.ci.meta.Value;

/**
 * The Java type of a debug slot, the machine representation of its value, and whether the
 * collector tracks that value are distinct. Preserve all three. Register numbers refer to
 * the target's register file, never to a Java object or an assembler encoding.
 */
final class RoteFrameValues {
    private static final int PRIMITIVE = 1;
    private static final int NULL = 2;
    private static final int COMPRESSED_NULL = 3;
    private static final int STACK = 4;
    private static final int REGISTER = 5;
    private static final int VIRTUAL = 6;
    private static final int HEAP_INSTANCE = 7;
    private static final int PLAIN = 0;
    private static final int REFERENCE = 1;
    private static final int COMPRESSED = 2;
    private static final int MAX_OFFSET = 1 << 20;
    private static final JavaKind[] KINDS = JavaKind.values();
    private static final JavaKind[] SCALARS = {JavaKind.Byte, JavaKind.Short, JavaKind.Int, JavaKind.Long, JavaKind.Float, JavaKind.Double};

    private RoteFrameValues() {
    }

    static boolean write(DataOutputStream out, BytecodeFrame frame, VirtualObject[] objects, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        int maxLocks = bindings == null ? 0 : bindings.monitors.maxLocks();
        if (frame.numLocks < 0 || frame.numLocks > maxLocks || frame.numLocals < 0 || frame.numStack < 0 || frame.numLocals > 65535 || frame.numStack > 65535 ||
                        frame.values == null || frame.values.length != frame.numLocals + frame.numStack + frame.numLocks || frame.rethrowException && frame.numStack != 1 ||
                        frame.getSlotKinds() == null || frame.getSlotKinds().length != frame.numLocals + frame.numStack || frame.getBCI() < BytecodeFrame.INVALID_FRAMESTATE_BCI ||
                        frame.numLocals > 0 && (frame.getSlotKinds()[frame.numLocals - 1] == null || frame.getSlotKinds()[frame.numLocals - 1].needsTwoSlots())) {
            return false;
        }
        var arch = SubstrateTarget.getArchitecture();
        var kinds = frame.getSlotKinds();
        var values = frame.numLocks == 0 ? frame.values : Arrays.copyOf(frame.values, kinds.length);
        return writeValues(out, arch, values, kinds, objects, true, bindings == null ? null : bindings.heapObjects) &&
                        writeLocks(out, arch, frame.values, frame.numLocks, remainingLocks(frame.caller(), maxLocks));
    }

    // A frame contains only the monitors acquired at that inlining depth. Locks held
    // by outer frames have already consumed part of the graph's monitor id count.
    static int remainingLocks(BytecodeFrame caller, int maxLocks) {
        int remaining = maxLocks;
        for (var current = caller; current != null && remaining > 0; current = current.caller()) {
            remaining -= current.numLocks;
        }
        return remaining;
    }

    /*
     * SubstrateDebugInfoBuilder appends monitor records after the locals and operand stack.
     * These records have no corresponding slot kind. Only materialized reference owners
     * without a separate lock slot are supported.
     */
    static boolean writeLocks(DataOutputStream out, Architecture arch, JavaValue[] values, int locks, int maxLocks) throws IOException {
        if (locks < 0 || locks > maxLocks || locks > values.length || locks > 255) {
            return false;
        }
        out.writeByte(locks);
        if (locks == 0) {
            return true;
        }
        JavaValue[] owners = new JavaValue[locks];
        JavaKind[] kinds = new JavaKind[locks];
        for (int i = 0; i < locks; i++) {
            if (!(values[values.length - locks + i] instanceof StackLockValue lock) || lock.isEliminated() || !Value.ILLEGAL.equals(lock.getSlot()) ||
                            !(lock.getOwner() instanceof RegisterValue || lock.getOwner() instanceof StackSlot)) {
                return false;
            }
            owners[i] = lock.getOwner();
            kinds[i] = JavaKind.Object;
        }
        return writeValues(out, arch, owners, kinds, null, false);
    }

    static JavaValue[] readLocks(DataInputStream in, Architecture arch, JavaValue[] values, int maxLocks) throws IOException {
        int locks = in.readUnsignedByte();
        if (locks > maxLocks) {
            throw new IOException("Too many precompiled monitor records");
        }
        if (locks == 0) {
            return values;
        }
        JavaValue[] owners = new JavaValue[locks];
        JavaKind[] kinds = new JavaKind[locks];
        readValues(in, arch, owners, kinds, null, false);
        JavaValue[] result = Arrays.copyOf(values, values.length + locks);
        for (int i = 0; i < locks; i++) {
            if (kinds[i] != JavaKind.Object || !(owners[i] instanceof RegisterValue || owners[i] instanceof StackSlot)) {
                throw new IOException("Invalid precompiled monitor owner");
            }
            result[values.length + i] = new StackLockValue(owners[i], Value.ILLEGAL, false);
        }
        return result;
    }

    static boolean writeValues(DataOutputStream out, Architecture arch, JavaValue[] values, JavaKind[] kinds) throws IOException {
        return writeValues(out, arch, values, kinds, null, true);
    }

    static boolean writeValues(DataOutputStream out, Architecture arch, JavaValue[] values, JavaKind[] kinds, VirtualObject[] objects, boolean frame) throws IOException {
        return writeValues(out, arch, values, kinds, objects, frame, null);
    }

    private static boolean writeValues(DataOutputStream out, Architecture arch, JavaValue[] values, JavaKind[] kinds, VirtualObject[] objects, boolean frame,
                    RoteHeapConstants heap) throws IOException {
        if (values.length != kinds.length) {
            return false;
        }
        for (int i = 0; i < values.length; i++) {
            JavaKind slot = kinds[i];
            JavaValue value = values[i];
            if (slot == null || slot == JavaKind.Void || frame && slot.needsTwoSlots() && (i + 1 == values.length || kinds[i + 1] != JavaKind.Illegal)) {
                return false;
            }
            out.writeByte(slot.ordinal());
            if (slot == JavaKind.Illegal) {
                if (!Value.ILLEGAL.equals(value)) {
                    return false;
                }
            } else if (Equivalence.IDENTITY.equals(value, JavaConstant.NULL_POINTER) || Equivalence.IDENTITY.equals(value, CompressedNullConstant.COMPRESSED_NULL)) {
                if (!slot.isObject()) {
                    return false;
                }
                out.writeByte(Equivalence.IDENTITY.equals(value, JavaConstant.NULL_POINTER) ? NULL : COMPRESSED_NULL);
            } else if (value instanceof ImageHeapInstance instance) {
                // Only live, uncompressed references already identified at the graph checkpoint
                // may appear in locals or on the operand stack. Locks and virtual fields pass no heap.
                int index = heap == null ? -1 : heap.instanceSlot(instance);
                if (!slot.isObject() || index < 0 || index > 255) {
                    return false;
                }
                out.writeByte(HEAP_INSTANCE);
                out.writeByte(index);
            } else if (value instanceof VirtualObject object) {
                int id = object.getId();
                if (!slot.isObject() || objects == null || id < 0 || id >= objects.length || !Equivalence.IDENTITY.equals(objects[id], object)) {
                    return false;
                }
                out.writeByte(VIRTUAL);
                out.writeByte(id);
            } else if (value instanceof PrimitiveConstant constant) {
                JavaKind kind = constant.getJavaKind();
                if (!kind.isPrimitive() || kind.getStackKind() != slot.getStackKind() || JavaConstant.forPrimitive(kind, constant.getRawValue()).getRawValue() != constant.getRawValue()) {
                    return false;
                }
                out.writeByte(PRIMITIVE);
                out.writeByte(kind.ordinal());
                out.writeLong(constant.getRawValue());
            } else if (value instanceof StackSlot stack) {
                out.writeByte(STACK);
                if (!writeKind(out, arch, slot, stack) || !validOffset(stack.getRawOffset(), stack.getRawAddFrameSize())) {
                    return false;
                }
                out.writeInt(stack.getRawOffset());
                out.writeBoolean(stack.getRawAddFrameSize());
            } else if (value instanceof RegisterValue registerValue) {
                Register register = registerValue.getRegister();
                out.writeByte(REGISTER);
                if (!writeKind(out, arch, slot, registerValue) || register.number < 0 || register.number >= arch.getRegisters().size() ||
                                !Equivalence.IDENTITY.equals(arch.getRegisters().get(register.number), register) || !arch.canStoreValue(register.getRegisterCategory(), registerValue.getPlatformKind())) {
                    return false;
                }
                out.writeInt(register.number);
                out.writeUTF(register.name);
            } else {
                // Other heap constants and lock records have no representation here.
                return false;
            }
        }
        return true;
    }

    private static boolean validOffset(int offset, boolean addFrameSize) {
        return offset >= (addFrameSize ? -MAX_OFFSET : 0) && offset <= MAX_OFFSET;
    }

    static void validateOffsets(BytecodeFrame frame, VirtualObject[] objects, int totalFrameSize) throws IOException {
        for (var current = frame; current != null; current = current.caller()) {
            validateOffsets(current.values, totalFrameSize);
        }
        if (objects != null) {
            for (var object : objects) {
                validateOffsets(object.getValues(), totalFrameSize);
            }
        }
    }

    private static void validateOffsets(JavaValue[] values, int totalFrameSize) throws IOException {
        // StackSlot.getOffset requires a positive frame size for relative slots and a nonnegative
        // resolved offset. Positive relative offsets designate slots in the caller's frame.
        for (var value : values) {
            JavaValue location = value instanceof StackLockValue lock ? lock.getOwner() : value;
            if (location instanceof StackSlot slot && slot.getRawAddFrameSize() && (totalFrameSize <= 0 || slot.getRawOffset() < -totalFrameSize)) {
                throw new IOException("Invalid frame-relative precompiled stack offset");
            }
        }
    }

    private static boolean writeKind(DataOutputStream out, Architecture arch, JavaKind slot, Value value) throws IOException {
        if (value.getValueKind().getClass() != LIRKind.class) {
            return false;
        }
        var kind = value.getValueKind(LIRKind.class);
        if (kind.isDerivedReference() || kind.isUnknownReference() || kind.getPlatformKind().getVectorLength() != 1 || slot.isObject() != kind.isReference(0)) {
            return false;
        }
        for (JavaKind scalar : SCALARS) {
            if (arch.getPlatformKind(scalar) == kind.getPlatformKind()) {
                int tag = kind.isValue() ? PLAIN : kind.isCompressedReference(0) ? COMPRESSED : REFERENCE;
                if (!compatible(slot, scalar, tag)) {
                    return false;
                }
                out.writeByte(scalar.ordinal());
                out.writeByte(tag);
                return true;
            }
        }
        return false;
    }

    private static boolean compatible(JavaKind slot, JavaKind scalar, int tag) {
        return switch (tag) {
            case PLAIN -> scalar.getStackKind() == slot.getStackKind();
            case REFERENCE -> slot.isObject() && scalar == JavaKind.Long;
            case COMPRESSED -> slot.isObject() && (scalar == JavaKind.Int || scalar == JavaKind.Long);
            default -> false;
        };
    }

    static BytecodeFrame read(DataInputStream in, BytecodeFrame caller, HostedMethod method, int bci, int locals, int stack, boolean rethrow, boolean during, VirtualObject[] objects,
                    CompilationGraphFingerprint.Bindings bindings) throws IOException {
        int maxLocks = bindings == null ? 0 : bindings.monitors.maxLocks();
        if (locals < 0 || locals > 65535 || stack < 0 || stack > 65535 || rethrow && stack != 1 ||
                        bci < BytecodeFrame.INVALID_FRAMESTATE_BCI || method.getCodeSize() != 0 && bci >= method.getCodeSize()) {
            throw new IOException("Invalid precompiled bytecode frame");
        }
        var values = new JavaValue[locals + stack];
        var kinds = new JavaKind[values.length];
        readValues(in, SubstrateTarget.getArchitecture(), values, kinds, objects, true, bindings == null ? null : bindings.heapObjects);
        if (locals > 0 && kinds[locals - 1].needsTwoSlots()) {
            throw new IOException("Two-slot local extends into precompiled operand stack");
        }
        var allValues = readLocks(in, SubstrateTarget.getArchitecture(), values, remainingLocks(caller, maxLocks));
        return new BytecodeFrame(caller, method, bci, rethrow, during, allValues, kinds, locals, stack, allValues.length - values.length);
    }

    private static JavaKind readKind(DataInputStream in) throws IOException {
        int index = in.readUnsignedByte();
        if (index >= KINDS.length || KINDS[index] == JavaKind.Void) {
            throw new IOException("Invalid precompiled slot kind");
        }
        return KINDS[index];
    }

    static void readValues(DataInputStream in, Architecture arch, JavaValue[] values, JavaKind[] kinds) throws IOException {
        readValues(in, arch, values, kinds, null, true);
    }

    static void readValues(DataInputStream in, Architecture arch, JavaValue[] values, JavaKind[] kinds, VirtualObject[] objects, boolean frame) throws IOException {
        readValues(in, arch, values, kinds, objects, frame, null);
    }

    private static void readValues(DataInputStream in, Architecture arch, JavaValue[] values, JavaKind[] kinds, VirtualObject[] objects, boolean frame,
                    RoteHeapConstants heap) throws IOException {
        if (values.length != kinds.length) {
            throw new IOException("Invalid precompiled frame value count");
        }
        for (int i = 0; i < values.length; i++) {
            JavaKind slot = readKind(in);
            if (frame && (slot.needsTwoSlots() && i + 1 == values.length || i > 0 && kinds[i - 1].needsTwoSlots() && slot != JavaKind.Illegal)) {
                throw new IOException("Invalid two-slot value in precompiled frame");
            }
            kinds[i] = slot;
            if (slot == JavaKind.Illegal) {
                values[i] = Value.ILLEGAL;
                continue;
            }
            int form = in.readUnsignedByte();
            if (form == HEAP_INSTANCE) {
                int index = in.readUnsignedByte();
                var live = heap == null ? null : heap.instanceAt(index);
                if (!slot.isObject() || live == null) {
                    throw new IOException("Unbound image heap frame reference");
                }
                values[i] = live;
            } else if (form == VIRTUAL) {
                int id = in.readUnsignedByte();
                if (!slot.isObject() || objects == null || id >= objects.length || objects[id] == null) {
                    throw new IOException("Unbound precompiled virtual object");
                }
                values[i] = objects[id];
            } else if (form == PRIMITIVE) {
                JavaKind kind = readKind(in);
                long raw = in.readLong();
                if (!kind.isPrimitive() || kind.getStackKind() != slot.getStackKind() || JavaConstant.forPrimitive(kind, raw).getRawValue() != raw) {
                    throw new IOException("Invalid precompiled constant");
                }
                values[i] = JavaConstant.forPrimitive(kind, raw);
            } else if ((form == NULL || form == COMPRESSED_NULL) && slot.isObject()) {
                values[i] = form == NULL ? JavaConstant.NULL_POINTER : CompressedNullConstant.COMPRESSED_NULL;
            } else if (form == STACK || form == REGISTER) {
                JavaKind scalar = readKind(in);
                int tag = in.readUnsignedByte();
                if (!scalar.isPrimitive() || scalar == JavaKind.Boolean || scalar == JavaKind.Char || !compatible(slot, scalar, tag)) {
                    throw new IOException("Invalid precompiled location kind");
                }
                var platform = arch.getPlatformKind(scalar);
                var kind = switch (tag) {
                    case PLAIN -> LIRKind.value(platform);
                    case REFERENCE -> LIRKind.reference(platform);
                    case COMPRESSED -> LIRKind.compressedReference(platform);
                    default -> throw new IOException("Unknown reference kind");
                };
                if (form == STACK) {
                    int offset = in.readInt();
                    boolean addFrameSize = in.readBoolean();
                    if (!validOffset(offset, addFrameSize)) {
                        throw new IOException("Invalid precompiled stack offset");
                    }
                    values[i] = StackSlot.get(kind, offset, addFrameSize);
                } else {
                    int number = in.readInt();
                    if (number < 0 || number >= arch.getRegisters().size()) {
                        throw new IOException("Invalid precompiled register");
                    }
                    var register = arch.getRegisters().get(number);
                    if (register.number != number || !register.name.equals(in.readUTF()) || !arch.canStoreValue(register.getRegisterCategory(), platform)) {
                        throw new IOException("Incompatible precompiled register");
                    }
                    values[i] = register.asValue(kind);
                }
            } else {
                throw new IOException("Invalid precompiled value");
            }
        }
    }
}
