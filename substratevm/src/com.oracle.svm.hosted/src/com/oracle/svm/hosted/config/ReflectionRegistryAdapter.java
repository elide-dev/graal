/*
 * Copyright (c) 2023, 2024, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.config;

import static com.oracle.svm.core.MissingRegistrationUtils.throwMissingRegistrationErrors;

import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.svm.configure.ClassNameSupport;
import com.oracle.svm.configure.ConfigurationTypeDescriptor;
import com.oracle.svm.configure.NamedConfigurationTypeDescriptor;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.hosted.reflect.serialize.SerializationFeature;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.vm.ci.meta.ResolvedJavaType;

public final class ReflectionRegistryAdapter extends RegistryAdapter {
    private final JVMCIRegistrationSupport.Reflection reflectionSupport;

    ReflectionRegistryAdapter(JVMCIRegistrationSupport.Reflection registry, ImageClassLoader classLoader) {
        super(registry, classLoader);
        this.reflectionSupport = registry;
    }

    @Override
    public void registerType(AccessCondition condition, ResolvedJavaType type) {
        super.registerType(condition, type);
        if (JVMCIReflectionUtil.isProxyClass(type)) {
            ImageSingletons.lookup(ProxyRegistry.class).registerResolvedProxy(condition, false, type.getInterfaces());
        }
    }

    @Override
    public TypeResult<List<ResolvedJavaType>> resolveTypes(AccessCondition condition, ConfigurationTypeDescriptor typeDescriptor, boolean allowPrimitives, boolean jniAccessible) {
        TypeResult<List<ResolvedJavaType>> result = super.resolveTypes(condition, typeDescriptor, allowPrimitives, jniAccessible);
        if (!result.isPresent() && typeDescriptor instanceof NamedConfigurationTypeDescriptor namedDescriptor) {
            String reflectionName = ClassNameSupport.typeNameToReflectionName(namedDescriptor.name());
            Throwable classLookupException = result.getException();
            if (classLookupException instanceof LinkageError) {
                reflectionSupport.registerClassLookupException(condition, reflectionName, classLookupException);
            } else if (throwMissingRegistrationErrors() && jniAccessible && classLookupException instanceof ClassNotFoundException) {
                JVMCIRegistrationSupport.forJNI().registerClassLookup(condition, false, reflectionName);
            }
        }
        return result;
    }

    @Override
    public void registerAsSerializable(AccessCondition condition, ResolvedJavaType type) {
        SerializationFeature.registerConfiguredType(condition, type);
    }

    @Override
    public void registerAsJniAccessed(AccessCondition condition, ResolvedJavaType type) {
        JVMCIRegistrationSupport.forJNI().register(condition, false, type);
    }
}
