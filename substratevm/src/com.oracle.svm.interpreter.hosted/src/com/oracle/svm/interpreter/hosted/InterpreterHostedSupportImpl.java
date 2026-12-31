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

import static com.oracle.svm.interpreter.InterpreterSupportImpl.BYTECODE_HANDLER_BCI_LOCAL;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.constraints.UnsupportedPlatformException;
import com.oracle.graal.pointsto.infrastructure.WrappedJavaMethod;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.code.FrameInfoEncoder;
import com.oracle.svm.core.interpreter.InterpreterHostedSupport;
import com.oracle.svm.core.jni.CallVariant;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.guest.staging.meta.MethodRefHolder;
import com.oracle.svm.hosted.SubstrateBytecodeHandlerStub;
import com.oracle.svm.hosted.substitute.DeletedElementException;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.interpreter.Interpreter;
import com.oracle.svm.interpreter.InterpreterSupportImpl;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.interpreter.InterpreterOptions;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaField;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaType;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@InternalVMMethod
@Platforms(Platform.HOSTED_ONLY.class)
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
final class InterpreterHostedSupportImpl implements InterpreterHostedSupport {
    private final CremaSubstitutions cremaSubstitutions = new CremaSubstitutions();

    private final FrameInfoEncoder.ValueRetentionPolicy bytecodeHandlerValueRetentionPolicy = new FrameInfoEncoder.ValueRetentionPolicy() {
        @Override
        public boolean retainLocalValue(ResolvedJavaMethod method, ResolvedJavaMethod caller, int localIndex) {
            /* Stack walking consumes the BCI in the stub or its immediate inlined Java handler. */
            return localIndex == BYTECODE_HANDLER_BCI_LOCAL &&
                            (isInterpreterBytecodeHandlerStub(method) || (caller != null && isInterpreterBytecodeHandlerStub(caller)));
        }

        @Override
        public boolean retainStackOperand(ResolvedJavaMethod method, ResolvedJavaMethod caller, int stackIndex) {
            return false;
        }
    };

    private final ResolvedJavaType interpreterRootType = GuestAccess.get().lookupType(Interpreter.Root.class);
    private final GuestInterpreterMetadata guestMetadata = GuestAccess.get().isFullyIsolated() ? new GuestInterpreterMetadata(cremaSubstitutions) : null;

    static InterpreterHostedSupportImpl singleton() {
        return (InterpreterHostedSupportImpl) InterpreterHostedSupport.singleton();
    }

    private record UpcallKey(CallVariant variant, boolean nonVirtual) {
    }

    /* Populated before analysis and read by the compiler. No pointer is needed in the image heap. */
    private final Map<UpcallKey, AnalysisMethod> upcallWrappers = new HashMap<>();

    void registerJNIUpcallWrapper(CallVariant variant, boolean nonVirtual, AnalysisMethod method) {
        VMError.guarantee(upcallWrappers.putIfAbsent(new UpcallKey(variant, nonVirtual), method) == null, "Duplicate interpreter JNI wrapper");
    }

    @Override
    public AnalysisMethod getJNIUpcallWrapper(CallVariant variant, boolean nonVirtual) {
        AnalysisMethod method = upcallWrappers.get(new UpcallKey(variant, nonVirtual));
        VMError.guarantee(method != null, "Missing interpreter JNI wrapper");
        return method;
    }

    GuestInterpreterMetadata guestMetadata() {
        return guestMetadata;
    }

    boolean hasType(AnalysisType type) {
        return !GuestAccess.get().isFullyIsolated() ? BuildTimeInterpreterUniverse.singleton().getType(type) != null : guestMetadata.hasType(type);
    }

    boolean hasMethod(AnalysisMethod method) {
        return !GuestAccess.get().isFullyIsolated() ? BuildTimeInterpreterUniverse.singleton().getMethod(method) != null : guestMetadata.hasMethod(method);
    }

    @Override
    public InterpreterMetadata createInterpreterType(ResolvedJavaType type) {
        AnalysisType analysisType = (AnalysisType) type;
        List<AnalysisMethod> methods = new ArrayList<>();
        List<AnalysisField> fields = new ArrayList<>();
        if (!analysisType.isPrimitive()) {
            AnalysisUniverse universe = analysisType.getUniverse();
            for (ResolvedJavaMethod method : analysisType.getWrapped().getDeclaredMethods(false)) {
                addSupportedMethod(universe, methods, method);
            }
            for (ResolvedJavaMethod constructor : analysisType.getWrapped().getDeclaredConstructors(false)) {
                addSupportedMethod(universe, methods, constructor);
            }
            addSupportedFields(universe, analysisType.getWrapped().getInstanceFields(false), fields);
            addSupportedFields(universe, analysisType.getWrapped().getStaticFields(), fields);
        }
        if (GuestAccess.get().isFullyIsolated()) {
            return guestMetadata.create(analysisType, methods, fields);
        }
        var reflection = GuestAccess.get().getSnippetReflection();
        BuildTimeInterpreterUniverse universe = BuildTimeInterpreterUniverse.singleton();
        InterpreterResolvedJavaType interpreterType = universe.getOrCreateType(analysisType);
        if (analysisType.isPrimitive()) {
            return new InterpreterMetadata(reflection.forObject(interpreterType), JavaConstant.NULL_POINTER);
        }
        InterpreterResolvedObjectType objectType = (InterpreterResolvedObjectType) interpreterType;
        ResolvedJavaMethod[] declaredMethods = objectType.getAllDeclaredMethods();
        assert declaredMethods == null || declaredMethods == InterpreterResolvedJavaMethod.EMPTY_ARRAY : "should only be set once";

        objectType.setDeclaredMethods(methods.stream().map(method -> createMethod(universe, method)).toArray(InterpreterResolvedJavaMethod[]::new));
        objectType.setDeclaredFields(fields.stream().map(universe::getOrCreateField).toArray(InterpreterResolvedJavaField[]::new));
        return new InterpreterMetadata(reflection.forObject(interpreterType), reflection.forObject(objectType.getAllDeclaredMethods()));
    }

    private static void addSupportedMethod(AnalysisUniverse analysisUniverse, List<AnalysisMethod> methods, ResolvedJavaMethod wrappedMethod) {
        if (!analysisUniverse.hostVM().platformSupported(wrappedMethod)) {
            /* ignore e.g. hosted methods */
            return;
        }

        AnalysisMethod analysisMethod;
        try {
            analysisMethod = analysisUniverse.lookup(wrappedMethod);
        } catch (DeletedElementException e) {
            /* deleted via substitution */
            return;
        } catch (UnsupportedPlatformException e) {
            /* Method has hosted type in signature */
            return;
        }
        methods.add(analysisMethod);
    }

    private InterpreterResolvedJavaMethod createMethod(BuildTimeInterpreterUniverse universe, AnalysisMethod analysisMethod) {
        InterpreterResolvedJavaMethod method = universe.getOrCreateMethod(analysisMethod, shouldRetainMethodCode(analysisMethod));
        MethodRefHolder stub = cremaSubstitutions.entryPointStub(analysisMethod);
        if (stub != null) {
            method.setNativeEntryPoint(stub);
        } else {
            method.setNativeEntryPoint(InterpreterResolvedJavaMethod.createMethodRef(analysisMethod));
        }
        return method;
    }

    static boolean shouldRetainMethodCode(AnalysisMethod analysisMethod) {
        /*
         * AOT methods normally should not retain bytecodes: they increase image heap size and are
         * usually unusable at runtime because constant-pool accesses cannot be resolved against a
         * proper runtime constant pool.
         *
         * Keep bytecodes for java.lang.Object::<init> as a temporary exception. Its body is
         * effectively just a ret instruction, and Ristretto currently relies on that behavior.
         */
        return analysisMethod.isConstructor() && analysisMethod.getDeclaringClass().toJavaName().equals(Object.class.getName());
    }

    private static void addSupportedFields(AnalysisUniverse analysisUniverse, ResolvedJavaField[] declaredFields, List<AnalysisField> fields) {
        for (ResolvedJavaField wrappedField : declaredFields) {
            if (wrappedField.isInternal()) {
                /* ignore internal fields */
                continue;
            }
            if (!analysisUniverse.hostVM().platformSupported(wrappedField)) {
                /* ignore e.g. hosted fields */
                continue;
            }
            if (wrappedField.getType() instanceof ResolvedJavaType resolvedFieldType && !analysisUniverse.hostVM().platformSupported(resolvedFieldType)) {
                /* ignore fields with unsupported types */
                continue;
            }
            AnalysisField analysisField;
            try {
                analysisField = analysisUniverse.lookup(wrappedField);
            } catch (DeletedElementException e) {
                /* deleted */
                continue;
            }
            fields.add(analysisField);
        }
    }

    @Override
    public void buildMethodIdMapping(ResolvedJavaMethod[] encodedMethods) {
        if (!InterpreterOptions.DebuggerWithInterpreter.getValue()) {
            return;
        }
        assert encodedMethods[0] == null;
        for (int i = 1; i < encodedMethods.length; i++) {
            ResolvedJavaMethod method = encodedMethods[i];
            if (method == null) {
                continue;
            }
            /*
             * With runtime compilation, the encoded methods also contain other method variants,
             * e.g., deoptimization targets. They share the bytecode of the original method, so they
             * map to its interpreter method. The original method takes precedence for the id.
             */
            boolean isOriginal = !(method instanceof MethodVariant variant) || variant.isOriginalMethod();
            ResolvedJavaMethod originalMethod = isOriginal ? method : (ResolvedJavaMethod) ((MethodVariant) method).getMethodVariant(MethodVariant.ORIGINAL_METHOD);
            InterpreterResolvedJavaMethod interpreterMethod = originalMethod == null ? null : BuildTimeInterpreterUniverse.singleton().getMethod(originalMethod);
            if (interpreterMethod == null) {
                VMError.guarantee(!isOriginal, "No interpreter method for %s", method);
                continue;
            }
            if (isOriginal || interpreterMethod.getMethodId() == 0) {
                interpreterMethod.setMethodId(i);
            }
        }
    }

    @Override
    public boolean isInterpreterBytecodeHandlerStub(ResolvedJavaMethod method) {
        ResolvedJavaMethod unwrapped = method;
        while (unwrapped instanceof WrappedJavaMethod wrapped) {
            unwrapped = wrapped.getWrapped();
        }
        return unwrapped instanceof SubstrateBytecodeHandlerStub stub && !stub.isDefaultStub() &&
                        interpreterRootType.equals(OriginalClassProvider.getOriginalType(stub.getDeclaringClass()));
    }

    @Override
    public boolean isInterpreterBytecodeRoot(ResolvedJavaMethod method) {
        return InterpreterSupportImpl.BYTECODE_ROOT_METHOD_NAME.equals(method.getName()) && interpreterRootType.equals(OriginalClassProvider.getOriginalType(method.getDeclaringClass()));
    }

    @Override
    public FrameInfoEncoder.ValueRetentionPolicy getBytecodeHandlerValueRetentionPolicy() {
        return bytecodeHandlerValueRetentionPolicy;
    }
}
