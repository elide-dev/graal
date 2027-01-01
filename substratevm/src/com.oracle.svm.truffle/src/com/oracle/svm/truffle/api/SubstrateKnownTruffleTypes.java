/*
 * Copyright (c) 2019, 2022, Oracle and/or its affiliates. All rights reserved.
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

import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.truffle.compiler.TruffleCompilerRuntime;

import jdk.graal.compiler.truffle.KnownTruffleTypes;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.MetaUtil;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

// Hosted lookup only. The compiler retains the metadata for the types of its own layer.
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
public final class SubstrateKnownTruffleTypes extends KnownTruffleTypes {

    public final ResolvedJavaType weakReference = lookupType(WeakReference.class);
    public final ResolvedJavaType softReference = lookupType(SoftReference.class);

    public SubstrateKnownTruffleTypes(TruffleCompilerRuntime runtime, MetaAccessProvider metaAccess, ConstantReflectionProvider constantReflection) {
        super(runtime, metaAccess, constantReflection);
    }

    /** Look up application types without initializing or consulting the builder's Truffle runtime. */
    public SubstrateKnownTruffleTypes(AnalysisMetaAccess metaAccess, ConstantReflectionProvider constantReflection) {
        super(new Capture(), metaAccess, constantReflection);
    }

    SubstrateKnownTruffleTypes(MetaAccessProvider metaAccess, ConstantReflectionProvider constantReflection, ResolvedJavaType[] types,
                    ResolvedJavaField[] fields, ResolvedJavaMethod[] methods, JavaKind[] frameKinds, ResolvedJavaField jfrTracing, JavaConstant anyLocation) {
        super(new Prebound(types, fields, methods, anyLocation), metaAccess, constantReflection, frameKinds, jfrTracing);
    }

    @Override
    public JavaConstant getUnsafeAccessAnyLocation(ConstantReflectionProvider reflection) {
        return typeResolver instanceof Prebound bound ? bound.anyLocation() : super.getUnsafeAccessAnyLocation(reflection);
    }

    @Override
    protected void onTypeLookup(ResolvedJavaType type) {
        if (type != null && !(typeResolver instanceof Prebound)) {
            ((AnalysisType) type).registerAsReachable("known Truffle type");
        }
        super.onTypeLookup(type);
    }

    public Capture capture() {
        return (Capture) typeResolver;
    }

    /** Capture actual lookups instead of reflecting over all fields of a compiled builder. */
    public static final class Capture implements TypeResolver {
        private final Set<ResolvedJavaType> types = new LinkedHashSet<>();
        private final LinkedHashSet<ResolvedJavaField> fields = new LinkedHashSet<>();
        private final Set<ResolvedJavaMethod> methods = new LinkedHashSet<>();

        @Override
        public ResolvedJavaType resolve(MetaAccessProvider metaAccess, String name, boolean required) {
            ResolvedJavaType type = GuestAccess.get().lookupType(name);
            VMError.guarantee(type != null || !required, "Missing required Truffle type in the guest: %s", name);
            return type == null ? null : ((AnalysisMetaAccess) metaAccess).getUniverse().lookup(type);
        }

        @Override
        public void onTypeLookup(ResolvedJavaType type) {
            if (type != null) {
                types.add(type);
            }
        }

        @Override
        public void onFieldLookup(ResolvedJavaField field) {
            // A later lookup of all instance fields must preserve the declaring type's order.
            fields.addLast(field);
        }

        @Override
        public void onMethodLookup(ResolvedJavaMethod method) {
            methods.add(method);
        }

        public Set<ResolvedJavaType> types() {
            return types;
        }

        public Set<ResolvedJavaField> fields() {
            return fields;
        }

        public Set<ResolvedJavaMethod> methods() {
            return methods;
        }
    }

    /**
     * The guest has runtime metadata, which cannot enumerate declared methods or static fields.
     * Reuse the normal known-types constructor with precisely the definitions found by analysis.
     */
    private record Prebound(ResolvedJavaType[] types, ResolvedJavaField[] fields, ResolvedJavaMethod[] methods, JavaConstant anyLocation) implements TypeResolver {
        @Override
        public ResolvedJavaType resolve(MetaAccessProvider metaAccess, String name, boolean required) {
            return resolveDescriptor(MetaUtil.toInternalName(name), required);
        }

        @Override
        public ResolvedJavaType resolve(MetaAccessProvider metaAccess, Class<?> type) {
            return resolveDescriptor(type.descriptorString(), true);
        }

        private ResolvedJavaType resolveDescriptor(String descriptor, boolean required) {
            for (ResolvedJavaType type : types) {
                if (descriptor.equals(type.getName())) {
                    return type;
                }
            }
            VMError.guarantee(!required, "Missing prebound Truffle type %s", descriptor);
            return null;
        }

        @Override
        public ResolvedJavaField[] fields(ResolvedJavaType type, boolean isStatic) {
            return Arrays.stream(fields).filter(field -> field.getDeclaringClass().equals(type) && field.isStatic() == isStatic).toArray(ResolvedJavaField[]::new);
        }

        @Override
        public ResolvedJavaMethod[] methods(ResolvedJavaType type) {
            return Arrays.stream(methods).filter(method -> method.getDeclaringClass().equals(type)).toArray(ResolvedJavaMethod[]::new);
        }
    }
}
