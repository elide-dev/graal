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
package com.oracle.svm.hosted;

import java.util.EnumSet;
import java.util.Set;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.aarch64.AArch64;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.meta.JavaConstant;

/** The interpreter and the runtime compiler share the application's target and reserved registers. */
public final class GuestCompilationTarget {
    private GuestCompilationTarget() {
    }

    public static JavaConstant install(GuestAccess guest) {
        if (GuestImageSingletonSupport.contains(SubstrateTarget.class)) {
            return GuestImageSingletonSupport.lookup(SubstrateTarget.class);
        }
        SubstrateTarget target = ImageSingletons.lookup(SubstrateTarget.class);
        Class<?> featureClass;
        if (target.arch instanceof AMD64) {
            featureClass = AMD64.CPUFeature.class;
        } else if (target.arch instanceof AArch64) {
            featureClass = AArch64.CPUFeature.class;
        } else {
            throw VMError.unsupportedFeature("Unsupported application architecture " + target.arch);
        }
        var meta = guest.getProviders().getMetaAccess();
        var archConstructor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(target.arch.getClass()), EnumSet.class);
        JavaConstant arch = guest.invoke(archConstructor, null, features(guest, featureClass, target.arch.getFeatures()));
        var targetConstructor = JVMCIReflectionUtil.getDeclaredConstructor(meta, guest.lookupType(SubstrateTarget.class), Architecture.class, boolean.class, int.class, int.class, EnumSet.class);
        JavaConstant guestTarget = guest.invoke(targetConstructor, null, arch, JavaConstant.forBoolean(target.isMP), JavaConstant.forInt(target.stackAlignment),
                        JavaConstant.forInt(target.implicitNullCheckLimit), features(guest, featureClass, target.getRuntimeCheckedCPUFeatures()));

        GuestImageSingletonSupport.add(SubstrateTarget.class, guestTarget);
        GuestImageSingletonSupport.installRuntimeInstance(ImageSingletons.lookup(ReservedRegisters.class).getClass(), ReservedRegisters.class);
        return guestTarget;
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
