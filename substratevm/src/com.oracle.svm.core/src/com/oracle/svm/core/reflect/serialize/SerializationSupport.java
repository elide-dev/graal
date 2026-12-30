/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2020, 2020, Alibaba Group Holding Limited. All rights reserved.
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
package com.oracle.svm.core.reflect.serialize;

import java.lang.invoke.SerializedLambda;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.metadata.MetadataTracer;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.reflect.serialize.SerializationRegistry;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.java.LambdaUtils;

/** Constructor lookups that also implement missing-registration diagnostics and tracing. */
public final class SerializationSupport {
    private SerializationSupport() {
    }

    public static Object getRuntimeSerializationConstructorAccessor(Class<?> serializationTargetClass, Class<?> targetConstructorClass) {
        SubstrateUtil.guaranteeRuntimeOnly();
        Class<?> declaringClass = serializationTargetClass;

        if (LambdaUtils.isLambdaClass(declaringClass)) {
            declaringClass = SerializedLambda.class;
        }

        DynamicHub declaringHub = SubstrateUtil.cast(declaringClass, DynamicHub.class);
        DynamicHub targetConstructorHub = SubstrateUtil.cast(targetConstructorClass, DynamicHub.class);
        if (MetadataTracer.enabled() && SerializationRegistry.shouldTraceSerialization(declaringHub)) {
            MetadataTracer tracer = MetadataTracer.singleton();
            tracer.traceSerializationType(declaringClass);
            if (targetConstructorClass != declaringClass) {
                // Replay also needs the constructor declaring class.
                tracer.traceReflectionType(targetConstructorClass);
            }
        }
        for (var singleton : SerializationRegistry.layeredSingletons()) {
            Object constructorAccessor = singleton.getSerializationConstructorAccessor0(declaringHub, targetConstructorHub, declaringClass.getModifiers());
            if (constructorAccessor != null) {
                return constructorAccessor;
            }
        }

        String targetConstructorClassName = targetConstructorClass.getName();
        MissingSerializationRegistrationUtils.reportSerialization(declaringClass,
                        "type '" + declaringClass.getTypeName() + "' with target constructor class '" + targetConstructorClassName + "'");
        return null;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static Object getHostedSerializationConstructorAccessor(DynamicHub serializationTargetClass, DynamicHub targetConstructorClass) {
        SerializationRegistry serializationSupport = SerializationRegistry.currentLayer();
        DynamicHub declaringClass = serializationTargetClass;

        if (LambdaUtils.isLambdaClass(declaringClass.getHostedJavaClass())) {
            declaringClass = serializationSupport.getSerializedLambdaClass();
        }

        VMError.guarantee(BuildPhaseProvider.isHostedUniverseBuilt(), "Called too early, hosted universe was not built yet.");
        Object constructorAccessor = serializationSupport.getSerializationConstructorAccessor0(declaringClass, targetConstructorClass, declaringClass.getModifiers());
        if (constructorAccessor != null) {
            return constructorAccessor;
        }

        String targetConstructorClassName = targetConstructorClass.getName();
        MissingSerializationRegistrationUtils.reportSerialization(declaringClass.getHostedJavaClass(),
                        "type '" + declaringClass.getTypeName() + "' with target constructor class '" + targetConstructorClassName + "'");
        return null;
    }
}
