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
package com.oracle.svm.graal.hosted.runtimecompilation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.BarrieredAccess;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.genscavenge.graal.SubstrateCardTableBarrierSet;
import com.oracle.svm.core.graal.code.PatchConsumerFactory.NativePatchConsumerFactory;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.meta.GuestRuntimeConfiguration;
import com.oracle.svm.graal.meta.GuestUniverseFactory;
import com.oracle.svm.graal.meta.SubstrateField;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.hosted.FeatureImpl.CompilationAccessImpl;
import com.oracle.svm.hosted.OpenTypeWorldSupport;
import com.oracle.svm.hosted.GuestCompilationTarget;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.meta.HostedConstantFieldProvider;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.lir.phases.LIRSuites;
import jdk.graal.compiler.nodes.gc.NoBarrierSet;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Runtime compiler metadata in an isolated image. Use analysis identities for indexing. Only
 * the guest can construct the runtime types because their hubs belong to the application.
 */
final class GuestCompilerMetadata {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType typeClass = guest.lookupType(SubstrateType.class);
    private final ResolvedJavaType fieldClass = guest.lookupType(SubstrateField.class);
    private final ResolvedJavaType methodClass = guest.lookupType(SubstrateMethod.class);
    private final GuestUniverseFactory factory;
    private final AnalysisUniverse universe;
    private final Map<AnalysisMethod, JavaConstant> methods = new HashMap<>();
    private final Map<AnalysisField, JavaConstant> fields = new HashMap<>();
    private final Map<AnalysisType, JavaConstant> types = new HashMap<>();
    private final List<AnalysisType> fieldOwners = new ArrayList<>();

    GuestCompilerMetadata(AnalysisUniverse universe, GuestUniverseFactory factory) {
        this.factory = factory;
        this.universe = universe;
    }

    void installRuntimeConfiguration(Suites suites, Suites firstTierSuites) {
        var barriers = RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders().getPlatformConfigurationProvider().getBarrierSet();
        if (!(SubstrateTarget.getArchitecture() instanceof AMD64) || !(barriers instanceof SubstrateCardTableBarrierSet || barriers instanceof NoBarrierSet)) {
            throw VMError.unsupportedFeature("Isolated runtime compilation requires AMD64 and serial or epsilon GC");
        }
        GuestCompilationTarget.install(guest);
        GuestImageSingletonSupport.installRuntimeInstance(NativePatchConsumerFactory.factory().getClass(), NativePatchConsumerFactory.class);
        CompressEncoding encoding = ImageSingletons.lookup(CompressEncoding.class);
        var encodingType = guest.lookupType(CompressEncoding.class);
        var ctor = JVMCIReflectionUtil.getDeclaredConstructor(encodingType, guest.elements.primitiveLong, guest.elements.primitiveInt);
        GuestImageSingletonSupport.add(encodingType, guest.invoke(ctor, null, JavaConstant.forLong(encoding.getBase()), JavaConstant.forInt(encoding.getShift())));
        var compiler = guest.lookupType(GuestRuntimeConfiguration.class);
        var install = guest.lookupMethod(compiler, "installAMD64", boolean.class, boolean.class,
                        SubstrateType.class, SubstrateType.class, SubstrateType.class, SubstrateType.class, SubstrateType.class, SubstrateType.class, SubstrateField.class, SubstrateField.class);
        guest.invokeStatic(install, JavaConstant.forBoolean(SubstrateOptions.PreserveFramePointer.getValue()), JavaConstant.forBoolean(barriers instanceof SubstrateCardTableBarrierSet),
                        type(DynamicHubUtils.guestType()), type(guest.lookupType(Object[].class)), type(guest.lookupType(WordBase.class)), type(guest.lookupType(Word.class)),
                        type(guest.lookupType(ObjectAccess.class)), type(guest.lookupType(BarrieredAccess.class)), stringField("value"), stringField("hash"));
        var phases = new GuestCompilerSuites();
        var installSuites = guest.lookupMethod(guest.lookupType(RuntimeCompilationSupport.class), "installSuites", Suites.class, LIRSuites.class, Suites.class, LIRSuites.class);
        guest.invoke(installSuites, GuestImageSingletonSupport.lookup(RuntimeCompilationSupport.class), phases.create(suites, false), phases.createLIR(false),
                        phases.create(firstTierSuites, true), phases.createLIR(true));
    }

    private JavaConstant stringField(String name) {
        return field(JVMCIReflectionUtil.getUniqueDeclaredField(guest.elements.java_lang_String, name));
    }

    JavaConstant field(ResolvedJavaField original) {
        AnalysisField field = switch (original) {
            case HostedField hosted -> hosted.getWrapped();
            case AnalysisField analysis -> analysis;
            default -> universe.lookup(original);
        };
        return fields.computeIfAbsent(field, key -> {
            var value = factory.createField(key, type(key.getType()), type(key.getDeclaringClass()));
            universe.getHeapScanner().rescanConstant(value, new OtherReason("runtime compiler field metadata"));
            return value;
        });
    }

    AnalysisUniverse universe() {
        return universe;
    }

    /**
     * Discover the same implementation set that the hosted universe will freeze. New targets
     * can bring additional declaring and signature types into the analysis, so repeat until the
     * guest method table stops growing. Guest construction stays on the analysis coordinator.
     */
    boolean prepareDispatch() {
        var dispatch = SubstrateOptions.useClosedTypeWorldHubLayout() ? null : OpenTypeWorldSupport.singleton();
        var snapshot = List.copyOf(methods.keySet());
        boolean pending = false;
        for (AnalysisMethod key : snapshot) {
            if (key.isStatic() || key.isConstructor()) {
                continue;
            }
            key.collectMethodImplementations(false).forEach(this::method);
            if (dispatch != null && !prepareIndirectCallTarget(dispatch, key)) {
                pending = true;
            }
        }
        boolean newFields = prepareInstanceFields();
        return pending || newFields || methods.size() != snapshot.size();
    }

    /**
     * Match HostedConfiguration.findAllFieldsForLayout without pulling in the types of unused
     * fields. DynamicHub also retains primitive type-check fields and arrays for type checks and
     * the vtable even when they are never accessed. Its final layout is unavailable at this point.
     * Revisit existing owners as analysis discovers accesses. Walk by index because creating
     * field metadata can append another owner, including a superclass.
     */
    private boolean prepareInstanceFields() {
        int previousSize = fields.size();
        AnalysisType hub = universe.lookup(DynamicHubUtils.guestType());
        for (int index = 0; index < fieldOwners.size(); index++) {
            AnalysisType owner = fieldOwners.get(index);
            for (ResolvedJavaField declared : owner.getInstanceFields(false)) {
                AnalysisField instance = (AnalysisField) declared;
                boolean hubLayout = owner == hub && (instance.getType().isPrimitive() || instance.getType().isArray());
                if (instance.getDeclaringClass() == owner && (instance.isAccessed() || hubLayout) && !fields.containsKey(instance)) {
                    field(instance);
                }
            }
        }
        return fields.size() != previousSize;
    }

    private boolean prepareIndirectCallTarget(OpenTypeWorldSupport dispatch, AnalysisMethod key) {
        // Type creation schedules dispatch table discovery on the analysis executor.
        AnalysisType holder = key.getDeclaringClass();
        if (!dispatch.isOpenTypeWorldDispatchTableMethodsCalculated(holder)) {
            return false;
        }
        if (dispatch.getOpenTypeWorldDispatchTableMethods(holder).contains(key)) {
            return true;
        }

        // An inherited interface method may have a synthetic holder. The final alias is
        // selected in hosted type order by OpenTypeWorldSupport.computeIndirectCallTargets.
        // Prepare matching declarations now, without guessing that order in the builder.
        var interfaces = new ArrayList<AnalysisType>();
        holder.forAllSuperTypes(type -> {
            if (type.isInterface() && type != holder) {
                interfaces.add(type);
            }
        });
        for (AnalysisType type : interfaces) {
            if (!dispatch.isOpenTypeWorldDispatchTableMethodsCalculated(type)) {
                return false;
            }
            for (var candidate : dispatch.getOpenTypeWorldDispatchTableMethods(type)) {
                if (candidate.getName().equals(key.getName()) && candidate.getSignature().equals(key.getSignature())) {
                    method(candidate);
                }
            }
        }
        return true;
    }

    /** Publish the hosted order before the guest's implementation fields become available. */
    void setMethodsImplementations(HostedUniverse hosted) {
        var set = guest.lookupMethod(methodClass, "setImplementations", SubstrateMethod[].class);
        var empty = guest.asArrayConstant(methodClass);
        methods.forEach((key, value) -> {
            var method = hosted.lookup(key);
            var implementations = method.getImplementations();
            var links = new JavaConstant[implementations.length];
            for (int i = 0; i < implementations.length; i++) {
                links[i] = methods.get(implementations[i].getWrapped());
                VMError.guarantee(links[i] != null, "Missing guest implementation %s of %s", implementations[i], key);
            }
            guest.invoke(set, value, links.length == 0 ? empty : guest.asArrayConstant(methodClass, links));
            VMError.guarantee(methods.containsKey(method.getIndirectCallTarget().getWrapped()), "Missing guest indirect call target %s of %s", method.getIndirectCallTarget(), key);
        });
    }

    void updateAfterCompilation(HostedUniverse hosted, Providers providers, GuestGraphObjects graphs) {
        var clearName = guest.lookupMethod(typeClass, "clearNameCache");
        var setImplementor = JVMCIReflectionUtil.getUniqueDeclaredMethod(typeClass, "setSingleImplementor", DynamicHubUtils.guestType());
        var setFields = guest.lookupMethod(typeClass, "setRawAllInstanceFields", SubstrateField[].class);
        var layouts = new HashMap<List<HostedField>, JavaConstant>();
        types.forEach((key, value) -> {
            if (hosted.contains(key)) {
                guest.invoke(clearName, value);
                HostedType type = hosted.lookup(key);
                // Deoptimization materializes fields in hosted layout order. Share inherited layouts.
                List<HostedField> layout = List.of(type.getInstanceFields(true));
                guest.invoke(setFields, value, layouts.computeIfAbsent(layout, this::instanceFields));
                var implementor = type.getSingleImplementor();
                if (implementor != null) {
                    guest.invoke(setImplementor, value, implementor.getHubConstant());
                }
            }
        });

        var update = guest.lookupMethod(fieldClass, "setSubstrateDataAfterCompilation", int.class, int.class, boolean.class, boolean.class, JavaConstant.class);
        fields.forEach((key, value) -> {
            var field = hosted.lookup(key);
            JavaConstant constant = field.isStatic() && ((HostedConstantFieldProvider) providers.getConstantFieldProvider()).isFinalField(field, null)
                            ? providers.getConstantReflection().readFieldValue(field, null)
                            : null;
            if (constant instanceof ImageHeapConstant heap && !heap.isBackedByHostedObject() && field.hasLocation()) {
                // Simulated initialization can create an object with no guest reference. A
                // materialized field can still be read from its actual storage at runtime.
                constant = null;
            }
            int layer = field.hasInstalledLayerNum() ? field.getInstalledLayerNum() : MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER;
            guest.invoke(update, value, JavaConstant.forInt(field.getLocation()), JavaConstant.forInt(layer), JavaConstant.forBoolean(field.isAccessed()),
                            JavaConstant.forBoolean(field.isWritten()), constant == null ? JavaConstant.NULL_POINTER : graphs.constant(constant));
        });
        var dispatch = guest.lookupMethod(methodClass, "setSubstrateDataAfterCompilation", SubstrateMethod.class, int.class);
        GraalGraphObjectReplacer.updateMethodDispatch(hosted, methods, (method, target, index) -> {
            VMError.guarantee(target != null, "Missing guest indirect call target for %s", method);
            guest.invoke(dispatch, method, target, JavaConstant.forInt(index));
        });
    }

    private JavaConstant instanceFields(List<HostedField> layout) {
        var links = new JavaConstant[layout.size()];
        for (int index = 0; index < links.length; index++) {
            HostedField field = layout.get(index);
            links[index] = fields.get(field.getWrapped());
            VMError.guarantee(links[index] != null, "Missing guest instance field %s", field);
        }
        return guest.asArrayConstant(fieldClass, links);
    }

    void registerImmutableObjects(CompilationAccessImpl access) {
        var implementations = guest.lookupMethod(methodClass, "getRawImplementations");
        var lines = guest.lookupMethod(methodClass, "getEncodedLineNumberTable");
        methods.values().forEach(method -> {
            access.registerAsImmutable(method);
            access.registerAsImmutable(guest.invoke(implementations, method));
            access.registerAsImmutable(guest.invoke(lines, method));
        });
        fields.values().forEach(access::registerAsImmutable);
        var instanceFields = guest.lookupMethod(typeClass, "getRawAllInstanceFields");
        types.values().forEach(type -> access.registerAsImmutable(guest.invoke(instanceFields, type)));
    }

    void updateAfterHeapLayout(HostedUniverse hosted) {
        var update = guest.lookupMethod(methodClass, "setSubstrateDataAfterHeapLayout", int.class, int.class, int.class, int.class);
        GraalGraphObjectReplacer.updateMethodOffsets(hosted, methods, (method, code, deopt, got, layer) -> {
            guest.invoke(update, method, JavaConstant.forInt(code), JavaConstant.forInt(deopt), JavaConstant.forInt(got), JavaConstant.forInt(layer));
        });
    }

    boolean typeCreated(AnalysisType type) {
        return types.containsKey(type);
    }

    JavaConstant type(ResolvedJavaType original) {
        AnalysisType key = switch (original) {
            case HostedType hosted -> hosted.getWrapped();
            case AnalysisType analysis -> analysis;
            default -> universe.lookup(original);
        };
        JavaConstant existing = types.get(key);
        if (existing != null) {
            return existing;
        }
        key.registerAsReachable("type reachable from runtime compiler metadata");
        JavaConstant hub = ((SVMHost) universe.hostVM()).dynamicHubConstant(key);
        JavaConstant value = factory.createType(key, hub);
        types.put(key, value);
        if (key.isInstanceClass()) {
            fieldOwners.add(key);
        }
        if (key.getSuperclass() != null) {
            type(key.getSuperclass());
        }
        if (key.getComponentType() != null) {
            type(key.getComponentType());
        }
        for (AnalysisType iface : key.getInterfaces()) {
            type(iface);
        }
        return value;
    }

    JavaConstant method(ResolvedJavaMethod original) {
        AnalysisMethod analysisMethod = switch (original) {
            case HostedMethod hosted -> hosted.getWrapped();
            case AnalysisMethod analysis -> analysis;
            default -> universe.lookup(original);
        };
        AnalysisMethod key = analysisMethod.getMethodVariant(MethodVariant.ORIGINAL_METHOD);
        VMError.guarantee(key != null, "No original runtime compiler method for %s", original);
        JavaConstant existing = methods.get(key);
        if (existing != null) {
            return existing;
        }
        var signature = key.getSignature();
        JavaConstant[] parameters = new JavaConstant[signature.getParameterCount(false)];
        for (int index = 0; index < parameters.length; index++) {
            parameters[index] = type(signature.getParameterType(index));
        }
        JavaConstant value = factory.createMethod(key, type(key.getDeclaringClass()), guest.asArrayConstant(typeClass, parameters), type(signature.getReturnType()));
        methods.put(key, value);
        universe.getHeapScanner().rescanConstant(value, new OtherReason("runtime compiler method metadata"));
        return value;
    }
}
