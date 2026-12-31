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

import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.BarrieredAccess;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.genscavenge.graal.SubstrateCardTableBarrierSet;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.meta.EncodedLineNumberTable;
import com.oracle.svm.graal.meta.GuestRuntimeConfiguration;
import com.oracle.svm.graal.meta.SubstrateField;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.hosted.FeatureImpl.CompilationAccessImpl;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.lir.phases.LIRSuites;
import jdk.graal.compiler.nodes.gc.NoBarrierSet;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Runtime compiler metadata in an isolated image. Use analysis identities for indexing. Only
 * the guest can construct the runtime types because their hubs belong to the application.
 */
final class GuestCompilerMetadata {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType typeClass = guest.lookupType(SubstrateType.class);
    private final ResolvedJavaMethod createType = JVMCIReflectionUtil.getDeclaredMethod(typeClass, "createInGuest", typeClass, guest.elements.primitiveInt, DynamicHubUtils.guestType());
    private final ResolvedJavaMethod createMethod = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "createInGuest",
                    int.class, byte[].class, int.class, String.class, int.class, SubstrateType.class, SubstrateType[].class, SubstrateType.class);
    private final AnalysisUniverse universe;
    private final Map<AnalysisMethod, JavaConstant> methods = new HashMap<>();
    private final Map<AnalysisField, JavaConstant> instanceFields = new HashMap<>();
    private final Map<AnalysisType, JavaConstant> types = new HashMap<>();

    GuestCompilerMetadata(AnalysisUniverse universe) {
        this.universe = universe;
    }

    void installRuntimeConfiguration(Suites suites, Suites firstTierSuites) {
        var barriers = RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders().getPlatformConfigurationProvider().getBarrierSet();
        if (!(SubstrateTarget.getArchitecture() instanceof AMD64) || !(barriers instanceof SubstrateCardTableBarrierSet || barriers instanceof NoBarrierSet)) {
            throw VMError.unsupportedFeature("Isolated runtime compilation requires AMD64 and serial or epsilon GC");
        }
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
        var field = universe.lookup(JVMCIReflectionUtil.getUniqueDeclaredField(guest.elements.java_lang_String, name));
        return instanceFields.computeIfAbsent(field, key -> {
            VMError.guarantee(!key.isStatic());
            var create = guest.lookupMethod(guest.lookupType(SubstrateField.class), "createInGuest", String.class, int.class, int.class, SubstrateType.class, SubstrateType.class);
            return guest.invokeStatic(create, guest.asGuestString(key.getName()), JavaConstant.forInt(SubstrateField.runtimeModifiers(key)), JavaConstant.forInt(key.hashCode()),
                            type(key.getType()), type(key.getDeclaringClass()));
        });
    }

    void updateAfterCompilation(HostedUniverse hosted) {
        var update = guest.lookupMethod(guest.lookupType(SubstrateField.class), "setSubstrateDataAfterCompilation", int.class, int.class, boolean.class, boolean.class, JavaConstant.class);
        instanceFields.forEach((key, value) -> {
            var field = hosted.lookup(key);
            int layer = field.hasInstalledLayerNum() ? field.getInstalledLayerNum() : MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER;
            guest.invoke(update, value, JavaConstant.forInt(field.getLocation()), JavaConstant.forInt(layer), JavaConstant.forBoolean(field.isAccessed()),
                            JavaConstant.forBoolean(field.isWritten()), JavaConstant.NULL_POINTER);
        });
        var dispatch = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "setSubstrateDataAfterCompilation", SubstrateMethod.class, int.class);
        GraalGraphObjectReplacer.updateMethodDispatch(hosted, methods, (method, target, index) -> {
            VMError.guarantee(target != null, "Missing guest indirect call target for %s", method);
            guest.invoke(dispatch, method, target, JavaConstant.forInt(index));
        });
    }

    void registerImmutableObjects(CompilationAccessImpl access) {
        methods.values().forEach(access::registerAsImmutable);
        instanceFields.values().forEach(access::registerAsImmutable);
    }

    void updateAfterHeapLayout(HostedUniverse hosted) {
        var update = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "setSubstrateDataAfterHeapLayout", int.class, int.class, int.class, int.class);
        GraalGraphObjectReplacer.updateMethodOffsets(hosted, methods, (method, code, deopt, got, layer) -> {
            guest.invoke(update, method, JavaConstant.forInt(code), JavaConstant.forInt(deopt), JavaConstant.forInt(got), JavaConstant.forInt(layer));
        });
    }

    JavaConstant type(ResolvedJavaType original) {
        AnalysisType key = original instanceof AnalysisType analysisType ? analysisType : universe.lookup(original);
        JavaConstant existing = types.get(key);
        if (existing != null) {
            return existing;
        }
        key.registerAsReachable("type reachable from runtime compiler metadata");
        JavaConstant hub = ((SVMHost) universe.hostVM()).dynamicHubConstant(key);
        JavaConstant value = guest.invokeStatic(createType, JavaConstant.forInt(key.getJavaKind().ordinal()), hub);
        types.put(key, value);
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
        AnalysisMethod key = original instanceof AnalysisMethod analysisMethod ? analysisMethod : universe.lookup(original);
        JavaConstant existing = methods.get(key);
        if (existing != null) {
            return existing;
        }
        var signature = key.getSignature();
        JavaConstant[] parameters = new JavaConstant[signature.getParameterCount(false)];
        for (int index = 0; index < parameters.length; index++) {
            parameters[index] = type(signature.getParameterType(index));
        }
        // Preserve the key hash used in the snippet offset table. Line tables are primitive
        // arrays and can be copied by the external snippet reflection provider.
        byte[] lines = EncodedLineNumberTable.encode(key.getLineNumberTable());
        JavaConstant value = guest.invokeStatic(createMethod, JavaConstant.forInt(SubstrateMethod.computeFlags(key)), guest.getSnippetReflection().forObject(lines),
                        JavaConstant.forInt(key.getModifiers()), guest.asGuestString(key.getName()), JavaConstant.forInt(key.hashCode()),
                        type(key.getDeclaringClass()), guest.asArrayConstant(typeClass, parameters), type(signature.getReturnType()));
        methods.put(key, value);
        universe.getHeapScanner().rescanConstant(value, new OtherReason("runtime compiler method metadata"));
        return value;
    }
}
