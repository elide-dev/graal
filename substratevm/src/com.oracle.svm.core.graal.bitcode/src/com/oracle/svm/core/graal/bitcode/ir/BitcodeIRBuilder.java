/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.bitcode.ir;

import static com.oracle.svm.core.graal.bitcode.ir.BitcodeUtils.ENUM_ATTRIBUTE_VALUE;
import static com.oracle.svm.core.graal.bitcode.ir.BitcodeUtils.FALSE;
import static com.oracle.svm.core.graal.bitcode.ir.BitcodeUtils.TRUE;
import static com.oracle.svm.core.graal.bitcode.ir.BitcodeUtils.dumpTypes;
import static com.oracle.svm.core.graal.bitcode.ir.BitcodeUtils.dumpValues;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.NO_NAME;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.blocks;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.byteLength;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.bytes;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.cString;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.i32;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.i64;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.run;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.seg;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.types;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.values;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;
import static jdk.graal.compiler.debug.GraalError.shouldNotReachHere;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.stream.Collectors;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.shared.util.VMError;

import dev.elide.toolchain.llvm.LLVMConstants.LLVMAtomicOrdering;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMAtomicRMWBinOp;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMIntPredicate;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMLinkage;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMRealPredicate;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMThreadLocalMode;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMTypeKind;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMVerifierFailureAction;
import dev.elide.toolchain.llvm.LLVMFFM;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.core.common.calc.Condition;
import jdk.graal.compiler.core.common.calc.FloatConvert;
import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.debug.GraalError;

/**
 * Builds LLVM bitcode for the bitcode backend through libLLVM-C, and centralizes the
 * backend-specific conventions used when calling the LLVM C API. It mirrors the LLVM backend's
 * {@code LLVMIRBuilder} and keeps its API, so the generator code ported from the LLVM backend
 * reads the same; the differences are in how it reaches LLVM:
 * <ul>
 * <li>It calls the Myna-generated FFM binding of elide-toolchain's libLLVM-C (see
 * {@link LLVMCall}), not bytedeco's LLVM 13 binding.</li>
 * <li>LLVM's IR has opaque pointers. Loads, GEPs, calls and aliases name their types explicitly,
 * and pointer element types the generator still asks about are remembered on the Java side (see
 * {@link LLVMTypeRef}). Intrinsic names mangle pointers as {@code p<addrspace>}.</li>
 * </ul>
 * <p>
 * The most important invariant for GC support is the pointer address-space scheme. Native pointers
 * and temporary raw addresses are emitted in {@code addrspace(0)} and are ignored by LLVM's
 * statepoint rewriting. Java object references are emitted as tracked pointers: uncompressed
 * references use {@code addrspace(1)}, and compressed references use {@code addrspace(2)}. The
 * address space is therefore part of the reference's meaning: it tells the statepoint pass which
 * values must appear in stack maps and lets the object-file reader later recover whether a stack
 * slot stores a compressed or uncompressed reference. The {@code addrspace(2)} convention requires
 * the Native Image LLVM patches that elide-toolchain carries (the {@code compressed-pointer} GC
 * strategy).
 * <p>
 * The Graal calling convention used for Java-to-Java calls keeps Native Image's reserved
 * registers, such as the isolate thread and heap base registers, in fixed machine registers across
 * calls.
 */
public class BitcodeIRBuilder implements AutoCloseable {
    private static final LLVMTypeRef[] EMPTY_TYPES = new LLVMTypeRef[0];
    /* LLVMAttributeFunctionIndex = ~0U in the C API's anonymous attribute index enum. */
    private static final int ATTRIBUTE_FUNCTION_INDEX = -1;

    private MemorySegment context;
    private MemorySegment builder;
    private MemorySegment module;
    private LLVMValueRef function;

    private final boolean primary;
    private final BitcodeHelperFunctions helpers;

    @SuppressWarnings("this-escape")
    public BitcodeIRBuilder(String name) {
        this.context = seg(LLVMFFM::contextCreate);
        this.builder = seg(() -> LLVMFFM.createBuilderInContext(context));
        this.module = seg(() -> LLVMFFM.moduleCreateWithNameInContext(cString(name), context));
        this.primary = true;
        this.helpers = new BitcodeHelperFunctions(this);
    }

    public BitcodeIRBuilder(BitcodeIRBuilder primary) {
        this.context = primary.context;
        this.builder = seg(() -> LLVMFFM.createBuilderInContext(context));
        this.module = primary.module;
        this.function = null;
        this.primary = false;
        this.helpers = null;
    }

    public void setMainFunction(String functionName, LLVMTypeRef functionType) {
        assert function == null;
        this.function = addFunction(functionName, functionType);
    }

    /* Module */

    @SuppressWarnings("restricted")
    public byte[] getBitcode() {
        MemorySegment buffer = seg(() -> LLVMFFM.writeBitcodeToMemoryBuffer(module));
        try {
            int size = NumUtil.safeToInt(i64(() -> LLVMFFM.getBufferSize(buffer)));
            MemorySegment start = seg(() -> LLVMFFM.getBufferStart(buffer));
            return start.reinterpret(size).toArray(ValueLayout.JAVA_BYTE);
        } finally {
            run(() -> LLVMFFM.disposeMemoryBuffer(buffer));
        }
    }

    public boolean verifyBitcode() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment message = arena.allocate(ValueLayout.ADDRESS);
            if (i32(() -> LLVMFFM.verifyModule(module, LLVMVerifierFailureAction.RETURN_STATUS_ACTION, message)) == TRUE) {
                System.out.println(LLVMCall.message(message.get(ValueLayout.ADDRESS, 0)));
                run(() -> LLVMFFM.dumpModule(module));
                return false;
            }
            LLVMCall.message(message.get(ValueLayout.ADDRESS, 0));
        }
        return true;
    }

    @Override
    public void close() {
        MemorySegment b = builder;
        run(() -> LLVMFFM.disposeBuilder(b));
        builder = null;
        if (primary) {
            MemorySegment m = module;
            run(() -> LLVMFFM.disposeModule(m));
            module = null;
            MemorySegment c = context;
            run(() -> LLVMFFM.contextDispose(c));
            context = null;
        }
    }

    /* Functions */

    public LLVMValueRef addFunction(String name, LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.addFunction(module, cString(name), type.ref)), pointerType(type));
    }

    public LLVMValueRef getFunction(String name, LLVMTypeRef type) {
        LLVMValueRef func = getNamedFunction(name);
        if (func == null) {
            func = addFunction(name, type);
            setLinkage(func, LinkageType.External);
        }
        return func;
    }

    public LLVMValueRef getNamedFunction(String name) {
        MemorySegment func = seg(() -> LLVMFFM.getNamedFunction(module, cString(name)));
        if (func.address() == 0) {
            return null;
        }
        return LLVMValueRef.of(func, pointerType(globalValueType(func)));
    }

    public void addAlias(String alias) {
        LLVMValueRef aliasee = function;
        run(() -> LLVMFFM.addAlias2(module, globalValueType(aliasee.ref).ref, UNTRACKED_POINTER_ADDRESS_SPACE, aliasee.ref, cString(alias)));
    }

    public void setFunctionLinkage(LinkageType linkage) {
        setLinkage(function, linkage);
    }

    public static void setLinkage(LLVMValueRef global, LinkageType linkage) {
        run(() -> LLVMFFM.setLinkage(global.ref, linkage.code));
    }

    public void setTarget(String target) {
        run(() -> LLVMFFM.setTarget(module, cString(target)));
    }

    public static void setSection(LLVMValueRef global, String section) {
        run(() -> LLVMFFM.setSection(global.ref, cString(section)));
    }

    public enum LinkageType {
        External(LLVMLinkage.EXTERNAL_LINKAGE),
        LinkOnce(LLVMLinkage.LINK_ONCE_ANY_LINKAGE),
        LinkOnceODR(LLVMLinkage.LINK_ONCE_ODR_LINKAGE);

        private final int code;

        LinkageType(int code) {
            this.code = code;
        }
    }

    public void setFunctionAttribute(Attribute attribute) {
        setFunctionAttribute(function, attribute);
    }

    public void setFunctionAttribute(LLVMValueRef func, Attribute attribute) {
        run(() -> LLVMFFM.addAttributeAtIndex(func.ref, ATTRIBUTE_FUNCTION_INDEX, createAttribute(attribute, "true")));
    }

    private MemorySegment createAttribute(Attribute attribute, String value) {
        int kind = i32(() -> LLVMFFM.getEnumAttributeKindForName(bytes(attribute.name), byteLength(attribute.name)));
        if (kind != 0) {
            return seg(() -> LLVMFFM.createEnumAttribute(context, kind, ENUM_ATTRIBUTE_VALUE));
        }
        return createStringAttribute(attribute, value);
    }

    private MemorySegment createStringAttribute(Attribute attribute, String value) {
        return seg(() -> LLVMFFM.createStringAttribute(context, bytes(attribute.name), NumUtil.safeToInt(byteLength(attribute.name)), bytes(value), NumUtil.safeToInt(byteLength(value))));
    }

    public enum Attribute {
        AlwaysInline("alwaysinline"),
        GCLeafFunction("gc-leaf-function"),
        Naked("naked"),
        NoBuiltin("nobuiltin"),
        NoIPA("noipa"),
        NoInline("noinline"),
        NoRealignStack("no-realign-stack"),
        NoRedZone("noredzone"),
        StatepointID("statepoint-id");

        private final String name;

        Attribute(String name) {
            this.name = name;
        }
    }

    public void setPersonalityFunction(LLVMValueRef personality) {
        run(() -> LLVMFFM.setPersonalityFn(function.ref, personality.ref));
    }

    public void setGarbageCollector(GCStrategy gc) {
        setGarbageCollector(function, gc);
    }

    public void setGarbageCollector(LLVMValueRef func, GCStrategy gc) {
        run(() -> LLVMFFM.setGC(func.ref, cString(gc.name)));
    }

    public enum GCStrategy {
        CompressedPointers("compressed-pointer");

        private final String name;

        GCStrategy(String name) {
            this.name = name;
        }
    }

    public void setFunctionCallingConvention(LLVMCallingConvention cc) {
        setFunctionCallingConvention(function, cc);
    }

    public void setFunctionCallingConvention(LLVMValueRef func, LLVMCallingConvention cc) {
        run(() -> LLVMFFM.setFunctionCallConv(func.ref, cc.value()));
    }

    public void setInstructionCallingConvention(LLVMValueRef instr, LLVMCallingConvention cc) {
        run(() -> LLVMFFM.setInstructionCallConv(instr.ref, cc.value()));
    }

    public enum LLVMCallingConvention {
        /*
         * LLVM's GRAAL calling convention: the C convention, except that the register allocator
         * never uses the thread and heap base registers (r14/r15 on AMD64, x27/x28 on AArch64), so
         * a value a callee writes to them survives the return.
         */
        GraalCallingConvention(107);

        private final int value;

        LLVMCallingConvention(int value) {
            this.value = value;
        }

        private int value() {
            return value;
        }
    }

    /* Basic blocks */

    public LLVMBasicBlockRef appendBasicBlock(String name) {
        return appendBasicBlock(function, name);
    }

    public LLVMBasicBlockRef appendBasicBlock(LLVMValueRef func, String name) {
        return LLVMBasicBlockRef.of(seg(() -> LLVMFFM.appendBasicBlockInContext(context, func.ref, cString(name))));
    }

    public void positionAtStart() {
        MemorySegment firstBlock = seg(() -> LLVMFFM.getFirstBasicBlock(function.ref));
        MemorySegment firstInstruction = seg(() -> LLVMFFM.getFirstInstruction(firstBlock));
        if (firstInstruction.address() != 0) {
            run(() -> LLVMFFM.positionBuilderBefore(builder, firstInstruction));
        }
    }

    public void positionAtEnd(LLVMBasicBlockRef block) {
        run(() -> LLVMFFM.positionBuilderAtEnd(builder, block.ref));
    }

    public void positionBeforeTerminator(LLVMBasicBlockRef block) {
        LLVMValueRef terminator = blockTerminator(block);
        run(() -> LLVMFFM.positionBuilderBefore(builder, terminator.ref));
    }

    public LLVMValueRef blockTerminator(LLVMBasicBlockRef block) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.getBasicBlockTerminator(block.ref)));
    }

    /* Types */

    public static LLVMTypeRef typeOf(LLVMValueRef value) {
        if (value.type != null) {
            return value.type;
        }
        return LLVMTypeRef.of(seg(() -> LLVMFFM.typeOf(value.ref)));
    }

    private static LLVMTypeRef globalValueType(MemorySegment global) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.globalGetValueType(global)));
    }

    public static String printValue(LLVMValueRef value) {
        return LLVMCall.message(seg(() -> LLVMFFM.printValueToString(value.ref)));
    }

    public static String printType(LLVMTypeRef type) {
        return LLVMCall.message(seg(() -> LLVMFFM.printTypeToString(type.ref)));
    }

    static int typeKind(LLVMTypeRef type) {
        return i32(() -> LLVMFFM.getTypeKind(type.ref));
    }

    public LLVMTypeRef booleanType() {
        return integerType(1);
    }

    public static boolean isBooleanType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == 1;
    }

    public LLVMTypeRef byteType() {
        return integerType(Byte.SIZE);
    }

    public static boolean isByteType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == Byte.SIZE;
    }

    public LLVMTypeRef shortType() {
        return integerType(Short.SIZE);
    }

    public static boolean isShortType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == Short.SIZE;
    }

    public LLVMTypeRef charType() {
        return integerType(Character.SIZE);
    }

    public static boolean isCharType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == Character.SIZE;
    }

    public LLVMTypeRef intType() {
        return integerType(Integer.SIZE);
    }

    public static boolean isIntType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == Integer.SIZE;
    }

    public LLVMTypeRef longType() {
        return integerType(Long.SIZE);
    }

    public static boolean isLongType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == Long.SIZE;
    }

    LLVMTypeRef integerType(int bits) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.intTypeInContext(context, bits)));
    }

    public static boolean isIntegerType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.INTEGER_TYPE_KIND;
    }

    public static boolean isVectorType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.VECTOR_TYPE_KIND;
    }

    public static int integerTypeWidth(LLVMTypeRef intType) {
        return i32(() -> LLVMFFM.getIntTypeWidth(intType.ref));
    }

    public LLVMTypeRef wordType() {
        return integerType(SubstrateTarget.getWordSize() * Byte.SIZE);
    }

    public static boolean isWordType(LLVMTypeRef type) {
        return isIntegerType(type) && integerTypeWidth(type) == SubstrateTarget.getWordSize() * Byte.SIZE;
    }

    public LLVMTypeRef floatType() {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.floatTypeInContext(context)));
    }

    public static boolean isFloatType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.FLOAT_TYPE_KIND;
    }

    public LLVMTypeRef doubleType() {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.doubleTypeInContext(context)));
    }

    public static boolean isDoubleType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.DOUBLE_TYPE_KIND;
    }

    /*
     * Pointer types can be of two types: references and regular pointers. References are pointers
     * to Java objects which are tracked by the GC statepoint emission pass to create reference maps
     * at call sites. Regular pointers are not tracked and represent non-java pointers. They are
     * distinguished by the pointer address space they live in (1 or 2, resp. 0).
     */
    private static final int UNTRACKED_POINTER_ADDRESS_SPACE = 0;
    private static final int TRACKED_POINTER_ADDRESS_SPACE = 1;
    private static final int COMPRESSED_POINTER_ADDRESS_SPACE = 2;

    private static int pointerAddressSpace(boolean tracked, boolean compressed) {
        assert tracked || !compressed;
        return tracked ? (compressed ? COMPRESSED_POINTER_ADDRESS_SPACE : TRACKED_POINTER_ADDRESS_SPACE) : UNTRACKED_POINTER_ADDRESS_SPACE;
    }

    public LLVMTypeRef objectType(boolean compressed) {
        return pointerType(byteType(), true, compressed);
    }

    public LLVMTypeRef rawPointerType() {
        return pointerType(byteType());
    }

    public LLVMTypeRef pointerType(LLVMTypeRef type) {
        return pointerType(type, false, false);
    }

    public LLVMTypeRef pointerType(LLVMTypeRef type, boolean tracked, boolean compressed) {
        return pointerType(type, pointerAddressSpace(tracked, compressed));
    }

    private LLVMTypeRef pointerType(LLVMTypeRef type, int addressSpace) {
        return new LLVMTypeRef(seg(() -> LLVMFFM.pointerTypeInContext(context, addressSpace)), type);
    }

    /**
     * The element type the generator gave this pointer type, or {@code null} for a pointer type
     * that came from LLVM (LLVM's pointers are opaque).
     */
    public static LLVMTypeRef getElementType(LLVMTypeRef pointerType) {
        return pointerType.pointee;
    }

    private static int addressSpace(LLVMTypeRef pointerType) {
        return i32(() -> LLVMFFM.getPointerAddressSpace(pointerType.ref));
    }

    public static boolean isObjectType(LLVMTypeRef type) {
        return isPointerType(type) && isTrackedPointerType(type);
    }

    public static boolean isPointerType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.POINTER_TYPE_KIND;
    }

    static boolean isTrackedPointerType(LLVMTypeRef pointerType) {
        int addressSpace = addressSpace(pointerType);
        return addressSpace == TRACKED_POINTER_ADDRESS_SPACE || addressSpace == COMPRESSED_POINTER_ADDRESS_SPACE;
    }

    public static boolean isCompressedPointerType(LLVMTypeRef pointerType) {
        int addressSpace = addressSpace(pointerType);
        assert addressSpace == COMPRESSED_POINTER_ADDRESS_SPACE || addressSpace == TRACKED_POINTER_ADDRESS_SPACE;
        return addressSpace == COMPRESSED_POINTER_ADDRESS_SPACE;
    }

    public LLVMTypeRef arrayType(LLVMTypeRef type, int length) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.arrayType2(type.ref, length)));
    }

    public LLVMTypeRef structType(LLVMTypeRef... types) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.structTypeInContext(context, types(types), types.length, FALSE)));
    }

    public static int countElementTypes(LLVMTypeRef structType) {
        assert typeKind(structType) == LLVMTypeKind.STRUCT_TYPE_KIND;

        return i32(() -> LLVMFFM.countStructElementTypes(structType.ref));
    }

    private static LLVMTypeRef getTypeAtIndex(LLVMTypeRef structType, int index) {
        assert typeKind(structType) == LLVMTypeKind.STRUCT_TYPE_KIND;

        return LLVMTypeRef.of(seg(() -> LLVMFFM.structGetTypeAtIndex(structType.ref, index)));
    }

    private static LLVMTypeRef[] getElementTypes(LLVMTypeRef structType) {
        assert typeKind(structType) == LLVMTypeKind.STRUCT_TYPE_KIND;

        LLVMTypeRef[] types = new LLVMTypeRef[countElementTypes(structType)];
        for (int i = 0; i < types.length; ++i) {
            types[i] = getTypeAtIndex(structType, i);
        }
        return types;
    }

    public LLVMTypeRef vectorType(LLVMTypeRef type, int count) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.vectorType(type.ref, count)));
    }

    public LLVMTypeRef functionType(LLVMTypeRef returnType, LLVMTypeRef... argTypes) {
        return functionType(returnType, false, argTypes);
    }

    public LLVMTypeRef functionType(LLVMTypeRef returnType, boolean varargs, LLVMTypeRef... argTypes) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.functionType(returnType.ref, types(argTypes), argTypes.length, varargs ? TRUE : FALSE)));
    }

    public LLVMTypeRef functionPointerType(LLVMTypeRef returnType, LLVMTypeRef... argTypes) {
        return pointerType(functionType(returnType, argTypes), false, false);
    }

    public static LLVMTypeRef getReturnType(LLVMTypeRef functionType) {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.getReturnType(functionType.ref)));
    }

    public static LLVMTypeRef[] getParamTypes(LLVMTypeRef functionType) {
        int numParams = i32(() -> LLVMFFM.countParamTypes(functionType.ref));
        if (numParams == 0) {
            return EMPTY_TYPES;
        }

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment params = arena.allocate(ValueLayout.ADDRESS, numParams);
            run(() -> LLVMFFM.getParamTypes(functionType.ref, params));
            LLVMTypeRef[] result = new LLVMTypeRef[numParams];
            for (int i = 0; i < numParams; i++) {
                result[i] = LLVMTypeRef.of(params.getAtIndex(ValueLayout.ADDRESS, i));
            }
            return result;
        }
    }

    public static boolean isFunctionVarArg(LLVMTypeRef functionType) {
        return i32(() -> LLVMFFM.isFunctionVarArg(functionType.ref)) == TRUE;
    }

    public LLVMTypeRef voidType() {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.voidTypeInContext(context)));
    }

    public static boolean isVoidType(LLVMTypeRef type) {
        return typeKind(type) == LLVMTypeKind.VOID_TYPE_KIND;
    }

    private LLVMTypeRef tokenType() {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.tokenTypeInContext(context)));
    }

    private LLVMTypeRef metadataType() {
        return LLVMTypeRef.of(seg(() -> LLVMFFM.metadataTypeInContext(context)));
    }

    public LLVMTypeRef undefType() {
        /* Use a non-standard integer size to make sure the value is never used in an instruction */
        return integerType(42);
    }

    /**
     * Whether values of the two types can be used interchangeably without a cast. Pointers are
     * opaque, so two pointer types are compatible if they share an address space.
     */
    public static boolean compatibleTypes(LLVMTypeRef a, LLVMTypeRef b) {
        int aKind = typeKind(a);
        int bKind = typeKind(b);
        if (aKind != bKind) {
            return false;
        }
        if (aKind == LLVMTypeKind.INTEGER_TYPE_KIND) {
            return integerTypeWidth(a) == integerTypeWidth(b);
        }
        if (aKind == LLVMTypeKind.POINTER_TYPE_KIND) {
            return addressSpace(a) == addressSpace(b);
        }
        return true;
    }

    public static String intrinsicType(LLVMTypeRef type) {
        int kindType = typeKind(type);
        switch (kindType) {
            case LLVMTypeKind.INTEGER_TYPE_KIND:
                return "i" + integerTypeWidth(type);
            case LLVMTypeKind.FLOAT_TYPE_KIND:
                return "f32";
            case LLVMTypeKind.DOUBLE_TYPE_KIND:
                return "f64";
            case LLVMTypeKind.VOID_TYPE_KIND:
                return "isVoid";
            case LLVMTypeKind.POINTER_TYPE_KIND:
                return "p" + addressSpace(type);
            case LLVMTypeKind.FUNCTION_TYPE_KIND:
                String args = Arrays.stream(getParamTypes(type)).map(BitcodeIRBuilder::intrinsicType).collect(Collectors.joining(""));
                return "f_" + intrinsicType(getReturnType(type)) + args + "f";
            case LLVMTypeKind.STRUCT_TYPE_KIND:
                String types = Arrays.stream(getElementTypes(type)).map(BitcodeIRBuilder::intrinsicType).collect(Collectors.joining(""));
                return "sl_" + types + "s";
            default:
                throw shouldNotReachHereUnexpectedInput(kindType); // ExcludeFromJacocoGeneratedReport
        }
    }

    /* Constants */

    public LLVMValueRef constantBoolean(boolean x) {
        return constantInteger(x ? TRUE : FALSE, 1);
    }

    public LLVMValueRef constantByte(byte x) {
        return constantInteger(x, 8);
    }

    public LLVMValueRef constantShort(short x) {
        return constantInteger(x, 16);
    }

    public LLVMValueRef constantChar(char x) {
        return constantInteger(x, 16);
    }

    public LLVMValueRef constantInt(int x) {
        return constantInteger(x, 32);
    }

    public LLVMValueRef constantLong(long x) {
        return constantInteger(x, 64);
    }

    public LLVMValueRef constantInteger(long value, int bits) {
        LLVMTypeRef type = integerType(bits);
        return LLVMValueRef.of(seg(() -> LLVMFFM.constInt(type.ref, value, FALSE)));
    }

    public LLVMValueRef constantFloat(float x) {
        LLVMTypeRef type = floatType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.constReal(type.ref, x)));
    }

    public LLVMValueRef constantDouble(double x) {
        LLVMTypeRef type = doubleType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.constReal(type.ref, x)));
    }

    public LLVMValueRef constantNull(LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.constNull(type.ref)), type);
    }

    public LLVMValueRef buildGlobalStringPtr(String name) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildGlobalStringPtr(builder, cString(name), NO_NAME)), rawPointerType());
    }

    public LLVMValueRef addGlobal(String name) {
        LLVMTypeRef type = rawPointerType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.addGlobal(module, type.ref, cString(name))), pointerType(type));
    }

    public LLVMValueRef addAlias(LLVMValueRef global, String name) {
        LLVMTypeRef valueType = globalValueType(global.ref);
        int addressSpace = addressSpace(typeOf(global));
        return LLVMValueRef.of(seg(() -> LLVMFFM.addAlias2(module, valueType.ref, addressSpace, global.ref, cString(name))), typeOf(global));
    }

    public LLVMValueRef constantString(String string) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.constStringInContext2(context, bytes(string), byteLength(string), FALSE)));
    }

    public LLVMValueRef constantVector(LLVMValueRef... values) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.constVector(values(values), values.length)));
    }

    public LLVMValueRef constantArray(LLVMTypeRef type, LLVMValueRef... values) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.constArray2(type.ref, values(values), values.length)));
    }

    /* Values */

    public LLVMValueRef getFunctionParam(int index) {
        return getParam(function, index);
    }

    public static LLVMValueRef getParam(LLVMValueRef func, int index) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.getParam(func.ref, index)));
    }

    public LLVMValueRef buildPhi(LLVMTypeRef phiType, LLVMValueRef[] incomingValues, LLVMBasicBlockRef[] incomingBlocks) {
        LLVMValueRef phi = LLVMValueRef.of(seg(() -> LLVMFFM.buildPhi(builder, phiType.ref, NO_NAME)), phiType);
        addIncoming(phi, incomingValues, incomingBlocks);
        return phi;
    }

    public void addIncoming(LLVMValueRef phi, LLVMValueRef[] values, LLVMBasicBlockRef[] blocks) {
        assert values.length == blocks.length;
        run(() -> LLVMFFM.addIncoming(phi.ref, values(values), blocks(blocks), blocks.length));
    }

    /*
     * External globals are globals which are not created by LLVM but need to be accessed from the
     * code, while unique globals are values created by the LLVM backend, potentially in multiple
     * functions, and are then conflated by the LLVM linker.
     */
    public LLVMValueRef getExternalObject(String name, boolean compressed) {
        LLVMValueRef val = getGlobal(name);
        if (val == null) {
            LLVMTypeRef type = objectType(compressed);
            int addressSpace = pointerAddressSpace(true, false);
            val = LLVMValueRef.of(seg(() -> LLVMFFM.addGlobalInAddressSpace(module, type.ref, cString(name), addressSpace)), pointerType(type, addressSpace));
            setLinkage(val, LinkageType.External);
        }
        return val;
    }

    public LLVMValueRef getExternalSymbol(String name) {
        LLVMValueRef val = getGlobal(name);
        if (val == null) {
            LLVMTypeRef type = rawPointerType();
            val = LLVMValueRef.of(seg(() -> LLVMFFM.addGlobalInAddressSpace(module, type.ref, cString(name), UNTRACKED_POINTER_ADDRESS_SPACE)),
                            pointerType(type, UNTRACKED_POINTER_ADDRESS_SPACE));
            setLinkage(val, LinkageType.External);
        }
        return val;
    }

    public LLVMValueRef getUniqueGlobal(String name, LLVMTypeRef type, boolean zeroInitialized) {
        LLVMValueRef global = getGlobal(name);
        if (global == null) {
            int addressSpace = pointerAddressSpace(isObjectType(type), false);
            global = LLVMValueRef.of(seg(() -> LLVMFFM.addGlobalInAddressSpace(module, type.ref, cString(name), addressSpace)), pointerType(type, addressSpace));
            if (zeroInitialized) {
                setInitializer(global, constantNull(type));
            }
            setLinkage(global, LinkageType.LinkOnceODR);
        }
        return global;
    }

    public LLVMValueRef getUniqueThreadLocalGlobal(String name, LLVMTypeRef type, boolean zeroInitialized) {
        LLVMValueRef global = getUniqueGlobal(name, type, zeroInitialized);
        run(() -> LLVMFFM.setThreadLocal(global.ref, TRUE));
        run(() -> LLVMFFM.setThreadLocalMode(global.ref, LLVMThreadLocalMode.GENERAL_DYNAMIC_TLS_MODEL));
        return global;
    }

    private LLVMValueRef getGlobal(String name) {
        MemorySegment global = seg(() -> LLVMFFM.getNamedGlobal(module, cString(name)));
        if (global.address() == 0) {
            return null;
        }
        LLVMTypeRef valueType = globalValueType(global);
        int addressSpace = addressSpace(LLVMTypeRef.of(seg(() -> LLVMFFM.typeOf(global))));
        return LLVMValueRef.of(global, pointerType(valueType, addressSpace));
    }

    public void setInitializer(LLVMValueRef global, LLVMValueRef value) {
        run(() -> LLVMFFM.setInitializer(global.ref, value.ref));
    }

    public LLVMValueRef register(String name) {
        /*
         * The metadata string has an explicit length, so it must not carry a C string terminator:
         * LLVM's AArch64 backend does not match "x28\0" to a general-purpose register and rejects
         * llvm.read_register and llvm.write_register of the thread and heap base registers.
         */
        LLVMValueRef[] vals = new LLVMValueRef[]{metadataString(name)};
        return LLVMValueRef.of(seg(() -> LLVMFFM.mDNodeInContext(context, values(vals), vals.length)));
    }

    private LLVMValueRef metadataString(String string) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.mDStringInContext(context, bytes(string), NumUtil.safeToInt(byteLength(string)))));
    }

    public LLVMValueRef buildReadRegister(LLVMValueRef register) {
        LLVMTypeRef readRegisterType = functionType(wordType(), metadataType());
        return buildIntrinsicCall("llvm.read_register." + intrinsicType(wordType()), readRegisterType, register);
    }

    public void buildWriteRegister(LLVMValueRef register, LLVMValueRef value) {
        LLVMTypeRef writeRegisterType = functionType(voidType(), metadataType(), wordType());
        buildIntrinsicCall("llvm.write_register." + intrinsicType(wordType()), writeRegisterType, register, value);
    }

    public LLVMValueRef buildExtractValue(LLVMValueRef struct, int i) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildExtractValue(builder, struct.ref, i, NO_NAME)));
    }

    public LLVMValueRef buildInsertValue(LLVMValueRef struct, int i, LLVMValueRef value) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildInsertValue(builder, struct.ref, value.ref, i, NO_NAME)));
    }

    public LLVMValueRef buildExtractElement(LLVMValueRef vector, LLVMValueRef index) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildExtractElement(builder, vector.ref, index.ref, NO_NAME)));
    }

    public void setFunctionMetadata(String kind, LLVMValueRef metadata) {
        setMetadata(function, kind, metadata);
    }

    public void setMetadata(LLVMValueRef instr, String kind, LLVMValueRef metadata) {
        int kindId = i32(() -> LLVMFFM.getMDKindIDInContext(context, bytes(kind), NumUtil.safeToInt(byteLength(kind))));
        run(() -> LLVMFFM.setMetadata(instr.ref, kindId, metadata.ref));
    }

    public void setAlignment(LLVMValueRef value, int alignment) {
        run(() -> LLVMFFM.setAlignment(value.ref, alignment));
    }

    public void setValueName(LLVMValueRef value, String name) {
        run(() -> LLVMFFM.setValueName2(value.ref, bytes(name), byteLength(name)));
    }

    public LLVMValueRef getUndef() {
        LLVMTypeRef type = undefType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.getUndef(type.ref)));
    }

    /* Control flow */

    /**
     * The function type a call to {@code callee} uses: the element type the generator gave the
     * callee's pointer type, or the value type of a function or inline assembly.
     */
    private static LLVMTypeRef calleeFunctionType(LLVMValueRef callee) {
        LLVMTypeRef pointee = getElementType(typeOf(callee));
        if (pointee != null) {
            return pointee;
        }
        if (seg(() -> LLVMFFM.isAFunction(callee.ref)).address() != 0) {
            return globalValueType(callee.ref);
        }
        if (seg(() -> LLVMFFM.isAInlineAsm(callee.ref)).address() != 0) {
            return LLVMTypeRef.of(seg(() -> LLVMFFM.getInlineAsmFunctionType(callee.ref)));
        }
        throw new GraalError("Cannot call a pointer of unknown function type: " + dumpValues("callee", callee));
    }

    public LLVMValueRef buildCall(LLVMValueRef callee, LLVMValueRef... args) {
        LLVMTypeRef functionType = calleeFunctionType(callee);
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildCall2(builder, functionType.ref, callee.ref, values(args), args.length, NO_NAME)));
    }

    public LLVMValueRef buildInvoke(LLVMValueRef callee, LLVMBasicBlockRef successor, LLVMBasicBlockRef handler, LLVMValueRef... args) {
        LLVMTypeRef functionType = calleeFunctionType(callee);
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildInvoke2(builder, functionType.ref, callee.ref, values(args), args.length, successor.ref, handler.ref, NO_NAME)));
    }

    private LLVMValueRef buildIntrinsicCall(String name, LLVMTypeRef type, LLVMValueRef... args) {
        LLVMValueRef intrinsic = getFunction(name, type);
        return buildCall(intrinsic, args);
    }

    public LLVMValueRef buildInlineAsm(LLVMTypeRef functionType, String asm, boolean hasSideEffects, boolean alignStack, InlineAssemblyConstraint... constraints) {
        String[] constraintStrings = new String[constraints.length];
        for (int i = 0; i < constraints.length; ++i) {
            constraintStrings[i] = constraints[i].toString();
        }
        String constraintString = String.join(",", constraintStrings);
        return LLVMValueRef.of(seg(() -> LLVMFFM.constInlineAsm(functionType.ref, cString(asm), cString(constraintString), hasSideEffects ? TRUE : FALSE, alignStack ? TRUE : FALSE)),
                        pointerType(functionType));
    }

    public static class InlineAssemblyConstraint {
        private final Type type;
        private final Location location;

        public InlineAssemblyConstraint(Type type, Location location) {
            this.type = type;
            this.location = location;
        }

        @Override
        public String toString() {
            return type.repr + location.repr;
        }

        public enum Type {
            Output("="),
            Input(""),
            Clobber("~");

            private String repr;

            Type(String repr) {
                this.repr = repr;
            }
        }

        public static final class Location {
            private final String repr;

            private Location(String repr) {
                this.repr = repr;
            }

            public static Location register() {
                return new Location("r");
            }

            public static Location namedRegister(String register) {
                return new Location("{" + register + "}");
            }

            public static Location memory() {
                return new Location("{memory}");
            }
        }
    }

    public void setCallSiteAttribute(LLVMValueRef call, Attribute attribute, String value) {
        MemorySegment attr = createStringAttribute(attribute, value);
        run(() -> LLVMFFM.addCallSiteAttribute(call.ref, ATTRIBUTE_FUNCTION_INDEX, attr));
    }

    public void setCallSiteAttribute(LLVMValueRef call, Attribute attribute) {
        MemorySegment attr = createAttribute(attribute, "true");
        run(() -> LLVMFFM.addCallSiteAttribute(call.ref, ATTRIBUTE_FUNCTION_INDEX, attr));
    }

    public void buildRetVoid() {
        run(() -> LLVMFFM.buildRetVoid(builder));
    }

    public void buildRet(LLVMValueRef value) {
        run(() -> LLVMFFM.buildRet(builder, value.ref));
    }

    public void buildBranch(LLVMBasicBlockRef block) {
        run(() -> LLVMFFM.buildBr(builder, block.ref));
    }

    public LLVMValueRef buildIf(LLVMValueRef condition, LLVMBasicBlockRef thenBlock, LLVMBasicBlockRef elseBlock) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildCondBr(builder, condition.ref, thenBlock.ref, elseBlock.ref)));
    }

    public LLVMValueRef buildSwitch(LLVMValueRef value, LLVMBasicBlockRef defaultBlock, LLVMValueRef[] switchValues, LLVMBasicBlockRef[] switchBlocks) {
        assert switchValues.length == switchBlocks.length;

        MemorySegment switchVal = seg(() -> LLVMFFM.buildSwitch(builder, value.ref, defaultBlock.ref, switchBlocks.length));
        for (int i = 0; i < switchBlocks.length; ++i) {
            MemorySegment caseValue = switchValues[i].ref;
            MemorySegment caseBlock = switchBlocks[i].ref;
            run(() -> LLVMFFM.addCase(switchVal, caseValue, caseBlock));
        }
        return LLVMValueRef.of(switchVal);
    }

    public void buildLandingPad() {
        LLVMTypeRef token = tokenType();
        MemorySegment landingPad = seg(() -> LLVMFFM.buildLandingPad(builder, token.ref, MemorySegment.NULL, 1, NO_NAME));
        LLVMValueRef clause = constantNull(rawPointerType());
        run(() -> LLVMFFM.addClause(landingPad, clause.ref));
    }

    public void buildStackmap(LLVMValueRef patchpointId, LLVMValueRef... liveValues) {
        LLVMTypeRef stackmapType = functionType(voidType(), true, longType(), intType());

        LLVMValueRef[] allArgs = new LLVMValueRef[2 + liveValues.length];
        allArgs[0] = patchpointId;
        allArgs[1] = constantInt(0);
        System.arraycopy(liveValues, 0, allArgs, 2, liveValues.length);

        buildIntrinsicCall("llvm.experimental.stackmap", stackmapType, allArgs);
    }

    public void buildUnreachable() {
        run(() -> LLVMFFM.buildUnreachable(builder));
    }

    public void buildDebugtrap() {
        buildIntrinsicCall("llvm.debugtrap", functionType(voidType()));
    }

    public LLVMValueRef functionEntryCount(LLVMValueRef count) {
        LLVMValueRef[] values = new LLVMValueRef[]{metadataString("function_entry_count"), count};
        return LLVMValueRef.of(seg(() -> LLVMFFM.mDNodeInContext(context, values(values), values.length)));
    }

    public LLVMValueRef branchWeights(LLVMValueRef... weights) {
        LLVMValueRef[] values = new LLVMValueRef[weights.length + 1];
        values[0] = metadataString("branch_weights");
        System.arraycopy(weights, 0, values, 1, weights.length);
        return LLVMValueRef.of(seg(() -> LLVMFFM.mDNodeInContext(context, values(values), values.length)));
    }

    /* Comparisons */

    public LLVMValueRef buildIsNull(LLVMValueRef value) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildIsNull(builder, value.ref, NO_NAME)));
    }

    public LLVMValueRef buildCompare(Condition cond, LLVMValueRef a, LLVMValueRef b, boolean unordered) {
        LLVMTypeRef aType = typeOf(a);
        LLVMTypeRef bType = typeOf(b);

        assert compatibleTypes(aType, bType) : dumpTypes("comparison", aType, bType);

        switch (typeKind(aType)) {
            case LLVMTypeKind.INTEGER_TYPE_KIND:
            case LLVMTypeKind.POINTER_TYPE_KIND:
                return buildICmp(cond, a, b);
            case LLVMTypeKind.FLOAT_TYPE_KIND:
            case LLVMTypeKind.DOUBLE_TYPE_KIND:
                return buildFCmp(cond, a, b, unordered);
            default:
                throw shouldNotReachHere(dumpTypes("comparison", aType, bType)); // ExcludeFromJacocoGeneratedReport
        }
    }

    public LLVMValueRef buildICmp(Condition cond, LLVMValueRef a, LLVMValueRef b) {
        int conditionCode = switch (cond) {
            case EQ -> LLVMIntPredicate.INT_EQ;
            case NE -> LLVMIntPredicate.INT_NE;
            case LT -> LLVMIntPredicate.INT_SLT;
            case LE -> LLVMIntPredicate.INT_SLE;
            case GT -> LLVMIntPredicate.INT_SGT;
            case GE -> LLVMIntPredicate.INT_SGE;
            case AE -> LLVMIntPredicate.INT_UGE;
            case BE -> LLVMIntPredicate.INT_ULE;
            case AT -> LLVMIntPredicate.INT_UGT;
            case BT -> LLVMIntPredicate.INT_ULT;
            default -> throw shouldNotReachHere("invalid condition"); // ExcludeFromJacocoGeneratedReport
        };
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildICmp(builder, conditionCode, a.ref, b.ref, NO_NAME)));
    }

    private LLVMValueRef buildFCmp(Condition cond, LLVMValueRef a, LLVMValueRef b, boolean unordered) {
        int conditionCode = switch (cond) {
            case EQ -> unordered ? LLVMRealPredicate.REAL_UEQ : LLVMRealPredicate.REAL_OEQ;
            case NE -> unordered ? LLVMRealPredicate.REAL_UNE : LLVMRealPredicate.REAL_ONE;
            case LT -> unordered ? LLVMRealPredicate.REAL_ULT : LLVMRealPredicate.REAL_OLT;
            case LE -> unordered ? LLVMRealPredicate.REAL_ULE : LLVMRealPredicate.REAL_OLE;
            case GT -> unordered ? LLVMRealPredicate.REAL_UGT : LLVMRealPredicate.REAL_OGT;
            case GE -> unordered ? LLVMRealPredicate.REAL_UGE : LLVMRealPredicate.REAL_OGE;
            default -> throw shouldNotReachHere("invalid condition"); // ExcludeFromJacocoGeneratedReport
        };
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildFCmp(builder, conditionCode, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildSelect(LLVMValueRef condition, LLVMValueRef trueVal, LLVMValueRef falseVal) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildSelect(builder, condition.ref, trueVal.ref, falseVal.ref, NO_NAME)), typeOf(trueVal));
    }

    /* Arithmetic */

    private interface UnaryBuilder {
        MemorySegment build(MemorySegment b, MemorySegment a, MemorySegment name) throws Throwable;
    }

    private interface BinaryBuilder {
        MemorySegment build(MemorySegment b, MemorySegment x, MemorySegment y, MemorySegment name) throws Throwable;
    }

    public LLVMValueRef buildNeg(LLVMValueRef a) {
        LLVMTypeRef type = typeOf(a);

        UnaryBuilder unaryBuilder = switch (typeKind(type)) {
            case LLVMTypeKind.INTEGER_TYPE_KIND -> LLVMFFM::buildNeg;
            case LLVMTypeKind.FLOAT_TYPE_KIND, LLVMTypeKind.DOUBLE_TYPE_KIND -> LLVMFFM::buildFNeg;
            default -> throw shouldNotReachHere(dumpTypes("invalid negation type", type)); // ExcludeFromJacocoGeneratedReport
        };

        return LLVMValueRef.of(seg(() -> unaryBuilder.build(builder, a.ref, NO_NAME)));
    }

    public LLVMValueRef buildAdd(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildAdd, LLVMFFM::buildFAdd);
    }

    public LLVMValueRef buildSub(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildSub, LLVMFFM::buildFSub);
    }

    public LLVMValueRef buildMul(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildMul, LLVMFFM::buildFMul);
    }

    public LLVMValueRef buildSignedAddWithOverflow(LLVMValueRef a, LLVMValueRef b) {
        return buildSignedOverflowIntrinsic("sadd", a, b);
    }

    public LLVMValueRef buildSignedSubWithOverflow(LLVMValueRef a, LLVMValueRef b) {
        return buildSignedOverflowIntrinsic("ssub", a, b);
    }

    public LLVMValueRef buildSignedMulWithOverflow(LLVMValueRef a, LLVMValueRef b) {
        return buildSignedOverflowIntrinsic("smul", a, b);
    }

    private LLVMValueRef buildSignedOverflowIntrinsic(String operation, LLVMValueRef a, LLVMValueRef b) {
        LLVMTypeRef type = typeOf(a);
        assert compatibleTypes(type, typeOf(b)) && isIntegerType(type);
        LLVMTypeRef resultType = structType(type, booleanType());
        return buildIntrinsicCall("llvm." + operation + ".with.overflow." + intrinsicType(type), functionType(resultType, type, type), a, b);
    }

    public LLVMValueRef buildDiv(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildSDiv, LLVMFFM::buildFDiv);
    }

    public LLVMValueRef buildRem(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildSRem, LLVMFFM::buildFRem);
    }

    public LLVMValueRef buildUDiv(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildUDiv, null);
    }

    public LLVMValueRef buildURem(LLVMValueRef a, LLVMValueRef b) {
        return buildBinaryNumberOp(a, b, LLVMFFM::buildURem, null);
    }

    private LLVMValueRef buildBinaryNumberOp(LLVMValueRef a, LLVMValueRef b, BinaryBuilder integerBuilder, BinaryBuilder realBuilder) {
        LLVMTypeRef aType = typeOf(a);
        LLVMTypeRef bType = typeOf(b);
        assert compatibleTypes(aType, bType) : dumpValues("invalid binary operation arguments", a, b);

        BinaryBuilder binaryBuilder = switch (typeKind(aType)) {
            case LLVMTypeKind.INTEGER_TYPE_KIND -> integerBuilder;
            case LLVMTypeKind.FLOAT_TYPE_KIND, LLVMTypeKind.DOUBLE_TYPE_KIND -> realBuilder;
            default -> throw shouldNotReachHere(dumpValues("invalid binary operation arguments", a, b)); // ExcludeFromJacocoGeneratedReport
        };

        return LLVMValueRef.of(seg(() -> binaryBuilder.build(builder, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildAbs(LLVMValueRef a) {
        return buildIntrinsicOp("abs", a, constantBoolean(false));
    }

    public LLVMValueRef buildFabs(LLVMValueRef a) {
        return buildIntrinsicOp("fabs", a);
    }

    public LLVMValueRef buildLog(LLVMValueRef a) {
        return buildLibMUnaryOp("log", "logf", a);
    }

    public LLVMValueRef buildLog10(LLVMValueRef a) {
        return buildLibMUnaryOp("log10", "log10f", a);
    }

    public LLVMValueRef buildSqrt(LLVMValueRef a) {
        return buildIntrinsicOp("sqrt", a);
    }

    public LLVMValueRef buildCos(LLVMValueRef a) {
        return buildLibMUnaryOp("cos", "cosf", a);
    }

    public LLVMValueRef buildSin(LLVMValueRef a) {
        return buildLibMUnaryOp("sin", "sinf", a);
    }

    public LLVMValueRef buildExp(LLVMValueRef a) {
        return buildLibMUnaryOp("exp", "expf", a);
    }

    public LLVMValueRef buildTanh(LLVMValueRef a) {
        return buildLibMUnaryOp("tanh", "tanhf", a);
    }

    public LLVMValueRef buildCbrt(LLVMValueRef a) {
        return buildLibMUnaryOp("cbrt", "cbrtf", a);
    }

    public LLVMValueRef buildPow(LLVMValueRef a, LLVMValueRef b) {
        return buildLibMBinaryOp("pow", "powf", a, b);
    }

    public LLVMValueRef buildCeil(LLVMValueRef a) {
        return buildIntrinsicOp("ceil", a);
    }

    public LLVMValueRef buildFloor(LLVMValueRef a) {
        return buildIntrinsicOp("floor", a);
    }

    public LLVMValueRef buildRoundEven(LLVMValueRef a) {
        return buildIntrinsicOp("roundeven", a);
    }

    public LLVMValueRef buildFPTrunc(LLVMValueRef a) {
        return buildLibMUnaryOp("trunc", "truncf", a);
    }

    public LLVMValueRef buildMin(LLVMValueRef a, LLVMValueRef b) {
        return buildIntrinsicOp("minimum", a, b);
    }

    public LLVMValueRef buildMax(LLVMValueRef a, LLVMValueRef b) {
        return buildIntrinsicOp("maximum", a, b);
    }

    public LLVMValueRef buildCopysign(LLVMValueRef a, LLVMValueRef b) {
        return buildIntrinsicOp("copysign", a, b);
    }

    public LLVMValueRef buildFma(LLVMValueRef a, LLVMValueRef b, LLVMValueRef c) {
        return buildIntrinsicOp("fma", a, b, c);
    }

    public LLVMValueRef buildBswap(LLVMValueRef a) {
        return buildIntrinsicOp("bswap", a);
    }

    public LLVMValueRef buildBitReverse(LLVMValueRef a) {
        return buildIntrinsicOp("bitreverse", a);
    }

    // LLVM fptosi instruction returns poison if the input is NaN or outside the integer range.
    // However, LLVM llvm.fptosi.sat.* intrinsic functions follow the Java semantics.
    public LLVMValueRef buildSaturatingFloatingPointToInteger(FloatConvert op, LLVMValueRef a) {
        final LLVMTypeRef retType = switch (op) {
            case F2I, D2I -> intType();
            case F2L, D2L -> longType();
            default -> throw shouldNotReachHere("Invalid FloatConvert type: " + op);
        };

        final LLVMTypeRef argType = switch (op) {
            case F2I, F2L -> floatType();
            case D2I, D2L -> doubleType();
            default -> throw shouldNotReachHere("Invalid FloatConvert type: " + op);
        };

        final String intrinsicName = "llvm.fptosi.sat." + intrinsicType(retType) + "." + intrinsicType(argType);
        return buildIntrinsicCall(intrinsicName, functionType(retType, argType), a);
    }

    private LLVMValueRef buildIntrinsicOp(String name, LLVMTypeRef retType, LLVMValueRef... args) {
        String intrinsicName = "llvm." + name + "." + intrinsicType(retType);
        LLVMTypeRef intrinsicType = functionType(retType, Arrays.stream(args).map(BitcodeIRBuilder::typeOf).toArray(LLVMTypeRef[]::new));

        return buildIntrinsicCall(intrinsicName, intrinsicType, args);
    }

    private LLVMValueRef buildIntrinsicOp(String name, LLVMValueRef... args) {
        return buildIntrinsicOp(name, typeOf(args[0]), args);
    }

    private LLVMValueRef buildLibMUnaryOp(String doubleName, String floatName, LLVMValueRef a) {
        LLVMTypeRef type = typeOf(a);
        String functionName;
        if (isDoubleType(type)) {
            functionName = doubleName;
        } else if (isFloatType(type)) {
            functionName = floatName;
        } else {
            throw shouldNotReachHereUnexpectedInput(type); // ExcludeFromJacocoGeneratedReport
        }
        LLVMValueRef libmFunction = getFunction(functionName, functionType(type, type));
        LLVMValueRef call = buildCall(libmFunction, a);
        setCallSiteAttribute(call, Attribute.NoBuiltin);
        setCallSiteAttribute(call, Attribute.GCLeafFunction);
        return call;
    }

    private LLVMValueRef buildLibMBinaryOp(String doubleName, String floatName, LLVMValueRef a, LLVMValueRef b) {
        LLVMTypeRef type = typeOf(a);
        assert compatibleTypes(type, typeOf(b)) : dumpValues("invalid libm operation arguments", a, b);
        String functionName;
        if (isDoubleType(type)) {
            functionName = doubleName;
        } else if (isFloatType(type)) {
            functionName = floatName;
        } else {
            throw shouldNotReachHereUnexpectedInput(type); // ExcludeFromJacocoGeneratedReport
        }
        LLVMValueRef libmFunction = getFunction(functionName, functionType(type, type, type));
        LLVMValueRef call = buildCall(libmFunction, a, b);
        setCallSiteAttribute(call, Attribute.NoBuiltin);
        setCallSiteAttribute(call, Attribute.GCLeafFunction);
        return call;
    }

    /* Bitwise */

    public LLVMValueRef buildNot(LLVMValueRef input) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildNot(builder, input.ref, NO_NAME)));
    }

    public LLVMValueRef buildAnd(LLVMValueRef a, LLVMValueRef b) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildAnd(builder, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildOr(LLVMValueRef a, LLVMValueRef b) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildOr(builder, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildXor(LLVMValueRef a, LLVMValueRef b) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildXor(builder, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildShl(LLVMValueRef a, LLVMValueRef b) {
        return buildShift(LLVMFFM::buildShl, a, b);
    }

    public LLVMValueRef buildShr(LLVMValueRef a, LLVMValueRef b) {
        return buildShift(LLVMFFM::buildAShr, a, b);
    }

    public LLVMValueRef buildUShr(LLVMValueRef a, LLVMValueRef b) {
        return buildShift(LLVMFFM::buildLShr, a, b);
    }

    private LLVMValueRef buildShift(BinaryBuilder binaryBuilder, LLVMValueRef a, LLVMValueRef b) {
        return LLVMValueRef.of(seg(() -> binaryBuilder.build(builder, a.ref, b.ref, NO_NAME)));
    }

    public LLVMValueRef buildCtlz(LLVMValueRef a) {
        return buildIntrinsicOp("ctlz", a, constantBoolean(false));
    }

    public LLVMValueRef buildCttz(LLVMValueRef a) {
        return buildIntrinsicOp("cttz", a, constantBoolean(false));
    }

    public LLVMValueRef buildCtpop(LLVMValueRef a) {
        return buildIntrinsicOp("ctpop", a);
    }

    /* Conversions */

    /**
     * Casts {@code value} to {@code type}. Between pointers of one address space this emits
     * nothing (pointers are opaque) but still gives the result the requested typed view.
     */
    public LLVMValueRef buildBitcast(LLVMValueRef value, LLVMTypeRef type) {
        LLVMTypeRef valueType = typeOf(value);
        if (compatibleTypes(valueType, type)) {
            return LLVMValueRef.of(value.ref, type);
        }

        return LLVMValueRef.of(seg(() -> LLVMFFM.buildBitCast(builder, value.ref, type.ref, NO_NAME)), type);
    }

    public LLVMValueRef buildAddrSpaceCast(LLVMValueRef value, LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildAddrSpaceCast(builder, value.ref, type.ref, NO_NAME)), type);
    }

    private LLVMValueRef buildRawPointerCast(LLVMValueRef value) {
        LLVMTypeRef valueType = typeOf(value);
        assert isPointerType(valueType) : dumpValues("raw pointer cast needs a pointer", value);

        int addressSpace = addressSpace(valueType);
        LLVMValueRef bytePointer = buildBitcast(value, pointerType(byteType(), addressSpace));
        return addressSpace == UNTRACKED_POINTER_ADDRESS_SPACE ? bytePointer : buildAddrSpaceCast(bytePointer, rawPointerType());
    }

    public LLVMValueRef buildIntToPtr(LLVMValueRef value, LLVMTypeRef type) {
        if (isObjectType(type)) {
            return buildCall(helpers.getIntToObjectFunction(isCompressedPointerType(type)), value);
        }
        return buildLLVMIntToPtr(value, type);
    }

    LLVMValueRef buildLLVMIntToPtr(LLVMValueRef value, LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildIntToPtr(builder, value.ref, type.ref, NO_NAME)), type);
    }

    public LLVMValueRef buildPtrToInt(LLVMValueRef value) {
        LLVMTypeRef word = wordType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildPtrToInt(builder, value.ref, word.ref, NO_NAME)));
    }

    public LLVMValueRef buildSIToFP(LLVMValueRef value, LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildSIToFP(builder, value.ref, type.ref, NO_NAME)));
    }

    public LLVMValueRef buildFPCast(LLVMValueRef value, LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildFPCast(builder, value.ref, type.ref, NO_NAME)));
    }

    public LLVMValueRef buildTrunc(LLVMValueRef value, int toBits) {
        LLVMTypeRef type = integerType(toBits);
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildTrunc(builder, value.ref, type.ref, NO_NAME)));
    }

    public LLVMValueRef buildSExt(LLVMValueRef value, int toBits) {
        LLVMTypeRef type = integerType(toBits);
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildSExt(builder, value.ref, type.ref, NO_NAME)));
    }

    public LLVMValueRef buildZExt(LLVMValueRef value, int toBits) {
        LLVMTypeRef type = integerType(toBits);
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildZExt(builder, value.ref, type.ref, NO_NAME)));
    }

    public LLVMValueRef buildCompress(LLVMValueRef uncompressed, LLVMValueRef heapBase, boolean nonNull, int shift) {
        return buildCall(helpers.getCompressFunction(nonNull, shift), uncompressed, heapBase);
    }

    public LLVMValueRef buildUncompress(LLVMValueRef compressed, LLVMValueRef heapBase, boolean nonNull, int shift) {
        return buildCall(helpers.getUncompressFunction(nonNull, shift), compressed, heapBase);
    }

    /* Memory */

    /**
     * Indexes from {@code base} in units of its element type: the element type the generator gave
     * the base's pointer type, or bytes for a pointer from LLVM. The generator addresses memory
     * through byte pointers, so the indices are byte offsets in practice.
     */
    public LLVMValueRef buildGEP(LLVMValueRef base, LLVMValueRef... indices) {
        LLVMTypeRef baseType = typeOf(base);
        LLVMTypeRef elementType = getElementType(baseType) != null ? getElementType(baseType) : byteType();
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildGEP2(builder, elementType.ref, base.ref, values(indices), indices.length, NO_NAME)),
                        pointerType(elementType, addressSpace(baseType)));
    }

    private LLVMValueRef buildLoadHelper(LLVMValueRef address, LLVMTypeRef type, int alignment) {
        LLVMTypeRef addressType = typeOf(address);
        if (isObjectType(type) && !isObjectType(addressType)) {
            boolean compressed = isCompressedPointerType(type);
            return buildCall(helpers.getLoadObjectFromUntrackedPointerFunction(compressed), address);
        }
        LLVMValueRef castedAddress = buildBitcast(address, pointerType(type, isObjectType(addressType), false));
        return alignment > 0 ? buildAlignedLoad(castedAddress, alignment) : buildLoad(castedAddress);
    }

    public LLVMValueRef buildLoad(LLVMValueRef address, LLVMTypeRef type) {
        return buildLoadHelper(address, type, 0);
    }

    public LLVMValueRef buildAlignedLoad(LLVMValueRef address, LLVMTypeRef type, int alignment) {
        return buildLoadHelper(address, type, alignment);
    }

    /** Loads the element type the generator gave the address's pointer type. */
    public LLVMValueRef buildLoad(LLVMValueRef address) {
        LLVMTypeRef type = getElementType(typeOf(address));
        if (type == null) {
            throw new GraalError("Cannot load through a pointer of unknown element type: " + dumpValues("address", address));
        }
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildLoad2(builder, type.ref, address.ref, NO_NAME)), type);
    }

    public LLVMValueRef buildAlignedLoad(LLVMValueRef address, int alignment) {
        LLVMValueRef load = buildLoad(address);
        setAlignment(load, alignment);
        return load;
    }

    public void buildStore(LLVMValueRef value, LLVMValueRef address) {
        run(() -> LLVMFFM.buildStore(builder, value.ref, address.ref));
    }

    public void buildAlignedStore(LLVMValueRef value, LLVMValueRef address, int alignment) {
        MemorySegment store = seg(() -> LLVMFFM.buildStore(builder, value.ref, address.ref));
        run(() -> LLVMFFM.setAlignment(store, alignment));
    }

    public void buildVolatileStore(LLVMValueRef value, LLVMValueRef address, int alignment) {
        MemorySegment store = seg(() -> LLVMFFM.buildStore(builder, value.ref, address.ref));
        run(() -> LLVMFFM.setOrdering(store, LLVMAtomicOrdering.RELEASE));
        run(() -> LLVMFFM.setAlignment(store, alignment));
    }

    public LLVMValueRef buildAlloca(LLVMTypeRef type) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildAlloca(builder, type.ref, NO_NAME)), pointerType(type));
    }

    public LLVMValueRef buildArrayAlloca(LLVMTypeRef type, int slots, int alignmentInBytes) {
        LLVMValueRef count = constantInt(slots);
        LLVMValueRef alloca = LLVMValueRef.of(seg(() -> LLVMFFM.buildArrayAlloca(builder, type.ref, count.ref, NO_NAME)), pointerType(type));
        setAlignment(alloca, alignmentInBytes);
        return alloca;
    }

    public void buildPrefetch(LLVMValueRef address) {
        LLVMTypeRef addressType = typeOf(address);
        LLVMTypeRef prefetchType = functionType(voidType(), addressType, intType(), intType(), intType());
        /* llvm.prefetch(address, WRITE, NO_LOCALITY, DATA) */
        buildIntrinsicCall("llvm.prefetch." + intrinsicType(addressType), prefetchType, address, constantInt(1), constantInt(0), constantInt(1));
    }

    public LLVMValueRef buildReturnAddress(LLVMValueRef level) {
        LLVMTypeRef returnAddressType = functionType(rawPointerType(), intType());
        return buildIntrinsicCall("llvm.returnaddress", returnAddressType, level);
    }

    public LLVMValueRef buildFrameAddress(LLVMValueRef level) {
        LLVMTypeRef frameAddressType = functionType(rawPointerType(), intType());
        return buildIntrinsicCall("llvm.frameaddress." + intrinsicType(rawPointerType()), frameAddressType, level);
    }

    /* Atomic */

    public void buildFence() {
        buildFence(LLVMAtomicOrdering.SEQUENTIALLY_CONSISTENT);
    }

    public void buildFence(int ordering) {
        run(() -> LLVMFFM.buildFence(builder, ordering, FALSE, NO_NAME));
    }

    public LLVMValueRef buildCmpxchg(LLVMValueRef address, LLVMValueRef expectedValue, LLVMValueRef newValue, MemoryOrderMode memoryOrder, boolean returnValue) {
        LLVMTypeRef exchangeType = typeOf(expectedValue);
        if (isObjectType(typeOf(expectedValue))) {
            return buildCall(helpers.getCmpxchgFunction(isCompressedPointerType(exchangeType), memoryOrder, returnValue), buildRawPointerCast(address), expectedValue, newValue);
        }
        return buildAtomicCmpXchg(address, expectedValue, newValue, memoryOrder, returnValue);
    }

    private static final int LLVM_CMPXCHG_VALUE = 0;
    private static final int LLVM_CMPXCHG_SUCCESS = 1;

    LLVMValueRef buildAtomicCmpXchg(LLVMValueRef addr, LLVMValueRef expected, LLVMValueRef newVal, MemoryOrderMode memoryOrder, boolean returnValue) {
        int successOrdering = atomicOrdering(memoryOrder, true);
        int failureOrdering = atomicOrdering(memoryOrder, false);
        LLVMValueRef cas = LLVMValueRef.of(seg(() -> LLVMFFM.buildAtomicCmpXchg(builder, addr.ref, expected.ref, newVal.ref, successOrdering, failureOrdering, FALSE)));
        return buildExtractValue(cas, returnValue ? LLVM_CMPXCHG_VALUE : LLVM_CMPXCHG_SUCCESS);
    }

    public LLVMValueRef buildAtomicXchg(LLVMValueRef address, LLVMValueRef value) {
        if (isObjectType(typeOf(value))) {
            boolean compressed = isCompressedPointerType(typeOf(value));
            return buildCall(helpers.getAtomicObjectXchgFunction(compressed), buildRawPointerCast(address), value);
        }
        return buildLLVMAtomicXchg(address, value);
    }

    LLVMValueRef buildLLVMAtomicXchg(LLVMValueRef address, LLVMValueRef value) {
        return buildAtomicRMW(LLVMAtomicRMWBinOp.XCHG, address, value);
    }

    public LLVMValueRef buildAtomicAdd(LLVMValueRef address, LLVMValueRef value) {
        return buildAtomicRMW(LLVMAtomicRMWBinOp.ADD, address, value);
    }

    private LLVMValueRef buildAtomicRMW(int operation, LLVMValueRef address, LLVMValueRef value) {
        return LLVMValueRef.of(seg(() -> LLVMFFM.buildAtomicRMW(builder, operation, address.ref, value.ref, LLVMAtomicOrdering.MONOTONIC, FALSE)), typeOf(value));
    }

    public void buildClearCache(LLVMValueRef start, LLVMValueRef end) {
        LLVMTypeRef clearCacheType = functionType(voidType(), rawPointerType(), rawPointerType());
        buildIntrinsicCall("llvm.clear_cache", clearCacheType, start, end);
    }

    private static int atomicOrdering(MemoryOrderMode memoryOrder, boolean canRelease) {
        return switch (memoryOrder) {
            case PLAIN, OPAQUE -> LLVMAtomicOrdering.MONOTONIC;
            case ACQUIRE -> LLVMAtomicOrdering.ACQUIRE;
            case RELEASE -> canRelease ? LLVMAtomicOrdering.RELEASE : LLVMAtomicOrdering.MONOTONIC;
            case RELEASE_ACQUIRE -> canRelease ? LLVMAtomicOrdering.ACQUIRE_RELEASE : LLVMAtomicOrdering.ACQUIRE;
            case VOLATILE -> LLVMAtomicOrdering.SEQUENTIALLY_CONSISTENT;
            default -> throw VMError.shouldNotReachHereUnexpectedInput(memoryOrder); // ExcludeFromJacocoGeneratedReport
        };
    }
}
