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
package com.oracle.svm.hosted.foreign;

import com.oracle.svm.core.IsolateListenerSupport;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.foreign.FunctionDescriptor;
import java.lang.invoke.MethodType;
import java.util.function.Function;

import org.graalvm.nativeimage.c.function.CFunctionPointer;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.foreign.AbiUtils;
import com.oracle.svm.core.foreign.ForeignFunctionsRuntime;
import com.oracle.svm.core.foreign.JavaEntryPointInfo;
import com.oracle.svm.core.foreign.NativeEntryPointInfo;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.meta.MethodPointer;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.foreign.abi.VMStorage;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

/**
 * Populate the runtime stub tables in the VM that owns the image heap. The builder chooses the
 * ABI and generates the stubs. The guest must use its own method types and register assignments
 * when linking handles at run time.
 */
final class GuestForeignFunctions {
    private GuestForeignFunctions() {
    }

    static void install(AbiUtils abi, boolean linkedUpcalls) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var abiType = guest.lookupType(AbiUtils.class);
            JavaConstant guestAbi = JVMCIReflectionUtil.newInstance(guest.lookupType(abi.getClass()));
            GuestImageSingletonSupport.add(abiType, guestAbi);

            var runtime = guest.lookupType(ForeignFunctionsRuntime.class);
            var function = guest.lookupType(Function.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(runtime, abiType, function, function, guest.elements.primitiveBoolean);
            // Stub creation is a builder operation. No builder functions cross into the guest.
            GuestImageSingletonSupport.add(runtime, guest.invoke(constructor, null, guestAbi, JavaConstant.NULL_POINTER, JavaConstant.NULL_POINTER, JavaConstant.forBoolean(linkedUpcalls)));
        }
    }

    static void registerLinkedPool() {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var runtime = guest.lookupType(ForeignFunctionsRuntime.class);
            var pool = guest.invoke(guest.lookupMethod(runtime, "getLinkedPool"), GuestImageSingletonSupport.lookup(runtime));
            var register = guest.lookupMethod(guest.lookupType(IsolateListenerSupport.class), "register", IsolateListenerSupport.IsolateListener.class);
            guest.invoke(register, GuestImageSingletonSupport.lookup(IsolateListenerSupport.class), pool);
        }
    }

    static void installTrampoline(AbiUtils.TrampolineCode code) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            // The template is allocated during registration. Fill it when the assembler is available.
            var type = guest.lookupType(ForeignFunctionsRuntime.class);
            var set = guest.lookupMethod(type, "setTrampolineTemplate", byte[].class, int.class, int.class, int.class);
            JavaConstant assembly = guest.createPrimitiveArray(JavaKind.Byte, code.assembly().length);
            for (int i = 0; i < code.assembly().length; i++) {
                guest.writeArrayElement(assembly, i, JavaConstant.forByte(code.assembly()[i]));
            }
            guest.invoke(set, GuestImageSingletonSupport.lookup(type), assembly, JavaConstant.forInt(code.isolateOffset()),
                            JavaConstant.forInt(code.methodHandleOffset()), JavaConstant.forInt(code.stubOffset()));
        }
    }

    static void registerUpcall(JavaEntryPointInfo info, MethodPointer pointer) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            register(guest, "addUpcallStubPointer", JavaEntryPointInfo.class, upcallKey(guest, info), pointer);
        }
    }

    static void registerDirectUpcall(JavaConstant descriptor, JavaEntryPointInfo info, JavaConstant nativeFd, MethodPointer pointer) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var type = guest.lookupType(ForeignFunctionsRuntime.class);
            var add = guest.lookupMethod(type, "addDirectUpcallStubPointer", DirectMethodHandleDesc.class, JavaEntryPointInfo.class, FunctionDescriptor.class, CFunctionPointer.class);
            JavaConstant result = guest.invoke(add, GuestImageSingletonSupport.lookup(type), descriptor, upcallKey(guest, info), nativeFd, MethodRefSupport.asGuestReference(pointer));
            VMError.guarantee(result.asBoolean(), "Duplicate guest direct upcall for %s", descriptor);
        }
    }

    private static JavaConstant upcallKey(GuestAccess guest, JavaEntryPointInfo info) {
        var storageArray = guest.elements.jdk_internal_foreign_abi_VMStorage.getArrayClass();
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(JavaEntryPointInfo.class),
                        guest.lookupType(MethodType.class), storageArray, storageArray, guest.elements.primitiveLong);
        return guest.invoke(constructor, null, methodType(guest, info.handleType()), storages(guest, info.parametersAssignment()),
                        storages(guest, info.returnAssignment()), JavaConstant.forLong(info.buffersReturn() ? info.returnBufferSize() : 0));
    }

    static void registerDowncall(NativeEntryPointInfo info, MethodPointer pointer) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var storageArray = guest.elements.jdk_internal_foreign_abi_VMStorage.getArrayClass();
            var bool = guest.elements.primitiveBoolean;
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(NativeEntryPointInfo.class),
                            guest.lookupType(MethodType.class), storageArray, storageArray, bool, bool, bool, bool);
            JavaConstant key = guest.invoke(constructor, null, methodType(guest, info.methodType()), storages(guest, info.parametersAssignment()), storages(guest, info.returnsAssignment()),
                            JavaConstant.forBoolean(info.needsReturnBuffer()), JavaConstant.forBoolean(info.capturesCallState()),
                            JavaConstant.forBoolean(!info.skipsTransition()), JavaConstant.forBoolean(info.allowHeapAccess()));
            register(guest, "addDowncallStubPointer", NativeEntryPointInfo.class, key, pointer);
        }
    }

    static void registerInvoker(MethodType type, MethodPointer pointer) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            register(guest, "addDowncallStubInvokerPointer", MethodType.class, methodType(guest, type), pointer);
        }
    }

    private static void register(GuestAccess guest, String name, Class<?> keyType, JavaConstant key, MethodPointer pointer) {
        var type = guest.lookupType(ForeignFunctionsRuntime.class);
        var add = guest.lookupMethod(type, name, keyType, CFunctionPointer.class);
        JavaConstant reference = MethodRefSupport.asGuestReference(pointer);
        VMError.guarantee(guest.invoke(add, GuestImageSingletonSupport.lookup(type), key, reference).asBoolean(), "Duplicate guest stub for %s", key);
    }

    static JavaConstant methodType(GuestAccess guest, MethodType type) {
        // The leaf signature contains only JDK carriers.
        var fromDescriptor = guest.lookupMethod(guest.lookupType(MethodType.class), "fromMethodDescriptorString", String.class, ClassLoader.class);
        return guest.invokeStatic(fromDescriptor, guest.asGuestString(type.toMethodDescriptorString()), JavaConstant.NULL_POINTER);
    }

    private static JavaConstant storages(GuestAccess guest, VMStorage[] storages) {
        var type = guest.elements.jdk_internal_foreign_abi_VMStorage;
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveByte, guest.elements.primitiveShort, guest.elements.primitiveInt, guest.elements.java_lang_String);
        JavaConstant[] result = new JavaConstant[storages.length];
        for (int i = 0; i < storages.length; i++) {
            VMStorage storage = storages[i];
            if (storage == null) {
                // A critical downcall can pass an address as a base and offset pair.
                result[i] = JavaConstant.NULL_POINTER;
            } else {
                result[i] = guest.invoke(constructor, null, JavaConstant.forByte(storage.type()), JavaConstant.forShort(storage.segmentMaskOrSize()),
                                JavaConstant.forInt(storage.indexOrOffset()), storage.debugName() == null ? JavaConstant.NULL_POINTER : guest.asGuestString(storage.debugName()));
            }
        }
        return guest.asArrayConstant(type, result);
    }
}
