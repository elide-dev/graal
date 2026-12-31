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
package com.oracle.svm.interpreter.hosted;

import java.util.EnumSet;
import java.util.Set;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.graal.aarch64.SubstrateAArch64RegisterConfig;
import com.oracle.svm.core.graal.amd64.SubstrateAMD64RegisterConfig;
import com.oracle.svm.core.graal.meta.SubstrateRegisterConfig.ConfigKind;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.core.InvalidMethodPointerHandler;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.interpreter.InterpreterKnownCompiledEntryPoints;
import com.oracle.svm.interpreter.InterpreterStubSection;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.aarch64.AArch64;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.code.RegisterConfig;
import jdk.vm.ci.code.TargetDescription;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaAccessProvider;

/** Reconstruct the target calling convention for signatures first encountered at run time. */
final class GuestInterpreterStubs {
    private GuestInterpreterStubs() {
    }

    static void install(GuestAccess guest, int stubSize) {
        SubstrateTarget target = SubstrateTarget.singleton();
        Class<?> featureClass;
        if (target.arch instanceof AMD64) {
            featureClass = AMD64.CPUFeature.class;
        } else if (target.arch instanceof AArch64) {
            featureClass = AArch64.CPUFeature.class;
        } else {
            throw VMError.unsupportedFeature("Unsupported interpreter architecture " + target.arch);
        }
        var meta = guest.getProviders().getMetaAccess();
        var archConstructor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(target.arch.getClass()), EnumSet.class);
        JavaConstant arch = guest.invoke(archConstructor, null, features(guest, featureClass, target.arch.getFeatures()));
        var targetConstructor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(SubstrateTarget.class), Architecture.class, boolean.class, int.class, int.class, EnumSet.class);
        JavaConstant guestTarget = guest.invoke(targetConstructor, null, arch, JavaConstant.forBoolean(target.isMP), JavaConstant.forInt(target.stackAlignment),
                        JavaConstant.forInt(target.implicitNullCheckLimit), features(guest, featureClass, target.getRuntimeCheckedCPUFeatures()));

        // The interpreter and the runtime compiler must use the same application CPU features.
        GuestImageSingletonSupport.add(SubstrateTarget.class, guestTarget);
        GuestImageSingletonSupport.installRuntimeInstance(ReservedRegisters.singleton().getClass(), ReservedRegisters.class);
        var configKind = guest.lookupType(ConfigKind.class);
        configKind.initialize();
        JavaConstant kind = JVMCIReflectionUtil.readStaticField(configKind, ConfigKind.NATIVE_TO_JAVA.name());
        JavaConstant registers;
        if (target.arch instanceof AMD64) {
            var ctor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(SubstrateAMD64RegisterConfig.class), ConfigKind.class, MetaAccessProvider.class,
                            TargetDescription.class, boolean.class, boolean.class);
            registers = guest.invoke(ctor, null, kind, JavaConstant.NULL_POINTER, guestTarget, JavaConstant.TRUE, JavaConstant.forBoolean(RuntimeCompilation.isEnabled()));
        } else {
            var ctor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(SubstrateAArch64RegisterConfig.class), ConfigKind.class, MetaAccessProvider.class,
                            TargetDescription.class, boolean.class);
            registers = guest.invoke(ctor, null, kind, JavaConstant.NULL_POINTER, guestTarget, JavaConstant.TRUE);
        }
        var section = guest.lookupType(InterpreterStubSection.class);
        var ctor = JVMCIReflectionUtil.getDeclaredConstructor(meta, section, int.class, SubstrateTarget.class, RegisterConfig.class);
        GuestImageSingletonSupport.add(section, guest.invoke(ctor, null, JavaConstant.forInt(stubSize), guestTarget, registers));
    }

    record EntryPoints(JavaConstant abstractMethod, JavaConstant returnsFalse) {
    }

    static EntryPoints installEntryPoints(GuestAccess guest, FeatureImpl.BeforeAnalysisAccessImpl access) {
        var type = guest.lookupType(InterpreterKnownCompiledEntryPoints.class);
        var ref = guest.lookupType(MethodRef.class);
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, ref, ref, ref, ref, ref, ref);
        // A symbolic word cannot be boxed by the compiled generator. Resolve the target in
        // the analysis universe and construct each relocation directly in the guest.
        var notCompiled = guest.lookupMethod(guest.lookupType(InvalidMethodPointerHandler.class), "methodPointerNotCompiledHandler");
        JavaConstant missing = MethodRefSupport.createGuestMethodRef(access.getUniverse().lookup(notCompiled));
        JavaConstant illegalAccess = registerStub(guest, access, "throwIllegalAccessErrorStub");
        JavaConstant incompatible = registerStub(guest, access, "throwIncompatibleClassChangeErrorStub");
        JavaConstant abstractMethod = registerStub(guest, access, "throwAbstractMethodErrorStub");
        JavaConstant returnsTrue = registerStub(guest, access, "returnsTrueStub");
        JavaConstant returnsFalse = registerStub(guest, access, "returnsFalseStub");
        GuestImageSingletonSupport.add(type, guest.invoke(constructor, null, missing, illegalAccess, incompatible, abstractMethod, returnsTrue, returnsFalse));
        return new EntryPoints(abstractMethod, returnsFalse);
    }

    private static JavaConstant registerStub(GuestAccess guest, FeatureImpl.BeforeAnalysisAccessImpl access, String name) {
        var method = access.getUniverse().lookup(guest.lookupMethod(guest.lookupType(InterpreterKnownCompiledEntryPoints.class), name));
        access.registerAsRoot(method, false, "Interpreter entry point " + name);
        return MethodRefSupport.createGuestMethodRef(method);
    }

    private static JavaConstant features(GuestAccess guest, Class<?> featureClass, Set<?> features) {
        var featureType = guest.lookupType(featureClass);
        featureType.initialize();
        var mirror = guest.getProviders().getConstantReflection().asJavaClass(featureType);
        JavaConstant set = guest.invokeStatic(guest.lookupMethod(guest.lookupType(EnumSet.class), "noneOf", Class.class), mirror);
        var add = guest.lookupMethod(guest.lookupType(Set.class), "add", Object.class);
        for (Object feature : features) {
            guest.invoke(add, set, JVMCIReflectionUtil.readStaticField(featureType, ((Enum<?>) feature).name()));
        }
        return set;
    }
}
