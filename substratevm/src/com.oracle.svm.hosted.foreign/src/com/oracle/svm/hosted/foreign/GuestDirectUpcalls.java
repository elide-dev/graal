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

import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DirectMethodHandleDesc.Kind;
import java.lang.constant.MethodHandleDesc;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.function.UnaryOperator;

import com.oracle.svm.core.foreign.DirectUpcallBindings;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.foreign.abi.AbstractLinker;
import jdk.internal.foreign.abi.LinkerOptions;
import jdk.internal.foreign.abi.SharedUtils;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Resolve and adapt direct upcalls in the VM that owns the target. The builder can compare
 * symbolic descriptors and compute calling conventions without loading an application class.
 * The method handle, captured bindings and the hidden binding class stay in their original VM.
 */
final class GuestDirectUpcalls {
    private GuestDirectUpcalls() {
    }

    record Target(JavaConstant handle, JavaConstant descriptor, DirectMethodHandleDesc symbolic, ResolvedJavaMethod method) {
        boolean needsReceiver() {
            return symbolic.kind() != Kind.STATIC;
        }
    }

    /** Unreflect a callback from reachability metadata using the lookup in the method's VM. */
    static JavaConstant unreflect(ResolvedJavaMethod method) {
        GuestAccess guest = GuestAccess.get();
        var lookupType = guest.lookupType(MethodHandles.Lookup.class);
        lookupType.initialize();
        JavaConstant lookup = JVMCIReflectionUtil.readStaticField(lookupType, "IMPL_LOOKUP");
        return guest.invoke(guest.lookupMethod(lookupType, "unreflect", Method.class), lookup, guest.asExecutableConstant(method));
    }

    static Target resolve(JavaConstant handle) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant optional = guest.invoke(guest.lookupMethod(guest.lookupType(MethodHandle.class), "describeConstable"), handle);
        JavaConstant desc = guest.invoke(guest.lookupMethod(guest.lookupType(Optional.class), "orElse", Object.class), optional, JavaConstant.NULL_POINTER);
        var directType = guest.lookupType(DirectMethodHandleDesc.class);
        if (!directType.isInstance(desc)) {
            throw invalidTarget();
        }
        Kind kind = guest.asSafeHostObject(Kind.class, guest.invoke(guest.lookupMethod(directType, "kind"), desc));
        if (kind != Kind.STATIC && kind != Kind.VIRTUAL && kind != Kind.SPECIAL) {
            throw invalidTarget();
        }
        JavaConstant owner = guest.invoke(guest.lookupMethod(directType, "owner"), desc);
        String ownerName = guest.asHostString(guest.invoke(guest.lookupMethod(guest.lookupType(ClassDesc.class), "descriptorString"), owner));
        String name = guest.asHostString(guest.invoke(guest.lookupMethod(directType, "methodName"), desc));
        String signature = guest.asHostString(guest.invoke(guest.lookupMethod(directType, "lookupDescriptor"), desc));
        var symbolic = MethodHandleDesc.of(kind, ClassDesc.ofDescriptor(ownerName), name, signature);
        return new Target(handle, desc, symbolic, reflect(guest, handle));
    }

    private static IllegalArgumentException invalidTarget() {
        return new IllegalArgumentException("Target must be a direct method handle to a static, virtual, or special method");
    }

    private static ResolvedJavaMethod reflect(GuestAccess guest, JavaConstant handle) {
        var reflectAs = guest.lookupMethod(guest.lookupType(MethodHandles.class), "reflectAs", Class.class, MethodHandle.class);
        JavaConstant executable = guest.getProviders().getConstantReflection().asJavaClass(guest.lookupType(Executable.class));
        return guest.asResolvedJavaMethod(guest.invokeStatic(reflectAs, executable, handle));
    }

    static JavaConstant options(JavaConstant descriptor, JavaConstant[] options) {
        GuestAccess guest = GuestAccess.get();
        var method = guest.lookupMethod(guest.lookupType(LinkerOptions.class), "forUpcall", FunctionDescriptor.class, Linker.Option[].class);
        return guest.invokeStatic(method, descriptor, guest.asArrayConstant(guest.lookupType(Linker.Option.class), options));
    }

    static JavaConstant stripNames(JavaConstant descriptor) {
        GuestAccess guest = GuestAccess.get();
        return guest.invokeStatic(guest.lookupMethod(guest.lookupType(AbstractLinker.class), "stripNames", FunctionDescriptor.class), descriptor);
    }

    /**
     * The JDK creates a factory that captures the binding maker. Reuse it for a given normalized
     * signature, and name its hidden class before exposing a bound handle to analysis.
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+13/src/java.base/share/classes/jdk/internal/foreign/abi/UpcallLinker.java#L62-L110")
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+13/src/java.base/share/classes/jdk/internal/foreign/abi/SharedUtils.java#L201-L207")
    static JavaConstant createBindingsMaker(JavaConstant nativeFd, JavaConstant options, boolean receiver, boolean inMemoryReturn,
                    ForeignStubRenamingSubstitutionProcessor renaming, String stableName) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant targetFd = receiver ? guest.invokeStatic(guest.lookupMethod(guest.lookupType(DirectUpcallBindings.class), "withReceiverLayout", FunctionDescriptor.class), nativeFd) : nativeFd;
        JavaConstant type = guest.invoke(guest.lookupMethod(guest.lookupType(FunctionDescriptor.class), "toMethodType"), targetFd);
        JavaConstant linker = guest.invokeStatic(guest.lookupMethod(guest.lookupType(Linker.class), "nativeLinker"));
        var linkerType = guest.getProviders().getMetaAccess().lookupJavaType(linker);
        var arrange = guest.lookupMethod(linkerType, "arrangeUpcall", MethodType.class, FunctionDescriptor.class, LinkerOptions.class);
        JavaConstant factory = guest.invoke(arrange, linker, type, targetFd, options);
        if (inMemoryReturn) {
            // SharedUtils.arrangeUpcallHelper wraps the original factory for in-memory returns.
            factory = captured(guest, factory, AbstractLinker.UpcallStubFactory.class);
        }
        JavaConstant maker = captured(guest, factory, UnaryOperator.class);
        JavaConstant specializedBindings = captured(guest, maker, MethodHandle.class);
        renaming.register(reflect(guest, specializedBindings).getDeclaringClass(), stableName);
        return maker;
    }

    private static JavaConstant captured(GuestAccess guest, JavaConstant closure, Class<?> expected) {
        var type = guest.getProviders().getMetaAccess().lookupJavaType(closure);
        var fieldType = guest.lookupType(expected);
        ResolvedJavaField found = null;
        for (ResolvedJavaField field : type.getInstanceFields(false)) {
            if (fieldType.isAssignableFrom(field.getType().resolve(type))) {
                VMError.guarantee(found == null, "Ambiguous captured %s in %s", fieldType, type);
                found = field;
            }
        }
        VMError.guarantee(found != null, "Missing captured %s in %s", fieldType, type);
        JavaConstant value = guest.getProviders().getConstantReflection().readFieldValue(found, closure);
        VMError.guarantee(value != null && !value.isNull(), "Cannot read captured field %s", found);
        return value;
    }

    static JavaConstant bind(Target target, JavaConstant maker, boolean inMemoryReturn, boolean dropReturn) {
        GuestAccess guest = GuestAccess.get();
        var helpers = guest.lookupType(DirectUpcallBindings.class);
        JavaConstant handle = target.handle();
        if (target.needsReceiver()) {
            handle = guest.invokeStatic(guest.lookupMethod(helpers, "withReceiver", MethodHandle.class), handle);
        }
        if (inMemoryReturn) {
            var adapt = guest.lookupMethod(guest.lookupType(SharedUtils.class), "adaptUpcallForIMR", MethodHandle.class, boolean.class);
            handle = guest.invokeStatic(adapt, handle, JavaConstant.forBoolean(dropReturn));
        }
        return guest.invokeStatic(guest.lookupMethod(helpers, "bind", UnaryOperator.class, MethodHandle.class), maker, handle);
    }
}
