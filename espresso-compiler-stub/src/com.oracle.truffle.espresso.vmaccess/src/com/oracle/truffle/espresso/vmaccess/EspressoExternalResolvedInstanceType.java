/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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
package com.oracle.truffle.espresso.vmaccess;

import static com.oracle.truffle.espresso.vmaccess.EspressoExternalVMAccess.throwHostException;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;

import com.oracle.truffle.espresso.jvmci.meta.AbstractEspressoResolvedArrayType;
import com.oracle.truffle.espresso.jvmci.meta.AbstractEspressoResolvedInstanceType;
import com.oracle.truffle.espresso.jvmci.meta.AbstractEspressoResolvedJavaField;
import com.oracle.truffle.espresso.jvmci.meta.AbstractEspressoResolvedJavaMethod;
import com.oracle.truffle.espresso.jvmci.meta.AbstractEspressoResolvedJavaRecordComponent;
import com.oracle.truffle.espresso.jvmci.meta.EspressoResolvedObjectType;

import jdk.vm.ci.common.JVMCIError;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.ResolvedJavaMethod;

final class EspressoExternalResolvedInstanceType extends AbstractEspressoResolvedInstanceType implements EspressoExternalVMAccess.Element {
    /**
     * Each VM has one wrapper per guest Klass, shared by lookups through mirrors, constant pools
     * and member declarations. Klass identity includes the defining loader. Keep this separate from
     * the cache keyed by java.lang.Class mirrors, which also handles array types.
     */
    static final class Cache {
        private final EspressoExternalVMAccess access;
        private final Map<Value, EspressoExternalResolvedInstanceType> types = new ConcurrentHashMap<>();

        Cache(EspressoExternalVMAccess access) {
            this.access = access;
        }

        EspressoExternalResolvedInstanceType get(Value klass) {
            if (!access.stableMetadata) {
                return new EspressoExternalResolvedInstanceType(access, klass);
            }
            EspressoExternalResolvedInstanceType cached = types.get(klass);
            if (cached != null) {
                return cached;
            }
            // Fetch flags from the guest outside the map lock.
            EspressoExternalResolvedInstanceType created = new EspressoExternalResolvedInstanceType(access, klass);
            EspressoExternalResolvedInstanceType existing = types.putIfAbsent(klass, created);
            return existing == null ? created : existing;
        }
    }

    private final EspressoExternalVMAccess access;
    /**
     * A handle to an espresso Klass.
     */
    private final Value metaObject;
    private final int flags;
    private final int hashCode;
    private EspressoExternalConstantPool constantPool;
    private volatile EspressoExternalResolvedJavaModule module;
    private volatile boolean linked;
    private volatile Set<EspressoExternalResolvedInstanceType> transitiveInterfaces;
    private volatile EspressoExternalResolvedJavaMethod[] declaredMethods;
    private volatile EspressoExternalResolvedJavaMethod[] declaredConstructors;
    private volatile String sourceFileName;

    private EspressoExternalResolvedInstanceType(EspressoExternalVMAccess access, Value metaObject) {
        JVMCIError.guarantee(metaObject.isMetaObject(), "metaObject must be a meta object: %s", metaObject);
        this.metaObject = metaObject;
        this.hashCode = metaObject.hashCode();
        this.flags = access.invokeJVMCIHelper("getFlags", metaObject).asInt();
        this.access = access;
    }

    EspressoExternalVMAccess getAccess() {
        return access;
    }

    EspressoExternalResolvedJavaModule getModule() {
        EspressoExternalResolvedJavaModule result = module;
        if (result == null) {
            result = access.lookupModule(this);
            module = result;
        }
        return result;
    }

    Value getMetaObject() {
        return metaObject;
    }

    @Override
    protected int getFlags() {
        return flags;
    }

    @Override
    protected EspressoExternalResolvedInstanceType[] getArrayInterfaces() {
        return access.getArrayInterfaces();
    }

    @Override
    protected boolean isAssignableFrom(AbstractEspressoResolvedInstanceType other) {
        EspressoExternalResolvedInstanceType source = (EspressoExternalResolvedInstanceType) other;
        if (source.access == access && access.stableMetadata) {
            if (this == source || this == getJavaLangObject()) {
                return true;
            }
            if (Modifier.isFinal(flags)) {
                return false;
            }
            if (isInterface()) {
                return source.getTransitiveInterfaces().contains(this);
            }
            // Reuse the cached guest superclass chain when checking fields during heap scans.
            for (AbstractEspressoResolvedInstanceType parent = source.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
                if (parent == this) {
                    return true;
                }
            }
            return false;
        }
        return access.invokeJVMCIHelper("isAssignableFrom", metaObject, source.metaObject).asBoolean();
    }

    private Set<EspressoExternalResolvedInstanceType> getTransitiveInterfaces() {
        Set<EspressoExternalResolvedInstanceType> result = transitiveInterfaces;
        if (result == null) {
            Value value = access.invokeJVMCIHelper("getTransitiveInterfaces", metaObject);
            EspressoExternalResolvedInstanceType[] interfaces = translateInstanceTypeArray(value);
            result = interfaces == null ? Set.of() : Set.of(interfaces);
            transitiveInterfaces = result;
        }
        return result;
    }

    @Override
    protected EspressoExternalResolvedInstanceType getJavaLangObject() {
        return access.getJavaLangObject();
    }

    @Override
    protected EspressoExternalResolvedInstanceType getSuperclass0() {
        Value value = metaObject.getMember("super");
        return access.instanceTypes.get(value);
    }

    @Override
    protected EspressoExternalResolvedInstanceType[] getInterfaces0() {
        Value value = access.invokeJVMCIHelper("getInterfaces", getMetaObject());
        return translateInstanceTypeArray(value);
    }

    @Override
    protected AbstractEspressoResolvedJavaRecordComponent[] getRecordComponents0() {
        Value value = access.invokeJVMCIHelper("getRecordComponents", getMetaObject());
        if (value.isNull()) {
            return null;
        }
        int size = Math.toIntExact(value.getArraySize());
        EspressoExternalResolvedJavaRecordComponent[] result = new EspressoExternalResolvedJavaRecordComponent[size];
        for (int i = 0; i < size; i++) {
            result[i] = new EspressoExternalResolvedJavaRecordComponent(this, i, value.getArrayElement(i));
        }
        return result;
    }

    private EspressoExternalResolvedInstanceType[] translateInstanceTypeArray(Value value) {
        if (value.isNull()) {
            return null;
        }
        int size = Math.toIntExact(value.getArraySize());
        EspressoExternalResolvedInstanceType[] result = new EspressoExternalResolvedInstanceType[size];
        for (int i = 0; i < size; i++) {
            result[i] = access.instanceTypes.get(value.getArrayElement(i));
        }
        return result;
    }

    @Override
    protected EspressoExternalResolvedInstanceType espressoSingleImplementor() {
        Value result = access.invokeJVMCIHelper("espressoSingleImplementor", getMetaObject());
        if (result.isNull()) {
            return null;
        }
        return access.instanceTypes.get(result);
    }

    @Override
    protected boolean isLeafClass() {
        return access.invokeJVMCIHelper("isLeafClass", getMetaObject()).asBoolean();
    }

    @Override
    protected String getName0() {
        return access.invokeJVMCIHelper("getName", getMetaObject()).asString();
    }

    @Override
    protected boolean hasSameClassLoader(AbstractEspressoResolvedInstanceType otherMirror) {
        return access.invokeJVMCIHelper("hasSameClassLoader", getMetaObject(), ((EspressoExternalResolvedInstanceType) otherMirror).getMetaObject()).asBoolean();
    }

    @Override
    protected EspressoExternalResolvedJavaMethod resolveMethod0(AbstractEspressoResolvedJavaMethod method, AbstractEspressoResolvedInstanceType callerType) {
        EspressoExternalResolvedJavaMethod espressoMethod = (EspressoExternalResolvedJavaMethod) method;
        EspressoExternalResolvedInstanceType espressoCallerType = (EspressoExternalResolvedInstanceType) callerType;
        Value result = access.invokeJVMCIHelper("resolveMethod", getMetaObject(), espressoMethod.getMirror(), espressoCallerType.getMetaObject());
        if (result.isNull()) {
            return null;
        }
        return new EspressoExternalResolvedJavaMethod(result, access);
    }

    @Override
    protected AbstractEspressoResolvedJavaField[] getStaticFields0() {
        Value value = access.invokeJVMCIHelper("getStaticFields", metaObject);
        return translateFieldArray(value);
    }

    @Override
    protected AbstractEspressoResolvedJavaField[] getInstanceFields0() {
        Value value = access.invokeJVMCIHelper("getInstanceFields", metaObject);
        return translateFieldArray(value);
    }

    private EspressoExternalResolvedJavaField[] translateFieldArray(Value value) {
        int size = Math.toIntExact(value.getArraySize());
        EspressoExternalResolvedJavaField[] result = new EspressoExternalResolvedJavaField[size];
        for (int i = 0; i < size; i++) {
            Value fieldMirror = value.getArrayElement(i);
            result[i] = new EspressoExternalResolvedJavaField(this, fieldMirror, null);
        }
        return result;
    }

    @Override
    protected EspressoExternalResolvedJavaMethod[] getDeclaredConstructors0() {
        EspressoExternalResolvedJavaMethod[] result = declaredConstructors;
        if (result == null) {
            result = translateDeclaredMethodArray(access.invokeJVMCIHelper("getDeclaredConstructors", getMetaObject()));
            if (access.stableMetadata) {
                declaredConstructors = result;
            }
        }
        return result.clone();
    }

    @Override
    protected EspressoExternalResolvedJavaMethod[] getDeclaredMethods0() {
        EspressoExternalResolvedJavaMethod[] result = declaredMethods;
        if (result == null) {
            result = translateDeclaredMethodArray(access.invokeJVMCIHelper("getDeclaredMethods", getMetaObject()));
            if (access.stableMetadata) {
                declaredMethods = result;
            }
        }
        return result.clone();
    }

    @Override
    protected EspressoExternalResolvedJavaMethod[] getAllMethods0() {
        Value value = access.invokeJVMCIHelper("getAllMethods", getMetaObject());
        return translateMethodArray(value);
    }

    private EspressoExternalResolvedJavaMethod[] translateDeclaredMethodArray(Value value) {
        if (value.isNull()) {
            return EspressoExternalResolvedJavaMethod.EMPTY_ARRAY;
        }
        int size = Math.toIntExact(value.getArraySize());
        EspressoExternalResolvedJavaMethod[] result = new EspressoExternalResolvedJavaMethod[size];
        for (int i = 0; i < size; i++) {
            assert value.getArrayElement(i).getMember("holder").equals(getMetaObject());
            result[i] = new EspressoExternalResolvedJavaMethod(this, value.getArrayElement(i), null);
        }
        return result;
    }

    private EspressoExternalResolvedJavaMethod[] translateMethodArray(Value value) {
        if (value.isNull()) {
            return EspressoExternalResolvedJavaMethod.EMPTY_ARRAY;
        }
        int size = Math.toIntExact(value.getArraySize());
        EspressoExternalResolvedJavaMethod[] result = new EspressoExternalResolvedJavaMethod[size];
        for (int i = 0; i < size; i++) {
            Value methodMeta = value.getArrayElement(i);
            EspressoExternalResolvedInstanceType methodHolder;
            Value methodHolderMeta = methodMeta.getMember("holder");
            if (metaObject.equals(methodHolderMeta)) {
                methodHolder = this;
            } else {
                methodHolder = getAccess().instanceTypes.get(methodHolderMeta);
            }
            result[i] = new EspressoExternalResolvedJavaMethod(methodHolder, methodMeta, null);
        }
        return result;
    }

    @Override
    protected JavaType lookupType(String typeName, AbstractEspressoResolvedInstanceType accessingType, boolean resolve) {
        return access.lookupType(typeName, accessingType, resolve);
    }

    @Override
    public EspressoExternalConstantPool getConstantPool() {
        if (constantPool == null) {
            constantPool = new EspressoExternalConstantPool(this);
        }
        return constantPool;
    }

    @Override
    protected boolean equals0(AbstractEspressoResolvedInstanceType that) {
        if (that instanceof EspressoExternalResolvedInstanceType other && other.access == access) {
            return access.stableMetadata ? this == other : metaObject.equals(other.metaObject);
        }
        return false;
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    @Override
    protected Class<?> getMirror0() {
        throw JVMCIError.shouldNotReachHere("Mirrors cannot be accessed for external JVMCI");
    }

    @Override
    protected AbstractEspressoResolvedArrayType getArrayClass0() {
        return new EspressoExternalResolvedArrayType(this, 1, this, access);
    }

    @Override
    public boolean isInitialized() {
        return access.invokeJVMCIHelper("isInitialized", getMetaObject()).asBoolean();
    }

    @Override
    public void initialize() {
        access.invokeJVMCIHelper("initialize", metaObject);
    }

    @Override
    public boolean isLinked() {
        // A negative answer may change as analysis links more classes.
        if (!linked && access.invokeJVMCIHelper("isLinked", getMetaObject()).asBoolean()) {
            linked = true;
        }
        return linked;
    }

    @Override
    public void link() {
        try {
            access.linkInGuest(this);
        } catch (PolyglotException e) {
            throw throwHostException(e);
        }
    }

    @Override
    public boolean declaresDefaultMethods() {
        return access.invokeJVMCIHelper("declaresDefaultMethods", getMetaObject()).asBoolean();
    }

    @Override
    public List<? extends JavaType> getPermittedSubclasses() {
        Value permittedSubclasses = access.invokeJVMCIHelper("getPermittedSubclasses", getMetaObject());
        if (permittedSubclasses.isNull()) {
            return null;
        }
        return Collections.unmodifiableList(Arrays.asList(translateInstanceTypeArray(permittedSubclasses)));
    }

    @Override
    public boolean isRecord() {
        return access.invokeJVMCIHelper("isRecord", getMetaObject()).asBoolean();
    }

    @Override
    public boolean hasDefaultMethods() {
        return access.invokeJVMCIHelper("hasDefaultMethods", getMetaObject()).asBoolean();
    }

    @Override
    public String getSourceFileName() {
        String result = sourceFileName;
        if (result == null) {
            Value sourceFile = access.invokeJVMCIHelper("getSourceFileName", getMetaObject());
            result = sourceFile.isNull() ? null : sourceFile.asString();
            if (access.stableMetadata) {
                sourceFileName = result;
            }
        }
        return result;
    }

    private boolean isLocalOrAnonymousClass() {
        // JVM Spec 4.7.7: A class must have an EnclosingMethod
        // attribute if and only if it is a local class or an
        // anonymous class.
        return access.invokeJVMCIHelper("hasEnclosingMethodInfo", metaObject).asBoolean();
    }

    @Override
    public boolean isLocal() {
        return isLocalOrAnonymousClass() &&
                        (isArray() || access.invokeJVMCIHelper("hasSimpleBinaryName", metaObject).asBoolean());
    }

    @Override
    public boolean isMember() {
        if (isLocalOrAnonymousClass()) {
            return false;
        }
        return !access.invokeJVMCIHelper("getEnclosingType", getMetaObject()).isNull();
    }

    @Override
    public AbstractEspressoResolvedInstanceType[] getDeclaredTypes() {
        Value declaredTypes = access.invokeJVMCIHelper("getDeclaredTypes", getMetaObject());
        EspressoExternalResolvedInstanceType[] result = translateInstanceTypeArray(declaredTypes);
        if (result == null) {
            return NO_INSTANCE_TYPES;
        }
        return result;
    }

    @Override
    public EspressoExternalResolvedInstanceType getEnclosingType() {
        Value value = access.invokeJVMCIHelper("getEnclosingType", getMetaObject());
        if (value.isNull()) {
            return null;
        }
        return access.instanceTypes.get(value);
    }

    @Override
    public ResolvedJavaMethod getEnclosingMethod() {
        try {
            Value mirror = getMetaObject().getMember("class");
            Value executable = mirror.invokeMember("getEnclosingMethod");
            if (executable.isNull()) {
                executable = mirror.invokeMember("getEnclosingConstructor");
            }
            return executable.isNull() ? null : EspressoExternalConstantReflectionProvider.methodAsJavaResolvedMethod(executable, access);
        } catch (PolyglotException e) {
            throw throwHostException(e);
        }
    }

    @Override
    public ResolvedJavaMethod getClassInitializer() {
        Value value = access.invokeJVMCIHelper("getClassInitializer", getMetaObject());
        if (value.isNull()) {
            return null;
        }
        return new EspressoExternalResolvedJavaMethod(this, value, null);
    }

    @Override
    protected byte[] getRawAnnotationBytes(int category) {
        return access.getRawAnnotationBytes(getMetaObject(), category);
    }

    @Override
    protected int getVtableLength() {
        return access.invokeJVMCIHelper("getVTableLength", getMetaObject()).asInt();
    }

    @Override
    protected EspressoResolvedObjectType getObjectType(JavaConstant obj) {
        return ((EspressoExternalObjectConstant) obj).getType();
    }
}
