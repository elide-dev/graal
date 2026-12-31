/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.interpreter.metadata;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateMetadata;
import com.oracle.svm.core.hub.registry.SymbolsSupport;
import com.oracle.svm.espresso.classfile.descriptors.ByteSequence;
import com.oracle.svm.espresso.classfile.descriptors.Signature;
import com.oracle.svm.espresso.classfile.descriptors.Symbol;
import com.oracle.svm.interpreter.metadata.serialization.VisibleForSerialization;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.UnresolvedJavaType;

/**
 * Unresolved signature that doesn't contain any resolved type references, except for primitive
 * types. Primitive types are always and can only be resolved types.
 */
public final class InterpreterUnresolvedSignature implements jdk.vm.ci.meta.Signature, SubstrateMetadata {

    private final Symbol<Signature> symbol;
    private final JavaType returnType;
    private final JavaType[] parameterTypes;
    private final JavaKind returnKind;
    private final JavaKind[] parameterKinds;
    private final int parameterSlotCount;

    @Platforms(Platform.HOSTED_ONLY.class) private jdk.vm.ci.meta.Signature originalSignature;

    private static boolean primitiveOrUnresolved(JavaType... types) {
        for (JavaType type : types) {
            if (!(type instanceof InterpreterResolvedPrimitiveType || type instanceof UnresolvedJavaType)) {
                return false;
            }
        }
        return true;
    }

    private InterpreterUnresolvedSignature(Symbol<Signature> symbol, JavaType returnType, JavaType[] parameterTypes, JavaKind[] parameterKinds) {
        assert primitiveOrUnresolved(returnType);
        assert parameterTypes.getClass() == JavaType[].class;
        assert primitiveOrUnresolved(parameterTypes);
        this.symbol = MetadataUtil.requireNonNull(symbol);
        this.returnType = returnType;
        this.parameterTypes = parameterTypes;
        this.returnKind = returnType.getJavaKind();
        this.parameterKinds = parameterKinds;
        this.parameterSlotCount = computeParameterSlotCount(parameterKinds);
    }

    /**
     * Distinct descriptors often use the same sequence of argument kinds. Share those immutable
     * arrays within one image build. Runtime-loaded signatures have no dependency on this cache.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static final class Builder {
        private final ConcurrentHashMap<List<JavaKind>, JavaKind[]> kinds = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, InterpreterUnresolvedSignature> guestSignatures = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<UnresolvedJavaType, UnresolvedJavaType> guestTypes = new ConcurrentHashMap<>();

        private JavaKind[] shareKinds(JavaKind[] computed) {
            return kinds.computeIfAbsent(Arrays.asList(computed), _ -> computed);
        }

        /* The isolated guest cannot consult BuildTimeInterpreterUniverse's JVMCI type cache. */
        InterpreterUnresolvedSignature guestSignature(String descriptor) {
            return guestSignatures.computeIfAbsent(descriptor, key -> {
                InterpreterUnresolvedSignature parsed = fromDescriptor(key);
                JavaType[] parameters = new JavaType[parsed.parameterTypes.length];
                for (int i = 0; i < parameters.length; i++) {
                    parameters[i] = shareType(parsed.parameterTypes[i]);
                }
                return new InterpreterUnresolvedSignature(parsed.symbol, shareType(parsed.returnType), parameters, shareKinds(parsed.parameterKinds));
            });
        }

        private JavaType shareType(JavaType type) {
            return type instanceof UnresolvedJavaType unresolved ? guestTypes.computeIfAbsent(unresolved, key -> key) : type;
        }

        public InterpreterUnresolvedSignature create(jdk.vm.ci.meta.Signature originalSignature, JavaType returnType, JavaType[] parameterTypes) {
            JavaKind[] shared = shareKinds(computeParameterKinds(parameterTypes));
            InterpreterUnresolvedSignature result = new InterpreterUnresolvedSignature(toSymbol(returnType, parameterTypes), returnType, parameterTypes, shared);
            result.originalSignature = originalSignature;
            return result;
        }
    }

    /** Resolve symbols locally from the descriptor without consulting builder-side JVMCI utilities. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static InterpreterUnresolvedSignature fromDescriptor(String descriptor) {
        return CremaMethodAccess.toJVMCI(SymbolsSupport.getSignatures().getOrCreateValidSignature(descriptor), SymbolsSupport.getTypes());
    }

    @VisibleForSerialization
    public static InterpreterUnresolvedSignature create(JavaType returnType, JavaType[] parameterTypes) {
        return create(toSymbol(returnType, parameterTypes), returnType, parameterTypes);
    }

    static InterpreterUnresolvedSignature create(Symbol<Signature> symbol, JavaType returnType, JavaType[] parameterTypes) {
        return new InterpreterUnresolvedSignature(symbol, returnType, parameterTypes, computeParameterKinds(parameterTypes));
    }

    @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    Symbol<Signature> getSymbol() {
        return symbol;
    }

    private static Symbol<Signature> toSymbol(JavaType returnType, JavaType[] parameterTypes) {
        // Normalize hidden classes and SVM stable proxy names once per descriptor.
        StringBuilder descriptor = new StringBuilder("(");
        for (JavaType parameterType : parameterTypes) {
            descriptor.append(JVMCIReflectionUtil.getTypeDescriptor(parameterType).replace('.', '+'));
        }
        descriptor.append(')').append(JVMCIReflectionUtil.getTypeDescriptor(returnType).replace('.', '+'));
        return SymbolsSupport.getSignatures().getOrCreateValidSignature(ByteSequence.create(descriptor.toString()));
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public jdk.vm.ci.meta.Signature getOriginalSignature() {
        return originalSignature;
    }

    @Override
    public int getParameterCount(boolean receiver) {
        int count = parameterTypes.length;
        if (receiver) {
            ++count;
        }
        return count;
    }

    public int slotsForParameters(boolean receiver) {
        return receiver ? parameterSlotCount + 1 : parameterSlotCount;
    }

    private static JavaKind[] computeParameterKinds(JavaType[] parameterTypes) {
        JavaKind[] kinds = new JavaKind[parameterTypes.length];
        for (int i = 0; i < parameterTypes.length; i++) {
            kinds[i] = parameterTypes[i].getJavaKind();
        }
        return kinds;
    }

    private static int computeParameterSlotCount(JavaKind[] parameterKinds) {
        int slots = 0;
        for (JavaKind parameterKind : parameterKinds) {
            slots += parameterKind.getSlotCount();
        }
        return slots;
    }

    @Override
    public JavaKind getParameterKind(int index) {
        return parameterKinds[index];
    }

    @Override
    public JavaKind getReturnKind() {
        return returnKind;
    }

    @Override
    public JavaType getParameterType(int index, ResolvedJavaType accessingClass) {
        return parameterTypes[index];
    }

    @Override
    public JavaType getReturnType(ResolvedJavaType accessingClass) {
        return returnType;
    }

    @Override
    public String toString() {
        return "InterpreterUnresolvedSignature<" + toMethodDescriptor() + ">";
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other instanceof InterpreterUnresolvedSignature that) {
            return returnType.equals(that.returnType) && MetadataUtil.arrayEquals(parameterTypes, that.parameterTypes);
        } else {
            return false;
        }
    }

    @Override
    public int hashCode() {
        int result = MetadataUtil.hashCode(returnType);
        result = 31 * result + MetadataUtil.arrayHashCode(parameterTypes);
        return result;
    }
}
