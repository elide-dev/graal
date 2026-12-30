/*
 * Copyright (c) 2019, 2024, Oracle and/or its affiliates. All rights reserved.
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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.svm.configure.ClassNameSupport;
import com.oracle.svm.configure.ConfigurationParser;
import com.oracle.svm.configure.ConfigurationTypeDescriptor;
import com.oracle.svm.configure.LambdaConfigurationTypeDescriptor;
import com.oracle.svm.configure.NamedConfigurationTypeDescriptor;
import com.oracle.svm.configure.ProxyConfigurationTypeDescriptor;
import com.oracle.svm.configure.ReflectionConfigurationParserDelegate;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.lambda.LambdaParser;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.hosted.reflect.GuestClassQueries.GuestLinkageError;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Resolve metadata in the application VM. The parser never needs a builder-side class mirror. */
public class RegistryAdapter implements ReflectionConfigurationParserDelegate<AccessCondition, ResolvedJavaType> {
    protected final JVMCIRegistrationSupport registry;
    private final ImageClassLoader classLoader;

    static RegistryAdapter create(JVMCIRegistrationSupport registry, ImageClassLoader classLoader) {
        if (registry instanceof JVMCIRegistrationSupport.Reflection reflection) {
            return new ReflectionRegistryAdapter(reflection, classLoader);
        } else if (registry instanceof JVMCIRegistrationSupport.JNI jni) {
            return new JNIRegistryAdapter(jni, classLoader);
        }
        return new RegistryAdapter(registry, classLoader);
    }

    RegistryAdapter(JVMCIRegistrationSupport registry, ImageClassLoader classLoader) {
        this.registry = registry;
        this.classLoader = classLoader;
    }

    @Override
    public void registerType(AccessCondition condition, ResolvedJavaType type) {
        registry.register(condition, false, type);
    }

    @Override
    public TypeResult<ResolvedJavaType> resolveType(AccessCondition condition, ConfigurationTypeDescriptor typeDescriptor, boolean allowPrimitives, boolean jniAccessible) {
        return TypeResult.toSingleElement(resolveTypes(condition, typeDescriptor, allowPrimitives, jniAccessible));
    }

    @Override
    public TypeResult<List<ResolvedJavaType>> resolveTypes(AccessCondition condition, ConfigurationTypeDescriptor typeDescriptor, boolean allowPrimitives, boolean jniAccessible) {
        TypeResult<List<ResolvedJavaType>> result = resolveTypesInternal(typeDescriptor, allowPrimitives);
        if (typeDescriptor.getDescriptorType() == ConfigurationTypeDescriptor.Kind.NAMED && !result.isPresent()) {
            if (throwMissingRegistrationErrors() && result.getException() instanceof ClassNotFoundException) {
                registry.registerClassLookup(condition, false, result.getName());
            }
        }
        return result;
    }

    private TypeResult<ResolvedJavaType> resolveTypeInternal(ConfigurationTypeDescriptor typeDescriptor, boolean allowPrimitives) {
        switch (typeDescriptor.getDescriptorType()) {
            case NAMED -> {
                return resolveNamedType((NamedConfigurationTypeDescriptor) typeDescriptor, allowPrimitives);
            }
            case PROXY -> {
                return resolveProxyType((ProxyConfigurationTypeDescriptor) typeDescriptor);
            }
            default -> {
                throw VMError.shouldNotReachHere("Unknown type descriptor kind: %s", typeDescriptor.getDescriptorType());
            }
        }
    }

    private TypeResult<List<ResolvedJavaType>> resolveTypesInternal(ConfigurationTypeDescriptor typeDescriptor, boolean allowPrimitives) {
        if (Objects.requireNonNull(typeDescriptor.getDescriptorType()) == ConfigurationTypeDescriptor.Kind.LAMBDA) {
            return resolveLambdaType((LambdaConfigurationTypeDescriptor) typeDescriptor);
        }
        return TypeResult.toList(resolveTypeInternal(typeDescriptor, allowPrimitives));
    }

    private TypeResult<ResolvedJavaType> resolveNamedType(NamedConfigurationTypeDescriptor namedDescriptor, boolean allowPrimitives) {
        String reflectionName = ClassNameSupport.typeNameToReflectionName(namedDescriptor.name());
        if (allowPrimitives && reflectionName.indexOf('.') == -1) {
            ResolvedJavaType primitive = classLoader.guestTypes.typeForPrimitive(reflectionName);
            if (primitive != null) {
                return TypeResult.forType(reflectionName, primitive);
            }
        }
        return GuestClassQueries.typeForName(reflectionName);
    }

    private TypeResult<ResolvedJavaType> resolveProxyType(ProxyConfigurationTypeDescriptor typeDescriptor) {
        String typeName = typeDescriptor.toString();
        List<TypeResult<ResolvedJavaType>> interfaceResults = typeDescriptor.interfaceNames().stream()
                        .map(interfaceTypeName -> resolveNamedType(NamedConfigurationTypeDescriptor.fromTypeName(interfaceTypeName), false)).toList();
        List<ResolvedJavaType> interfaces = new ArrayList<>();
        for (TypeResult<ResolvedJavaType> intf : interfaceResults) {
            if (!intf.isPresent()) {
                return TypeResult.forException(typeName, intf.getException());
            }
            interfaces.add(intf.get());
        }
        try {
            ResolvedJavaType proxyClass = ProxyRegistry.getProxyType(interfaces.toArray(ResolvedJavaType[]::new));
            return TypeResult.forType(typeName, proxyClass);
        } catch (Throwable t) {
            return TypeResult.forException(typeName, t);
        }
    }

    private TypeResult<List<ResolvedJavaType>> resolveLambdaType(LambdaConfigurationTypeDescriptor typeDescriptor) {
        TypeResult<ResolvedJavaType> declaringClass = resolveTypeInternal(typeDescriptor.declaringClass(), false);
        if (!declaringClass.isPresent()) {
            return TypeResult.forException(typeDescriptor.toString(), declaringClass.getException());
        }
        TypeResult<ResolvedJavaMethod> declaringMethod = null;
        if (typeDescriptor.declaringMethod() != null) {
            declaringMethod = resolveMethod(declaringClass.get(), typeDescriptor.declaringMethod());
            if (!declaringMethod.isPresent()) {
                return TypeResult.forException(typeDescriptor.toString(), declaringMethod.getException());
            }
        }
        List<ResolvedJavaType> implementedInterfaces = new ArrayList<>();
        for (NamedConfigurationTypeDescriptor interfaceDescriptor : typeDescriptor.interfaces()) {
            TypeResult<ResolvedJavaType> intf = resolveNamedType(interfaceDescriptor, false);
            if (!intf.isPresent()) {
                return TypeResult.forException(typeDescriptor.toString(), intf.getException());
            }
            implementedInterfaces.add(intf.get());
        }

        List<ResolvedJavaType> lambdaClasses;
        try {
            if (declaringMethod == null) {
                lambdaClasses = LambdaParser.getLambdaClassesInClass(declaringClass.get(), implementedInterfaces);
            } else {
                lambdaClasses = LambdaParser.getLambdaClassesInMethod(declaringMethod.get(), implementedInterfaces);
            }
            return !lambdaClasses.isEmpty() ? TypeResult.forType(typeDescriptor.toString(), lambdaClasses)
                            : exceptionResult(typeDescriptor, declaringClass, declaringMethod, implementedInterfaces, null);
        } catch (Throwable t) {
            return exceptionResult(typeDescriptor, declaringClass, declaringMethod, implementedInterfaces, t);
        }
    }

    private static TypeResult<List<ResolvedJavaType>> exceptionResult(ConfigurationTypeDescriptor typeDescriptor, TypeResult<ResolvedJavaType> declaringClass,
                    TypeResult<ResolvedJavaMethod> declaringMethod,
                    List<ResolvedJavaType> implementedInterfaces, Throwable cause) {
        NoClassDefFoundError error = new NoClassDefFoundError(
                        "No lambda class found in " + (declaringMethod != null ? declaringMethod.get() : declaringClass.get()) + " implementing " + implementedInterfaces);
        if (cause != null) {
            error.initCause(cause);
        }
        return TypeResult.forException(typeDescriptor.toString(), error);
    }

    private TypeResult<ResolvedJavaMethod> resolveMethod(ResolvedJavaType declaringClass, ConfigurationParser.ConfigurationMethodDescriptor methodDescriptor) {
        String name = methodDescriptor.name();
        List<ResolvedJavaType> parameterTypes = new ArrayList<>();
        for (NamedConfigurationTypeDescriptor parameterType : methodDescriptor.parameterTypes()) {
            TypeResult<ResolvedJavaType> resolvedParameterType = resolveNamedType(parameterType, true);
            if (!resolvedParameterType.isPresent()) {
                return TypeResult.forException(resolvedParameterType.getName(), resolvedParameterType.getException());
            }
            parameterTypes.add(resolvedParameterType.get());
        }
        ResolvedJavaMethod method = GuestClassQueries.declaredMethod(declaringClass, name, parameterTypes.toArray(ResolvedJavaType[]::new));
        return method == null ? TypeResult.forException(methodDescriptor.toString(), new NoSuchMethodException(name)) : TypeResult.forType(methodDescriptor.toString(), method);
    }

    @Override
    public void registerPublicClasses(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerDeclaredClasses(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerRecordComponents(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerPermittedSubclasses(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerNestMembers(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerSigners(AccessCondition condition, ResolvedJavaType type) {
    }

    /**
     * A combined reflection entry can opt into JNI access. Resolve each member only once and
     * register the same element with both registries. Legacy JNI files use just the JNI registry.
     */
    private void forEachRegistry(boolean jniAccessible, Consumer<JVMCIRegistrationSupport> action) {
        VMError.guarantee(!(registry instanceof JVMCIRegistrationSupport.JNI) || jniAccessible, "Expected a JNI query");
        action.accept(registry);
        if (jniAccessible && registry instanceof JVMCIRegistrationSupport.Reflection) {
            action.accept(JVMCIRegistrationSupport.forJNI());
        }
    }

    private void registerFields(AccessCondition condition, boolean allowWrite, boolean jniAccessible, ResolvedJavaField... fields) {
        forEachRegistry(jniAccessible, target -> {
            for (ResolvedJavaField field : fields) {
                target.register(condition, allowWrite, false, field);
            }
        });
    }

    private void registerExecutables(AccessCondition condition, boolean jniAccessible, ResolvedJavaMethod... methods) {
        forEachRegistry(jniAccessible, target -> {
            for (ResolvedJavaMethod method : methods) {
                target.register(condition, false, method);
            }
        });
    }

    @Override
    public void registerPublicFields(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerFields(condition, false, jniAccessible, GuestClassQueries.fields(type, false));
        }
    }

    @Override
    public void registerDeclaredFields(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerFields(condition, false, jniAccessible, GuestClassQueries.fields(type, true));
        }
    }

    @Override
    public void registerPublicMethods(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerExecutables(condition, jniAccessible, GuestClassQueries.methods(type, false));
        }
    }

    @Override
    public void registerDeclaredMethods(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerExecutables(condition, jniAccessible, GuestClassQueries.methods(type, true));
        }
    }

    @Override
    public void registerPublicConstructors(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerExecutables(condition, jniAccessible, GuestClassQueries.constructors(type, false));
        }
    }

    @Override
    public void registerDeclaredConstructors(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        if (!queriedOnly) {
            registerExecutables(condition, jniAccessible, GuestClassQueries.constructors(type, true));
        }
    }

    @Override
    public final void registerField(AccessCondition condition, ResolvedJavaType type, String fieldName, boolean allowWrite, boolean jniAccessible) throws NoSuchFieldException {
        ResolvedJavaField field = GuestClassQueries.declaredField(type, fieldName);
        if (field != null) {
            registerFields(condition, allowWrite, jniAccessible, field);
        } else if (throwMissingRegistrationErrors()) {
            /* Core reflection includes negative queries with the declaring type. */
            forEachRegistry(jniAccessible, target -> {
                if (target instanceof JVMCIRegistrationSupport.JNI jni) {
                    jni.registerNegativeFieldLookup(type, fieldName);
                }
            });
        } else {
            throw new NoSuchFieldException(fieldName);
        }
    }

    @Override
    public boolean registerAllMethodsWithName(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type, String methodName) {
        boolean found = false;
        for (ResolvedJavaMethod method : GuestClassQueries.methods(type, true)) {
            if (method.getName().equals(methodName)) {
                if (!queriedOnly) {
                    registerExecutables(condition, jniAccessible, method);
                }
                found = true;
            }
        }
        return found;
    }

    @Override
    public boolean registerAllConstructors(AccessCondition condition, boolean queriedOnly, boolean jniAccessible, ResolvedJavaType type) {
        ResolvedJavaMethod[] constructors = GuestClassQueries.constructors(type, true);
        if (!queriedOnly) {
            registerExecutables(condition, jniAccessible, constructors);
        }
        return constructors.length > 0;
    }

    @Override
    public void registerUnsafeAllocated(AccessCondition condition, ResolvedJavaType type) {
        JVMCIRegistrationSupport.forReflection().registerUnsafeAllocation(condition, false, type);
    }

    @Override
    public final void registerMethod(AccessCondition condition, boolean queriedOnly, ResolvedJavaType type, String methodName, List<ResolvedJavaType> methodParameterTypes, boolean jniAccessible)
                    throws NoSuchMethodException {
        if (queriedOnly) {
            return;
        }
        ResolvedJavaType[] parameters = methodParameterTypes.toArray(ResolvedJavaType[]::new);
        ResolvedJavaMethod method;
        try {
            method = GuestClassQueries.declaredMethod(type, methodName, parameters);
        } catch (LinkageError e) {
            /*
             * A signature on an unrelated non-public method may refer to a missing type.
             * The public query can still succeed, for example for a predefined class.
             */
            if (!(e instanceof NoClassDefFoundError || e instanceof GuestLinkageError error && GuestAccess.get().lookupType(NoClassDefFoundError.class).isInstance(error.getException()))) {
                throw e;
            }
            try {
                method = GuestClassQueries.lookupMethod(type, false, methodName, parameters);
            } catch (LinkageError ignored) {
                throw e;
            }
            if (method == null) {
                throw e;
            }
        }
        registerExecutableOrNegativeLookup(condition, type, methodName, parameters, method, jniAccessible);
    }

    @Override
    public final void registerConstructor(AccessCondition condition, boolean queriedOnly, ResolvedJavaType type, List<ResolvedJavaType> methodParameterTypes, boolean jniAccessible)
                    throws NoSuchMethodException {
        if (!queriedOnly) {
            ResolvedJavaType[] parameters = methodParameterTypes.toArray(ResolvedJavaType[]::new);
            registerExecutableOrNegativeLookup(condition, type, "<init>", parameters, GuestClassQueries.declaredConstructor(type, parameters), jniAccessible);
        }
    }

    private void registerExecutableOrNegativeLookup(AccessCondition condition, ResolvedJavaType type, String name, ResolvedJavaType[] parameters, ResolvedJavaMethod method, boolean jniAccessible)
                    throws NoSuchMethodException {
        if (method != null) {
            registerExecutables(condition, jniAccessible, method);
        } else if (throwMissingRegistrationErrors()) {
            forEachRegistry(jniAccessible, target -> {
                if (target instanceof JVMCIRegistrationSupport.JNI jni) {
                    jni.registerNegativeMethodLookup(type, name, parameters);
                }
            });
        } else {
            throw new NoSuchMethodException(type.toClassName() + "." + name);
        }
    }

    @Override
    public void registerAsSerializable(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public void registerAsJniAccessed(AccessCondition condition, ResolvedJavaType type) {
    }

    @Override
    public String getTypeName(ResolvedJavaType type) {
        return JVMCIReflectionUtil.getTypeName(type);
    }

    @Override
    public String getSimpleName(ResolvedJavaType type) {
        return type.toJavaName(false);
    }
}
