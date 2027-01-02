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
package com.oracle.svm.graal.hosted;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.graal.GraalCompilerSupport;
import com.oracle.svm.hosted.FeatureImpl.CompilationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.ameta.FieldValueInterceptionSupport;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.Fields;
import jdk.graal.compiler.core.gen.NodeMatchRules;
import jdk.graal.compiler.graph.Edges;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.lir.LIRInstruction;
import jdk.graal.compiler.lir.phases.LIRPhase;
import jdk.graal.compiler.phases.BasePhase;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Isolated counterpart to {@link FieldsOffsetsFeature}. The guest owns the introspection objects
 * and the builder owns the layout. Keep their association by guest object identity, since multiple
 * classes can share the same empty Fields instance.
 */
final class GuestGraalFields {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType node = guest.lookupType(Node.class);
    private final ResolvedJavaType instruction = guest.lookupType(LIRInstruction.class);
    private final ResolvedJavaType phase = guest.lookupType(BasePhase.class);
    private final ResolvedJavaType lirPhase = guest.lookupType(LIRPhase.class);
    private final ResolvedJavaType fields = guest.lookupType(Fields.class);
    private final ResolvedJavaType edges = guest.lookupType(Edges.class);
    private final ResolvedJavaMethod getCount = guest.lookupMethod(fields, "getCount");
    private final ResolvedJavaMethod getField = guest.lookupMethod(fields, "getField", int.class);
    private final ResolvedJavaMethod registerClass = guest.lookupMethod(guest.lookupType(GraalCompilerSupport.class), "registerGuestClass", Class.class);
    private final List<JavaConstant> introspections = new ArrayList<>();
    private final Map<JavaConstant, ResolvedJavaField[]> members = new HashMap<>();
    private final Map<JavaConstant, JavaConstant> offsets = new HashMap<>();
    private final Map<JavaConstant, JavaConstant> masks = new HashMap<>();

    void register(DuringSetupAccessImpl access) {
        GuestImageSingletonSupport.installRuntimeInstance(GraalCompilerSupport.class, GraalCompilerSupport.class);
        JavaConstant support = GuestImageSingletonSupport.lookup(GraalCompilerSupport.class);
        var interception = FieldValueInterceptionSupport.singleton();
        interception.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(fields, "offsets"), new LayoutValue(offsets));
        interception.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(edges, "iterationMask"), new LayoutValue(masks));
        access.getHostVM().registerTypeReachabilityListener((a, type) -> registerType((DuringAnalysisAccessImpl) a, type, support));
    }

    static void initializeCompiler(Iterable<Class<? extends NodeMatchRules>> rules) {
        GuestAccess guest = GuestAccess.get();
        var reflection = guest.getProviders().getConstantReflection();
        JavaConstant[] keys = StreamSupport.stream(rules.spliterator(), false).map(key -> reflection.asJavaClass(guest.lookupType(key))).toArray(JavaConstant[]::new);
        var initialize = guest.lookupMethod(guest.lookupType(GraalCompilerSupport.class), "initializeGuestCompiler", Class[].class);
        guest.invoke(initialize, GuestImageSingletonSupport.lookup(GraalCompilerSupport.class), guest.asArrayConstant(guest.elements.java_lang_Class, keys));
    }

    private void registerType(DuringAnalysisAccessImpl access, ResolvedJavaType type, JavaConstant support) {
        if (!type.isInstanceClass()) {
            return;
        }
        if (node.isAssignableFrom(type) && !node.equals(type)) {
            var analysisType = access.getUniverse().lookup(type);
            analysisType.registerInstantiatedCallback(_ -> access.registerAsUnsafeAllocated(analysisType, false));
        } else {
            boolean lir = instruction.isAssignableFrom(type) && !instruction.equals(type);
            boolean compilerPhase = RuntimeCompilation.isEnabled() && (phase.isAssignableFrom(type) || lirPhase.isAssignableFrom(type));
            if ((!lir && !compilerPhase) || Modifier.isAbstract(type.getModifiers())) {
                return;
            }
        }
        JavaConstant metadata = guest.invoke(registerClass, support, guest.getProviders().getConstantReflection().asJavaClass(type));
        if (!metadata.isNull()) {
            introspections.add(metadata);
            var metadataType = guest.getProviders().getMetaAccess().lookupJavaType(metadata);
            JavaConstant groups = guest.invoke(guest.lookupMethod(metadataType, "getAllFields"), metadata);
            guest.asGuestArrayElements(groups, fields).forEach(group -> members.computeIfAbsent(group, key -> registerFields(access, key)));
        }
        access.requireAnalysisIteration();
    }

    private ResolvedJavaField[] registerFields(DuringAnalysisAccessImpl access, JavaConstant group) {
        access.registerAsUsed(guest.getProviders().getMetaAccess().lookupJavaType(group));
        ResolvedJavaField[] result = new ResolvedJavaField[guest.invoke(getCount, group).asInt()];
        for (int i = 0; i < result.length; i++) {
            var field = access.getUniverse().lookup(guest.asResolvedJavaField(guest.invoke(getField, group, JavaConstant.forInt(i))));
            field.getType().registerAsReachable(field);
            access.registerAsUnsafeAccessed(field, "Graal field");
            result[i] = field;
        }
        return result;
    }

    void computeOffsets(CompilationAccessImpl access) {
        var computeMask = guest.lookupMethod(edges, "computeIterationMask", Edges.Type.class, int.class, long[].class);
        members.forEach((group, array) -> {
            long[] layout = new long[array.length];
            for (int i = 0; i < array.length; i++) {
                layout[i] = access.objectFieldOffset(array[i]);
            }
            JavaConstant value = guest.getSnippetReflection().forObject(layout);
            offsets.put(group, value);
            if (edges.isInstance(group)) {
                JavaConstant kind = JVMCIReflectionUtil.readInstanceField(group, edges, "type");
                JavaConstant count = JVMCIReflectionUtil.readInstanceField(group, edges, "directCount");
                masks.put(group, guest.invokeStatic(computeMask, kind, count, value));
            }
        });
    }

    void registerAsImmutable(CompilationAccessImpl access) {
        for (var metadata : introspections) {
            access.registerAsImmutable(metadata, (JavaConstant _) -> true);
        }
    }

    private record LayoutValue(Map<JavaConstant, JavaConstant> values) implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isReadyForCompilation();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            JavaConstant value = values.get(receiver);
            VMError.guarantee(value != null, "Unregistered Graal fields: %s", receiver);
            return value;
        }
    }
}
