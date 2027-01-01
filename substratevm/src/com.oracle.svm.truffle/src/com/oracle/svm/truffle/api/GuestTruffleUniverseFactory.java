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
package com.oracle.svm.truffle.api;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.graal.meta.GuestUniverseFactory;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.truffle.compiler.TruffleCompilerRuntime.InlineKind;
import com.oracle.truffle.compiler.TruffleCompilerRuntime.LoopExplosionKind;

import jdk.graal.compiler.truffle.ConstantFieldInfo;
import jdk.graal.compiler.truffle.PartialEvaluationMethodInfo;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Reconstruct Truffle's analysis flags in the guest. Canonicalize the guest values per build,
 * preserving the identity of the guest's child and children field markers.
 */
final class GuestTruffleUniverseFactory extends GuestUniverseFactory {
    private final boolean javaInstrumentationActive;
    private final ConcurrentMap<PartialEvaluationMethodInfo, JavaConstant> methodInfos = new ConcurrentHashMap<>();
    private final ConcurrentMap<ConstantFieldInfo, JavaConstant> fieldInfos = new ConcurrentHashMap<>();
    private final ResolvedJavaMethod methodInfoConstructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(PartialEvaluationMethodInfo.class),
                    guest.lookupType(LoopExplosionKind.class), guest.lookupType(InlineKind.class), guest.lookupType(InlineKind.class),
                    guest.elements.primitiveBoolean, guest.elements.primitiveBoolean);

    GuestTruffleUniverseFactory(boolean javaInstrumentationActive) {
        this(GuestAccess.get(), javaInstrumentationActive);
    }

    private GuestTruffleUniverseFactory(GuestAccess access, boolean javaInstrumentationActive) {
        super(JVMCIReflectionUtil.getUniqueDeclaredMethod(access.lookupType(SubstrateTruffleType.class), "createInGuest",
                                        access.elements.primitiveInt, DynamicHubUtils.guestType(), access.elements.primitiveBoolean),
                        access.lookupMethod(access.lookupType(SubstrateTruffleMethod.class), "createInGuest",
                                        int.class, byte[].class, int.class, String.class, int.class,
                                        SubstrateType.class, SubstrateType[].class, SubstrateType.class, PartialEvaluationMethodInfo.class),
                        access.lookupMethod(access.lookupType(SubstrateTruffleField.class), "createInGuest",
                                        String.class, int.class, int.class, SubstrateType.class, SubstrateType.class, ConstantFieldInfo.class));
        this.javaInstrumentationActive = javaInstrumentationActive;
    }

    @Override
    protected JavaConstant typeInfo(AnalysisType type) {
        return JavaConstant.forBoolean(SubstrateTruffleUniverseFactory.isValueType(type));
    }

    @Override
    protected JavaConstant methodInfo(AnalysisMethod method) {
        PartialEvaluationMethodInfo info = SubstrateTruffleUniverseFactory.createPartialEvaluationMethodInfo(javaInstrumentationActive, method);
        return methodInfos.computeIfAbsent(info, key -> guest.invoke(methodInfoConstructor, null,
                        guestEnum(key.loopExplosion()), guestEnum(key.inlineForPartialEvaluation()), guestEnum(key.inlineForTruffleBoundary()),
                        JavaConstant.forBoolean(key.isInlineable()), JavaConstant.forBoolean(key.isSpecializationMethod())));
    }

    private JavaConstant guestEnum(Enum<?> value) {
        var type = guest.lookupType(value.getDeclaringClass());
        type.initialize();
        return JVMCIReflectionUtil.readStaticField(type, value.name());
    }

    @Override
    protected JavaConstant fieldInfo(AnalysisField field) {
        ConstantFieldInfo info = SubstrateTruffleUniverseFactory.createConstantFieldInfo(field);
        if (info == null) {
            return JavaConstant.NULL_POINTER;
        }
        return fieldInfos.computeIfAbsent(info, key -> {
            var type = guest.lookupType(ConstantFieldInfo.class);
            type.initialize();
            if (key.isChild() || key.isChildren()) {
                return JVMCIReflectionUtil.readStaticField(type, key.isChild() ? "CHILD" : "CHILDREN");
            }
            return guest.invokeStatic(guest.lookupMethod(type, "forDimensions", int.class), JavaConstant.forInt(key.getDimensions()));
        });
    }
}
