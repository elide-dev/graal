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
package com.oracle.graal.pointsto.flow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.collections.Equivalence;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecode;
import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecodeProvider;
import jdk.graal.compiler.core.common.calc.CanonicalCondition;
import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.Stamp;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.GraphState;
import jdk.graal.compiler.nodes.Invoke;
import jdk.graal.compiler.nodes.LoopBeginNode;
import jdk.graal.compiler.nodes.MergeNode;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ProfileData.ProfileSource;
import jdk.graal.compiler.nodes.calc.IntegerBelowNode.BelowOp;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode.LessThanOp;
import jdk.graal.compiler.nodes.extended.BytecodeExceptionNode;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Graph bindings for the experimental parser cache and the encoded graph probe.
 * Resolving a recipe must never initiate class loading or add an element to the analysis universe.
 */
public final class GraphSymbols {
    private static final Object AMBIGUOUS = new Object();
    private static final byte[] EMPTY = new byte[0];
    private static final int METHOD = 1;
    private static final int FIELDS = 2;
    private static final int INVOKE = 3;
    private static final int STAMP = 4;
    private static final int PAIR = 5;
    private static final int PRIMITIVE = 6;
    private static final int NULL = 7;
    private static final int POSITION = 8;
    private static final int LIST = 9;
    private static final int TYPE = 10;
    private static final int FIELD = 11;
    private static final int LOCATION = 12;
    private static final int BYTECODE = 13;
    private static final int BRANCH = 14;
    private static final int ENUM = 15;
    private static final int EMPTY_SLOT = 16;
    private static final int STAGES = 17;
    private static final int CLASS_LITERAL = 18;
    private static final int COMPILER_OBJECT = 19;
    private static final Object REPRESENTED_NULL = new Object();
    // The position of each enum type is part of the on-disk graph format.
    private static final List<Enum<?>[]> ENUM_VALUES = List.of(GraphState.GuardsStage.values(), FrameState.StackState.values(), Invoke.InlineControl.values(),
                    MergeNode.DuplicationHint.values(), LoopBeginNode.LoopType.values(), LoopBeginNode.SafepointState.values(), BytecodeExceptionNode.BytecodeExceptionKind.values(),
                    JavaKind.values(), MemoryOrderMode.values(), CanonicalCondition.values());
    private final LongAdder indexTime = new LongAdder();
    private final boolean measure;
    private final boolean cpu;
    private final Map<String, Object> symbols = new ConcurrentHashMap<>();
    private final Map<AnalysisType, Object> classLiterals = new ConcurrentHashMap<>();

    public GraphSymbols() {
        this(true);
    }

    GraphSymbols(boolean measure) {
        this.measure = measure;
        cpu = measure && GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    }

    long indexNanos() {
        return indexTime.sum();
    }

    private long now() {
        return cpu ? GraalServices.getCurrentThreadCpuTime() : measure ? System.nanoTime() : 0;
    }

    void register(String key, Object value) {
        symbols.merge(key, value, (a, b) -> a == b ? a : AMBIGUOUS);
    }

    Object resolve(String key) {
        Object value = symbols.get(key);
        return value == AMBIGUOUS ? null : value;
    }

    public void register(AnalysisType type) {
        long start = now();
        register(JVMCIReflectionUtil.getTypeDescriptor(type), type);
        if (measure) {
            indexTime.add(now() - start);
        }
    }

    static String key(AnalysisMethod method) {
        return JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()) + "." + method.getName() + method.getSignature().toMethodDescriptor();
    }

    public void register(AnalysisMethod method) {
        long start = now();
        register(key(method), method);
        if (measure) {
            indexTime.add(now() - start);
        }
    }

    static String key(AnalysisField field) {
        return JVMCIReflectionUtil.getTypeDescriptor(field.getDeclaringClass()) + "." + field.getName() + ":" + JVMCIReflectionUtil.getTypeDescriptor(field.getType());
    }

    public void register(AnalysisField field) {
        long start = now();
        register(key(field), field);
        if (measure) {
            indexTime.add(now() - start);
        }
    }

    private static ResolvedJavaType representedType(ImageHeapConstant heap) {
        if (heap.isBackedByHostedObject() && JVMCIReflectionUtil.getTypeDescriptor(heap.getType()).equals("Ljava/lang/Class;")) {
            var reflection = heap.getType().getUniverse().getBigbang().getConstantReflectionProvider();
            return reflection.asJavaType(heap);
        }
        return null;
    }

    // Only reuse hubs from earlier parser input snapshots. Calling asJavaClass here could create
    // a new image heap snapshot and change the work performed by the analysis.
    void observe(Object value) {
        if (value instanceof ImageHeapConstant heap && representedType(heap) instanceof AnalysisType type) {
            classLiterals.merge(type, heap, (a, b) -> a == b ? a : AMBIGUOUS);
        } else {
            String key = compilerKey(value);
            if (key != null) {
                register(key, value);
            }
        }
    }

    private static String compilerKey(Object value) {
        if (value instanceof NamedLocationIdentity location) {
            return "location:" + location.isImmutable() + ":" + location;
        }
        if (value != null && (value.getClass() == LessThanOp.class || value.getClass() == BelowOp.class)) {
            return "comparison:" + value.getClass().getName();
        }
        return null;
    }

    void clear() {
        classLiterals.clear();
        symbols.clear();
    }

    private static boolean supported(Stamp stamp) {
        return stamp == null || stamp.getClass() == ObjectStamp.class || stamp instanceof IntegerStamp && stamp.hasValues() ||
                        (stamp.getStackKind().isPrimitive() || stamp.getStackKind() == JavaKind.Void) && stamp.equals(StampFactory.forKind(stamp.getStackKind()));
    }

    private static void writeStamp(DataOutputStream out, Stamp stamp) throws IOException {
        if (stamp instanceof IntegerStamp integer) {
            out.writeUTF("IntegerStamp");
            out.writeInt(integer.getBits());
            out.writeLong(integer.lowerBound());
            out.writeLong(integer.upperBound());
            out.writeLong(integer.mustBeSet());
            out.writeLong(integer.mayBeSet());
            out.writeBoolean(integer.contains(0));
        } else if (stamp instanceof ObjectStamp object) {
            out.writeUTF("Object");
            out.writeUTF(object.type() == null ? "" : JVMCIReflectionUtil.getTypeDescriptor(object.type()));
            out.writeBoolean(object.isExactType());
            out.writeBoolean(object.nonNull());
            out.writeBoolean(object.alwaysNull());
            out.writeBoolean(object.isAlwaysArray());
        } else {
            out.writeUTF(stamp.getStackKind().name());
        }
    }

    private Stamp readStamp(DataInputStream in) throws IOException {
        String kind = in.readUTF();
        if (kind.equals("IntegerStamp")) {
            return IntegerStamp.create(in.readInt(), in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readBoolean());
        }
        if (!kind.equals("Object")) {
            return StampFactory.forKind(JavaKind.valueOf(kind));
        }
        String type = in.readUTF();
        AnalysisType resolved = type.isEmpty() ? null : (AnalysisType) resolve(type);
        boolean exact = in.readBoolean();
        boolean nonNull = in.readBoolean();
        boolean alwaysNull = in.readBoolean();
        boolean array = in.readBoolean();
        if (!type.isEmpty() && resolved == null) {
            return null;
        }
        return new ObjectStamp(resolved, exact, nonNull, alwaysNull, array);
    }

    private static int depth(NodeSourcePosition position) {
        int depth = 0;
        for (var frame = position; frame != null; frame = frame.getCaller()) {
            if ((frame.isPlaceholder() && frame.getCaller() != null) || frame.getSourceLanguage() != null || !(frame.getMethod() instanceof AnalysisMethod method) ||
                            !method.isOriginalMethod() || ++depth > 256) {
                return 0;
            }
        }
        return depth;
    }

    static boolean validPosition(int codeSize, int bci) {
        // Synthetic methods can have no bytecodes, and negative BCIs denote special frames.
        return codeSize == 0 || bci < codeSize;
    }

    private NodeSourcePosition readPosition(DataInputStream in, int depth) throws IOException {
        String name = in.readUTF();
        int bci = in.readInt();
        int marker = in.readUnsignedByte();
        var caller = depth == 1 ? null : readPosition(in, depth - 1);
        var method = (AnalysisMethod) resolve(name);
        if (method == null || (depth > 1 && caller == null) || !validPosition(method.getCodeSize(), bci)) {
            return null;
        }
        return switch (marker) {
            case 0 -> new NodeSourcePosition(caller, method, bci);
            case 1 -> caller == null ? NodeSourcePosition.placeholder(method, bci) : null;
            case 2 -> NodeSourcePosition.substitution(caller, method, bci);
            default -> throw new IOException("Invalid source position marker");
        };
    }

    static byte[] describe(int[] slots, Object[] objects) {
        return describe(slots, objects, null, null);
    }

    private static int enumIndex(Enum<?> value) {
        int ordinal = value.ordinal();
        for (int i = 0; i < ENUM_VALUES.size(); i++) {
            Enum<?>[] constants = ENUM_VALUES.get(i);
            if (ordinal < constants.length && constants[ordinal] == value) {
                return i;
            }
        }
        return -1;
    }

    // A standalone table must describe every slot, including nulls, without observing this
    // method's parsed graph in the consuming VM. Unsupported tables get no early recipe.
    static byte[] describe(int[] slots, Object[] objects, EnumSet<GraphState.StageFlag> flags, Set<String> unsupported) {
        ByteArrayOutputStream bytes = null;
        DataOutputStream out = null;
        try {
            for (int i = 0; i < objects.length; i++) {
                if (flags == null && slots[i] != -1) {
                    continue;
                }
                if (out == null) {
                    bytes = new ByteArrayOutputStream();
                    out = new DataOutputStream(bytes);
                }
                Object value = objects[i];
                int enumType = value instanceof Enum<?> e ? enumIndex(e) : -1;
                if (value == null) {
                    out.writeInt(i);
                    out.writeByte(EMPTY_SLOT);
                } else if (value == flags) {
                    out.writeInt(i);
                    out.writeByte(STAGES);
                    out.writeLong(EncodedGraphProbe.encodeFlags(flags));
                } else if (value instanceof AnalysisType type) {
                    out.writeInt(i);
                    out.writeByte(TYPE);
                    out.writeUTF(JVMCIReflectionUtil.getTypeDescriptor(type));
                } else if (value instanceof AnalysisField field) {
                    out.writeInt(i);
                    out.writeByte(FIELD);
                    out.writeUTF(key(field));
                } else if (value instanceof FieldLocationIdentity location && location.getField() instanceof AnalysisField field) {
                    out.writeInt(i);
                    out.writeByte(LOCATION);
                    out.writeUTF(key(field));
                    out.writeBoolean(location.isImmutable());
                } else if (value instanceof ResolvedJavaMethodBytecode code && value.getClass() == ResolvedJavaMethodBytecode.class &&
                                code.getOrigin() == ResolvedJavaMethodBytecodeProvider.INSTANCE && code.getMethod() instanceof AnalysisMethod method && method.isOriginalMethod()) {
                    out.writeInt(i);
                    out.writeByte(BYTECODE);
                    out.writeUTF(key(method));
                } else if (value instanceof BranchProbabilityData probability) {
                    out.writeInt(i);
                    out.writeByte(BRANCH);
                    out.writeDouble(probability.getDesignatedSuccessorProbability());
                    out.writeUTF(probability.getProfileSource().name());
                } else if (value instanceof Enum<?> e && enumType >= 0) {
                    out.writeInt(i);
                    out.writeByte(ENUM);
                    out.writeByte(enumType);
                    out.writeUTF(e.name());
                } else if (value instanceof AnalysisMethod method && method.isOriginalMethod()) {
                    out.writeInt(i);
                    out.writeByte(METHOD);
                    out.writeUTF(key(method));
                } else if (value instanceof InvokeKind kind) {
                    out.writeInt(i);
                    out.writeByte(INVOKE);
                    out.writeUTF(kind.name());
                } else if (value instanceof StampPair pair && supported(pair.getTrustedStamp()) && supported(pair.getUncheckedStamp())) {
                    out.writeInt(i);
                    out.writeByte(PAIR);
                    writeStamp(out, pair.getTrustedStamp());
                    out.writeBoolean(pair.getUncheckedStamp() != null);
                    if (pair.getUncheckedStamp() != null) {
                        writeStamp(out, pair.getUncheckedStamp());
                    }
                } else if (JavaConstant.NULL_POINTER.equals(value)) {
                    out.writeInt(i);
                    out.writeByte(NULL);
                } else if (value instanceof PrimitiveConstant primitive) {
                    out.writeInt(i);
                    out.writeByte(PRIMITIVE);
                    out.writeUTF(primitive.getJavaKind().name());
                    out.writeLong(primitive.getRawValue());
                } else if (value instanceof NodeSourcePosition position && depth(position) > 0) {
                    out.writeInt(i);
                    out.writeByte(POSITION);
                    out.writeInt(depth(position));
                    for (var frame = position; frame != null; frame = frame.getCaller()) {
                        out.writeUTF(key((AnalysisMethod) frame.getMethod()));
                        out.writeInt(frame.getBCI());
                        out.writeByte(frame.isPlaceholder() ? 1 : frame.isSubstitution() ? 2 : 0);
                    }
                } else if (value instanceof ArrayList<?> list && list.getClass() == ArrayList.class && list.stream().allMatch(v -> v instanceof Boolean || v instanceof Integer)) {
                    out.writeInt(i);
                    out.writeByte(LIST);
                    out.writeInt(list.size());
                    for (Object item : list) {
                        out.writeBoolean(item instanceof Boolean);
                        if (item instanceof Boolean b) {
                            out.writeBoolean(b);
                        } else {
                            out.writeInt((int) item);
                        }
                    }
                } else if (value instanceof Stamp stamp && supported(stamp)) {
                    out.writeInt(i);
                    out.writeByte(STAMP);
                    writeStamp(out, (Stamp) value);
                } else if (value instanceof ResolvedJavaField[] fields && Arrays.stream(fields).allMatch(AnalysisField.class::isInstance)) {
                    out.writeInt(i);
                    out.writeByte(FIELDS);
                    out.writeInt(fields.length);
                    for (var field : fields) {
                        out.writeUTF(key((AnalysisField) field));
                    }
                } else if (flags != null && value instanceof ImageHeapConstant literal && representedType(literal) instanceof AnalysisType type) {
                    out.writeInt(i);
                    out.writeByte(CLASS_LITERAL);
                    out.writeUTF(JVMCIReflectionUtil.getTypeDescriptor(type));
                } else if (flags != null) {
                    String compilerKey = compilerKey(value);
                    if (compilerKey != null) {
                        out.writeInt(i);
                        out.writeByte(COMPILER_OBJECT);
                        out.writeUTF(compilerKey);
                        continue;
                    }
                    String name = value.getClass().getName();
                    if (value instanceof ImageHeapConstant heap) {
                        name += "(" + JVMCIReflectionUtil.getTypeDescriptor(heap.getType()) + ")";
                    }
                    unsupported.add(name);
                }
            }
            return bytes == null || (unsupported != null && !unsupported.isEmpty()) ? EMPTY : bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Object readValue(DataInputStream in) throws IOException {
        return switch (in.readUnsignedByte()) {
            case EMPTY_SLOT -> REPRESENTED_NULL;
            case STAGES -> EncodedGraphProbe.decodeFlags(in.readLong());
            case METHOD, TYPE, FIELD, COMPILER_OBJECT -> resolve(in.readUTF());
            case CLASS_LITERAL -> {
                AnalysisType type = (AnalysisType) resolve(in.readUTF());
                Object literal = type == null ? null : classLiterals.get(type);
                if (literal == AMBIGUOUS) {
                    yield null;
                }
                yield literal;
            }
            case LOCATION -> {
                AnalysisField field = (AnalysisField) resolve(in.readUTF());
                boolean immutable = in.readBoolean();
                if (field == null) {
                    yield null;
                }
                yield new FieldLocationIdentity(field, immutable);
            }
            case BYTECODE -> {
                AnalysisMethod method = (AnalysisMethod) resolve(in.readUTF());
                if (method == null) {
                    yield null;
                }
                yield new ResolvedJavaMethodBytecode(method);
            }
            case BRANCH -> BranchProbabilityData.create(in.readDouble(), ProfileSource.valueOf(in.readUTF()));
            case ENUM -> {
                int index = in.readUnsignedByte();
                String name = in.readUTF();
                if (index >= ENUM_VALUES.size()) {
                    throw new IOException("Unknown graph enum");
                }
                yield Arrays.stream(ENUM_VALUES.get(index)).filter(e -> e.name().equals(name)).findFirst().orElse(null);
            }
            case INVOKE -> InvokeKind.valueOf(in.readUTF());
            case STAMP -> readStamp(in);
            case NULL -> JavaConstant.NULL_POINTER;
            case PRIMITIVE -> JavaConstant.forPrimitive(JavaKind.valueOf(in.readUTF()), in.readLong());
            case POSITION -> {
                int depth = in.readInt();
                if (depth < 1 || depth > 256) {
                    throw new IOException("Invalid source position depth");
                }
                yield readPosition(in, depth);
            }
            case LIST -> {
                int n = in.readInt();
                if (n < 0 || n > in.available() / 2) {
                    throw new IOException("Invalid list size");
                }
                var list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    list.add(in.readBoolean() ? in.readBoolean() : in.readInt());
                }
                yield list;
            }
            case PAIR -> {
                Stamp trusted = readStamp(in);
                boolean hasUnchecked = in.readBoolean();
                Stamp unchecked = hasUnchecked ? readStamp(in) : null;
                if (trusted == null || (hasUnchecked && unchecked == null)) {
                    yield null;
                }
                yield StampPair.create(trusted, unchecked);
            }
            case FIELDS -> {
                int count = in.readInt();
                if (count < 0 || count > in.available() / 2) {
                    throw new IOException("Invalid field count");
                }
                var fields = new ResolvedJavaField[count];
                boolean complete = true;
                for (int i = 0; i < count; i++) {
                    fields[i] = (AnalysisField) resolve(in.readUTF());
                    complete &= fields[i] != null;
                }
                if (!complete) {
                    yield null;
                }
                yield fields;
            }
            default -> throw new IOException("Unknown symbolic graph binding");
        };
    }

    Object[] bind(byte[] bytes, int length) {
        if (bytes.length == 0) {
            return null;
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            Object[] values = new Object[length];
            while (input.available() != 0) {
                int slot = input.readInt();
                if (slot < 0 || slot >= length) {
                    throw new IOException("Invalid graph binding index");
                }
                values[slot] = readValue(input);
            }
            return values;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Object[] bindComplete(byte[] bytes, int length, boolean preserveNulls) {
        Object[] values = bind(bytes, length);
        if (values != null) {
            for (int i = 0; i < length; i++) {
                if (values[i] == null) {
                    return null;
                }
                if (!preserveNulls && values[i] == REPRESENTED_NULL) {
                    values[i] = null;
                }
            }
        }
        return values;
    }

    static boolean matchesTable(Object[] candidate, Object[] values) {
        if (candidate == null || candidate.length != values.length) {
            return false;
        }
        for (int i = 0; i < candidate.length; i++) {
            if (candidate[i] == REPRESENTED_NULL && values[i] == null) {
                candidate[i] = null;
            } else if (!matches(candidate[i], values[i])) {
                return false;
            }
        }
        return true;
    }

    static boolean matches(Object candidate, Object value) {
        if (candidate == null || value == null || candidate.getClass() != value.getClass()) {
            return false;
        }
        if (value instanceof ResolvedJavaField[] fields) {
            var bound = (ResolvedJavaField[]) candidate;
            if (bound.length != fields.length) {
                return false;
            }
            for (int i = 0; i < fields.length; i++) {
                if (!Equivalence.IDENTITY.equals(fields[i], bound[i])) {
                    return false;
                }
            }
            return true;
        }
        if (value instanceof ResolvedJavaMethodBytecode bytecode) {
            var code = (ResolvedJavaMethodBytecode) candidate;
            return Equivalence.IDENTITY.equals(code.getMethod(), bytecode.getMethod()) && code.getOrigin() == bytecode.getOrigin();
        }
        if (value instanceof BranchProbabilityData data) {
            var other = (BranchProbabilityData) candidate;
            return data.getProfileSource() == other.getProfileSource() && Double.compare(data.getDesignatedSuccessorProbability(), other.getDesignatedSuccessorProbability()) == 0;
        }
        if (value instanceof NodeSourcePosition position) {
            // NodeSourcePosition.equals deliberately ignores the marker.
            var other = (NodeSourcePosition) candidate;
            if (depth(position) == 0 || depth(position) != depth(other)) {
                return false;
            }
            for (var frame = position; frame != null; frame = frame.getCaller()) {
                if (!Equivalence.IDENTITY.equals(frame.getMethod(), other.getMethod()) || frame.getBCI() != other.getBCI() ||
                                frame.isPlaceholder() != other.isPlaceholder() || frame.isSubstitution() != other.isSubstitution()) {
                    return false;
                }
                other = other.getCaller();
            }
            return true;
        }
        return candidate == value || ((candidate instanceof Stamp || candidate instanceof StampPair || candidate instanceof PrimitiveConstant ||
                        candidate instanceof ArrayList<?> || candidate instanceof EnumSet<?> || candidate instanceof FieldLocationIdentity) && candidate.equals(value));
    }
}
