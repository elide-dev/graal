/*
 * Copyright (c) 2013, 2022, Oracle and/or its affiliates. All rights reserved.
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

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

import org.graalvm.nativeimage.c.function.RelocatedPointer;
import org.graalvm.nativeimage.hosted.Feature.BeforeHeapLayoutAccess;

import com.oracle.graal.pointsto.constraints.UnsupportedFeatureException;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.infrastructure.ResolvedSignature;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.SubstrateMetadata;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.core.debug.SubstrateDebugInfoInstaller;
import com.oracle.svm.core.graal.meta.SharedRuntimeMethod;
import com.oracle.svm.core.graal.nodes.SubstrateFieldLocationIdentity;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.meta.SubstrateObjectConstant;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.core.pltgot.PLTGOTConfiguration;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.core.util.HostedStringDeduplication;
import com.oracle.svm.guest.staging.util.ObservableImageHeapMapProvider;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.SubstrateGraalRuntime;
import com.oracle.svm.graal.SubstrateGraalUtils;
import com.oracle.svm.graal.meta.SubstrateField;
import com.oracle.svm.graal.meta.SubstrateMetaAccess;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateSignature;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.graal.meta.SubstrateUniverseFactory;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.ameta.AnalysisConstantFieldProvider;
import com.oracle.svm.hosted.ameta.AnalysisConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedConstantFieldProvider;
import com.oracle.svm.hosted.image.ImageHeapValueIdentityHashCodes;
import com.oracle.svm.hosted.imagelayer.HostedDynamicLayerInfo;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.pltgot.GOTEntryAllocator;
import com.oracle.svm.hosted.pltgot.HostedPLTGOTConfiguration;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.OriginalFieldProvider;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.api.replacements.SnippetReflectionProvider;
import jdk.graal.compiler.api.runtime.GraalRuntime;
import jdk.graal.compiler.core.common.spi.ForeignCallsProvider;
import jdk.graal.compiler.debug.MetricKey;
import jdk.graal.compiler.hotspot.GraalHotSpotVMConfig;
import jdk.graal.compiler.hotspot.HotSpotBackendFactory;
import jdk.graal.compiler.hotspot.SnippetResolvedJavaMethod;
import jdk.graal.compiler.hotspot.SnippetResolvedJavaType;
import jdk.graal.compiler.hotspot.SnippetSignature;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.hotspot.HotSpotJVMCIRuntime;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.Local;
import jdk.vm.ci.meta.LocalVariableTable;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.Signature;
import jdk.vm.ci.runtime.JVMCIRuntime;

/**
 * Replaces Graal related objects during analysis in the universe.
 *
 * It is mainly used to replace the Hosted* meta data with the Substrate* meta data.
 */
public class GraalGraphObjectReplacer implements Function<Object, Object> {
    public static class Options {
        @Option(help = "Ensure all created SubstrateTypes are linked")//
        public static final HostedOptionKey<Boolean> GuaranteeSubstrateTypesLinked = new HostedOptionKey<>(false);
    }

    private static final HostedIdentityDomain SIGNATURES = new HostedIdentityDomain("runtime.signature");
    private static final HostedIdentityDomain PARAMETERS = new HostedIdentityDomain("runtime.parameters");
    private static final HostedIdentityDomain FIELD_ARRAYS = new HostedIdentityDomain("runtime.fieldArray");
    private static final HostedIdentityDomain TYPES = new HostedIdentityDomain("runtime.type");
    private static final HostedIdentityDomain METHODS = new HostedIdentityDomain("runtime.method");
    private static final HostedIdentityDomain FIELD_LOCATIONS = new HostedIdentityDomain("runtime.fieldLocation");
    private static final HostedIdentityDomain FIELDS = new HostedIdentityDomain("runtime.field");

    private final AnalysisUniverse aUniverse;
    private final ConcurrentMap<AnalysisMethod, SubstrateMethod> methods = ObservableImageHeapMapProvider.create();
    private final ConcurrentMap<AnalysisField, SubstrateField> fields = new ConcurrentHashMap<>();
    private final ConcurrentMap<FieldLocationIdentity, SubstrateFieldLocationIdentity> fieldLocationIdentities = new ConcurrentHashMap<>();
    private final ConcurrentMap<AnalysisType, SubstrateType> types = new ConcurrentHashMap<>();
    private final ConcurrentMap<ResolvedSignature<AnalysisType>, SubstrateSignature> signatures = new ConcurrentHashMap<>();
    private final SubstrateRuntimeProviders sProviders;
    private final SubstrateUniverseFactory universeFactory;
    private SubstrateGraalRuntime sGraalRuntime;

    private final ImageCodeInfo imageCodeInfo;
    private final HostedStringDeduplication stringTable;

    private final Class<?> jvmciCleanerClass = ReflectionUtil.lookupClass(false, "jdk.vm.ci.hotspot.Cleaner");

    /**
     * Tracks whether it is legal to create new types.
     */
    private boolean forbidNewTypes = false;
    private BeforeAnalysisAccessImpl beforeAnalysisAccess;

    public GraalGraphObjectReplacer(AnalysisUniverse aUniverse, SubstrateRuntimeProviders sProviders, SubstrateUniverseFactory universeFactory) {
        this.aUniverse = aUniverse;
        this.sProviders = sProviders;
        this.universeFactory = universeFactory;
        this.imageCodeInfo = CodeInfoTable.getCurrentLayerImageCodeCache();
        this.stringTable = HostedStringDeduplication.singleton();
    }

    public void setGraalRuntime(SubstrateGraalRuntime sGraalRuntime) {
        assert this.sGraalRuntime == null;
        this.sGraalRuntime = sGraalRuntime;
    }

    public void setAnalysisAccess(BeforeAnalysisAccessImpl beforeAnalysisAccess) {
        this.beforeAnalysisAccess = beforeAnalysisAccess;
    }

    void register(DuringSetupAccessImpl access) {
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            access.registerObjectReplacer(this);
            return;
        }
        // Providers and analysis metadata belong to the builder. GuestCompilerMetadata creates
        // the runtime objects directly in the guest. Never pass them through the legacy adapter.
        var metric = guest.lookupType(MetricKey.class);
        var getName = guest.lookupMethod(metric, "getName");
        var metricTypes = new ConcurrentHashMap<ResolvedJavaType, Boolean>();
        var hostVM = access.getHostVM();
        access.registerJVMCIObjectReplacer(source -> {
            // A symbolic address belongs to the image writer and has no object in Espresso.
            if (source.isNull() || hostVM.isRelocatedPointer(source)) {
                return source;
            }
            ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(source);
            if (metricTypes.computeIfAbsent(type, metric::isAssignableFrom)) {
                guest.invoke(getName, source);
            }
            return source;
        });
    }

    @SuppressWarnings("unchecked")
    @Override
    public Object apply(Object source) {

        if (source == null) {
            return null;
        }

        Object dest = source;

        // The native generator filters symbolic guest relocations before invoking the
        // replacer. RelocatedPointer is a word type there and cannot be tested as an object.
        if (!SubstrateUtil.NATIVE_BUILDER && source instanceof RelocatedPointer) {
            return dest;
        }

        if (source instanceof SnippetResolvedJavaMethod || source instanceof SnippetResolvedJavaType || source instanceof SnippetSignature) {
            // skip checks for "hotspot" in the class name
            return source;
        }
        if (source instanceof MetaAccessProvider) {
            dest = sProviders.getMetaAccessProvider();
        } else if (source instanceof JVMCIRuntime) {
            throw new UnsupportedFeatureException("JVMCIRuntime should not appear in the image: " + source);
        } else if (source instanceof GraalHotSpotVMConfig) {
            throw new UnsupportedFeatureException("GraalHotSpotVMConfig should not appear in the image: " + source);
        } else if (source instanceof HotSpotBackendFactory factory) {
            if (SubstrateUtil.NATIVE_BUILDER) {
                throw new UnsupportedFeatureException("HotSpotBackendFactory should not appear in an isolated image: " + source);
            }
            Architecture hostArch = HotSpotJVMCIRuntime.runtime().getHostJVMCIBackend().getTarget().arch;
            if (!factory.getArchitecture().equals(hostArch.getName())) {
                throw new UnsupportedFeatureException("Non-host architecture HotSpotBackendFactory should not appear in the image: " + source);
            }
        } else if (source instanceof GraalRuntime) {
            dest = sGraalRuntime;
        } else if (source instanceof AnalysisConstantReflectionProvider) {
            dest = sProviders.getConstantReflectionProvider();
        } else if (source instanceof AnalysisConstantFieldProvider) {
            dest = sProviders.getConstantFieldProvider();
        } else if (source instanceof ForeignCallsProvider) {
            dest = sProviders.getForeignCallsProvider();
        } else if (source instanceof SnippetReflectionProvider) {
            dest = sProviders.getSnippetReflectionProvider();

        } else if (source instanceof MetricKey) {
            /* Ensure lazily initialized name fields are computed. */
            ((MetricKey) source).getName();

        } else if (source instanceof ResolvedJavaMethod) {
            if (source instanceof OriginalMethodProvider) {
                dest = createMethod((ResolvedJavaMethod) source);
            } else if (source instanceof SubstrateMetadata) {
                // do nothing, metadata needed by the compiler at runtime
            } else if (!(source instanceof SharedRuntimeMethod)) {
                throw new UnsupportedFeatureException("ResolvedJavaMethod that is not a subtype of SharedRuntimeMethod is not allowed at runtime, method=" + source);
            }
        } else if (source instanceof ResolvedJavaField) {
            if (source instanceof OriginalFieldProvider) {
                dest = createField((ResolvedJavaField) source);
            } else if (source instanceof SubstrateMetadata) {
                // do nothing, metadata needed by the compiler at runtime
            } else if (!(source instanceof SubstrateField)) {
                throw new UnsupportedFeatureException("ResolvedJavaField that is not a subtype of SubstrateField is not allowed at runtime, method=" + source);
            }
        } else if (source instanceof ResolvedJavaType) {
            if (source instanceof OriginalClassProvider) {
                dest = createType((ResolvedJavaType) source);
            } else if (source instanceof SubstrateMetadata) {
                // do nothing, metadata needed by the compiler at runtime
            } else if (!(source instanceof SubstrateType)) {
                throw new UnsupportedFeatureException("ResolvedJavaType that is not a subtype of SubstrateType is not allowed at runtime, method=" + source);
            }
        } else if (source instanceof Signature) {
            if (source instanceof ResolvedSignature) {
                dest = createSignature((ResolvedSignature<AnalysisType>) source);
            } else if (source instanceof SubstrateMetadata) {
                // do nothing, metadata needed by the compiler at runtime
            } else if (!(source instanceof SubstrateSignature)) {
                throw new UnsupportedFeatureException(source.toString());
            }
        } else if (source instanceof JavaConstant cst) {
            if (source instanceof ImageHeapConstant heapConstant) {
                dest = SubstrateGraalUtils.hostedToRuntime(heapConstant, beforeAnalysisAccess.getBigBang().getConstantReflectionProvider());
            } else if (source instanceof SubstrateMetadata) {
                // do nothing, the interpreter runtime needs this meta data at runtime
            } else if (cst.getJavaKind().isObject() && !cst.isDefaultForKind() && !(cst instanceof SubstrateObjectConstant)) {
                throw new UnsupportedFeatureException("Unknown subtype of JavaConstant for inclusion in runtime heap " + source);
            }
        } else if (source instanceof FieldLocationIdentity && !(source instanceof SubstrateFieldLocationIdentity)) {
            dest = createFieldLocationIdentity((FieldLocationIdentity) source);
        }

        assert dest != null;
        Class<?> destClass = dest.getClass();
        if (jvmciCleanerClass.isAssignableFrom(destClass)) {
            throw new UnsupportedFeatureException(jvmciCleanerClass.getName() + " objects should not appear in the image: " + source);
        }
        String className = destClass.getName();
        assert !className.contains(".hotspot.") || className.contains(".svm.jtt.hotspot.") : "HotSpot object in image " + className;
        assert !className.contains(".graal.reachability") : "Analysis meta object in image " + className;
        assert !className.contains(".pointsto.meta.") : "Analysis meta object in image " + className;
        assert !className.contains(".hosted.meta.") : "Hosted meta object in image " + className;

        return dest;
    }

    public synchronized SubstrateMethod createMethod(ResolvedJavaMethod original) {
        assert !(original instanceof SubstrateMethod) : original;

        AnalysisMethod aMethod;
        if (original instanceof AnalysisMethod) {
            aMethod = (AnalysisMethod) original;
        } else if (original instanceof HostedMethod) {
            aMethod = ((HostedMethod) original).wrapped;
        } else {
            aMethod = aUniverse.lookup(original);
        }
        aMethod = aMethod.getMethodVariant(MethodVariant.ORIGINAL_METHOD);
        assert aMethod != null;

        SubstrateMethod sMethod = methods.get(aMethod);
        if (sMethod == null) {
            assert !(original instanceof HostedMethod) : "too late to create new method";
            SubstrateMethod newMethod = universeFactory.createMethod(aMethod, imageCodeInfo, stringTable);
            METHODS.child(aMethod.getDeclaringClass().toClassName()).child(aMethod.getName()).install(newMethod, aMethod.getSignature().toMethodDescriptor().hashCode());
            /* These tables are registered immutable below. Install the value hash before publication. */
            byte[] lines = newMethod.getEncodedLineNumberTable();
            if (lines != null && ImageHeapValueIdentityHashCodes.isEnabled()) {
                GuestAccess guest = GuestAccess.get();
                guest.getProviders().getConstantReflection().makeIdentityHashCode(guest.getSnippetReflection().forObject(lines), ImageHeapValueIdentityHashCodes.byteArrayIdentityHashCode(lines));
            }
            sMethod = methods.putIfAbsent(aMethod, newMethod);
            if (sMethod == null) {
                sMethod = newMethod;
                AnalysisType baseType = aMethod.getDeclaringClass();
                AnalysisMethod baseMethod = aMethod;
                /*
                 * Cannot use a method override reachability handler here. The original method can
                 * be the target of an invokeinterface, which doesn't necessarily correspond to an
                 * actual declared method, so normal resolution will not work.
                 */
                beforeAnalysisAccess.registerSubtypeReachabilityHandler((_, reachableSubtype) -> {
                    AnalysisType subtype = reachableSubtype instanceof AnalysisType aType ? aType : aUniverse.lookup(reachableSubtype);
                    if (!subtype.equals(baseType)) {
                        AnalysisMethod resolvedOverride = subtype.resolveConcreteMethod(baseMethod, null);
                        if (resolvedOverride != null) {
                            resolvedOverride.registerImplementationInvokedCallback(_ -> createMethod(resolvedOverride));
                        }
                    }
                }, baseType);

                /*
                 * With run-time debug info support enabled, ensure LocalVariableTables are
                 * available in SubstrateMethods if possible.
                 */
                LocalVariableTable localVariableTable;
                if (SubstrateDebugInfoInstaller.Options.hasRuntimeDebugInfoFormatSupport(SubstrateDebugInfoInstaller.DEBUG_INFO_OBJFILE_NAME)) {
                    try {
                        localVariableTable = createLocalVariableTable(aMethod.getLocalVariableTable());
                    } catch (IllegalStateException e) {
                        LogUtils.warning("Omit invalid local variable table from method %s", sMethod.getName());
                        localVariableTable = null;
                    }
                } else {
                    localVariableTable = null;
                }
                /*
                 * The links to other meta objects must be set after adding to the methods to avoid
                 * infinite recursion.
                 */
                sMethod.setLinks(createSignature(aMethod.getSignature()), createType(aMethod.getDeclaringClass()), localVariableTable);
            }
        }
        return sMethod;
    }

    public synchronized SubstrateField createField(ResolvedJavaField original) {
        assert !(original instanceof SubstrateField) : original;

        AnalysisField aField;
        if (original instanceof AnalysisField) {
            aField = (AnalysisField) original;
        } else if (original instanceof HostedField) {
            aField = ((HostedField) original).wrapped;
        } else {
            throw new InternalError(original.toString());
        }
        SubstrateField sField = fields.get(aField);
        if (sField == null) {
            assert !(original instanceof HostedField) : "too late to create new field";
            SubstrateField newField = universeFactory.createField(aField, stringTable);
            FIELDS.child(aField.getDeclaringClass().toClassName()).child(aField.getName()).install(newField, aField.getType().toClassName().hashCode());
            sField = fields.putIfAbsent(aField, newField);
            if (sField == null) {
                sField = newField;

                sField.setLinks(createType(aField.getType()), createType(aField.getDeclaringClass()));
                RuntimeCompilationSupport.rescan(aUniverse, sField.getType());
                RuntimeCompilationSupport.rescan(aUniverse, sField.getDeclaringClass());
            }
        }
        return sField;
    }

    private synchronized SubstrateFieldLocationIdentity createFieldLocationIdentity(FieldLocationIdentity original) {
        assert !(original instanceof SubstrateFieldLocationIdentity) : original;
        return fieldLocationIdentities.computeIfAbsent(original, id -> {
            var field = id.getField();
            var location = new SubstrateFieldLocationIdentity(createField(field), id.isImmutable());
            FIELD_LOCATIONS.child(field.getDeclaringClass().toClassName()).child(field.getName()).install(location, Boolean.hashCode(id.isImmutable()));
            return location;
        });
    }

    public SubstrateField getField(AnalysisField field) {
        return fields.get(field);
    }

    public boolean removeField(AnalysisField field) {
        return fields.remove(field) != null;
    }

    public boolean typeCreated(JavaType original) {
        return types.containsKey(toAnalysisType(original));
    }

    /**
     * After this is called no new types can be created.
     */
    public void forbidNewTypes() {
        forbidNewTypes = true;
    }

    public synchronized SubstrateType createType(JavaType original) {
        assert !(original instanceof SubstrateType) : original;
        if (original == null) {
            return null;
        }

        AnalysisType aType = toAnalysisType(original);
        SubstrateType sType = types.get(aType);
        if (sType == null) {
            VMError.guarantee(!(forbidNewTypes || (original instanceof HostedType)), "Too late to create a new type: %s", aType);
            aType.registerAsReachable("type reachable from Graal graphs");
            DynamicHub hub = ((SVMHost) aUniverse.hostVM()).dynamicHub(aType);
            SubstrateType newType = universeFactory.createType(aType, hub);
            TYPES.install(newType, aType.toClassName().hashCode());
            sType = types.putIfAbsent(aType, newType);
            if (sType == null) {
                sType = newType;
                if (!aType.isInSharedLayer()) {
                    DynamicHubUtils.setMetaType(hub, sType);
                }
                RuntimeCompilationSupport.rescan(aUniverse, sType);

                sType.setRawAllInstanceFields(createAllInstanceFields(aType));
                RuntimeCompilationSupport.rescan(aUniverse, sType.getRawAllInstanceFields());
                createType(aType.getSuperclass());
                createType(aType.getComponentType());
                for (AnalysisType aInterface : aType.getInterfaces()) {
                    createType(aInterface);
                }
            }
        }
        return sType;
    }

    private static AnalysisType toAnalysisType(JavaType original) {
        if (original instanceof HostedType) {
            return ((HostedType) original).getWrapped();
        } else if (original instanceof AnalysisType) {
            return (AnalysisType) original;
        } else {
            throw new InternalError("Unexpected type " + original);
        }
    }

    private SubstrateField[] createAllInstanceFields(ResolvedJavaType originalType) {
        ResolvedJavaField[] originalFields = originalType.getInstanceFields(true);
        if (originalFields.length == 0) {
            return SubstrateField.EMPTY_ARRAY;
        }
        SubstrateField[] sFields = new SubstrateField[originalFields.length];
        for (int idx = 0; idx < originalFields.length; idx++) {
            sFields[idx] = createField(originalFields[idx]);
        }
        /*
         * A type that declares no instance fields of its own has exactly the fields of its
         * superclass, so share the superclass array instead of storing a copy per type.
         */
        ResolvedJavaType superType = originalType.getSuperclass();
        if (superType != null) {
            SubstrateField[] superFields = createType(superType).getRawAllInstanceFields();
            if (superFields != null && Arrays.equals(superFields, sFields)) {
                return superFields;
            }
        }
        FIELD_ARRAYS.install(sFields, originalType.toClassName().hashCode());
        return sFields;
    }

    private synchronized SubstrateSignature createSignature(ResolvedSignature<AnalysisType> original) {
        SubstrateSignature sSignature = signatures.get(original);
        if (sSignature == null) {
            int descriptorHash = original.toMethodDescriptor().hashCode();
            SubstrateSignature newSignature = new SubstrateSignature();
            SIGNATURES.install(newSignature, descriptorHash);
            sSignature = signatures.putIfAbsent(original, newSignature);
            if (sSignature == null) {
                sSignature = newSignature;

                SubstrateType[] parameterTypes = new SubstrateType[original.getParameterCount(false)];
                for (int index = 0; index < original.getParameterCount(false); index++) {
                    parameterTypes[index] = createType(original.getParameterType(index));
                }
                /*
                 * The links to other meta objects must be set after adding to the signatures to
                 * avoid infinite recursion.
                 */
                if (parameterTypes.length > 1) {
                    PARAMETERS.install(parameterTypes, descriptorHash);
                }
                sSignature.setTypes(parameterTypes, createType(original.getReturnType()));
            }
        }
        return sSignature;
    }

    private synchronized LocalVariableTable createLocalVariableTable(LocalVariableTable original) {
        if (original == null) {
            return null;
        }
        try {
            Local[] origLocals = original.getLocals();
            Local[] newLocals = new Local[origLocals.length];
            for (int i = 0; i < newLocals.length; ++i) {
                Local origLocal = origLocals[i];
                /*
                 * Check if the local variable table is malformed. This throws an
                 * IllegalStateException if the bci ranges of variables overlap and the malformed
                 * local variable table is omitted from the image.
                 */
                original.getLocal(origLocal.getSlot(), origLocal.getStartBCI());
                JavaType origType = origLocal.getType();
                SubstrateType newType = createType(origType);
                newLocals[i] = new Local(origLocal.getName(), newType, origLocal.getStartBCI(), origLocal.getEndBCI(), origLocal.getSlot());
            }
            return new LocalVariableTable(newLocals);
        } catch (UnsupportedFeatureException e) {
            return null;
        }
    }

    /**
     * Collect {@link SubstrateMethod} implementations.
     */
    public void setMethodsImplementations(HostedUniverse hUniverse) {
        for (Map.Entry<AnalysisMethod, SubstrateMethod> entry : methods.entrySet()) {
            AnalysisMethod aMethod = entry.getKey();
            SubstrateMethod sMethod = entry.getValue();
            HostedMethod hMethod = hUniverse.lookup(aMethod);
            SubstrateMethod[] implementations = new SubstrateMethod[hMethod.getImplementations().length];
            int idx = 0;
            for (var hImplementation : hMethod.getImplementations()) {
                SubstrateMethod sImpl = methods.get(hImplementation.getWrapped());
                VMError.guarantee(sImpl != null, "SubstrateMethod for %s missing.", hImplementation);
                implementations[idx++] = sImpl;
            }
            sMethod.setImplementations(implementations);
        }
    }

    /**
     * Updates all relevant data from universe building. Object replacement is done during analysis.
     * Therefore all substrate VM related data has to be updated after building the substrate
     * universe.
     */
    public void updateSubstrateDataAfterCompilation(HostedUniverse hUniverse, Providers providers) {

        if (Options.GuaranteeSubstrateTypesLinked.getValue()) {
            var unlinkedTypes = types.values().stream().filter(sType -> !sType.isLinked()).map(SubstrateType::toString).toList();
            if (!unlinkedTypes.isEmpty()) {
                throw VMError.shouldNotReachHere(String.format("Unlinked SubstrateTypes have been created:%n%s", String.join(System.lineSeparator(), unlinkedTypes)));
            }
        }

        int maxBaseID = types.keySet().stream().filter(t -> t.isInSharedLayer() && hUniverse.contains(t)).mapToInt(t -> hUniverse.lookup(t).getTypeID()).max().orElse(-1);
        SubstrateType[] baseTypes = maxBaseID < 0 ? null : new SubstrateType[maxBaseID + 1];
        /*
         * TypeCheckBuilder orders the hosted universe by height. Finalize each superclass before
         * its subclasses so createAllInstanceFields always sees its final, location-ordered array.
         * Iterating the concurrent type map could share an obsolete analysis array or miss sharing.
         */
        for (HostedType hType : hUniverse.getTypes()) {
            AnalysisType aType = hType.getWrapped();
            SubstrateType sType = types.get(aType);
            if (sType == null) {
                continue;
            }

            if (aType.isInSharedLayer()) {
                baseTypes[hType.getTypeID()] = sType;
            }
            sType.clearNameCache();

            if (hType.getSingleImplementor() != null) {
                sType.setSingleImplementor(hType.getSingleImplementor().getHub());
            }

            if (sType.getInstanceFieldCount() > 1) {
                /*
                 * What we do here is just a reordering of the instance fields array. The fields
                 * array already contains all the fields, but in the order of the AnalysisType. As
                 * the UniverseBuilder reorders the fields, we re-construct the fields array in the
                 * order of the HostedType. The correct order is essential for materialization
                 * during deoptimization.
                 */
                sType.setRawAllInstanceFields(createAllInstanceFields(hType));
            }
        }

        if (baseTypes != null) {
            ((SubstrateMetaAccess) sProviders.getMetaAccessProvider()).setBaseTypes(baseTypes);
        }

        for (Map.Entry<AnalysisField, SubstrateField> entry : fields.entrySet()) {
            AnalysisField aField = entry.getKey();
            SubstrateField sField = entry.getValue();
            HostedField hField = hUniverse.lookup(aField);

            JavaConstant constantValue = hField.isStatic() && ((HostedConstantFieldProvider) providers.getConstantFieldProvider()).isFinalField(hField, null)
                            ? providers.getConstantReflection().readFieldValue(hField, null)
                            : null;
            constantValue = SubstrateGraalUtils.hostedToRuntime(constantValue, providers.getConstantReflection());
            int layerNum = hField.hasInstalledLayerNum() ? hField.getInstalledLayerNum() : MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER;
            sField.setSubstrateDataAfterCompilation(hField.getLocation(), layerNum, hField.isAccessed(), hField.isWritten(), constantValue);
        }

        updateMethodDispatch(hUniverse, methods, SubstrateMethod::setSubstrateDataAfterCompilation);
    }

    @FunctionalInterface
    interface DispatchUpdater<T> {
        void update(T method, T indirectCallTarget, int vTableIndex);
    }

    /** Resolve dispatch in the hosted universe, keeping both handles in the same VM. */
    static <T> void updateMethodDispatch(HostedUniverse universe, Map<AnalysisMethod, T> methods, DispatchUpdater<T> updater) {
        methods.forEach((key, value) -> {
            HostedMethod method = universe.lookup(key);
            T target = methods.get(method.getIndirectCallTarget().getWrapped());
            updater.update(value, target, method.hasVTableIndex() ? method.getVTableIndex() : HostedMethod.MISSING_VTABLE_IDX);
        });
    }

    public void updateSubstrateDataAfterHeapLayout(HostedUniverse hUniverse) {
        updateMethodOffsets(hUniverse, methods, SubstrateMethod::setSubstrateDataAfterHeapLayout);
    }

    @FunctionalInterface
    interface OffsetUpdater<T> {
        void update(T method, int codeOffset, int deoptOffset, int gotEntry, int priorLayer);
    }

    /** Method offsets are final only after both heap and code cache layout. */
    static <T> void updateMethodOffsets(HostedUniverse universe, Map<AnalysisMethod, T> methods, OffsetUpdater<T> updater) {
        methods.forEach((key, value) -> {
            HostedMethod method = universe.lookup(key);
            int codeOffset = method.isCodeAddressOffsetValid() ? method.getCodeAddressOffset() : 0;
            int priorLayer = method.isCompiledInPriorLayer() ? HostedDynamicLayerInfo.singleton().getPriorMethodLayer(method) : -1;
            updater.update(value, codeOffset, method.getImageCodeDeoptOffset(), imageGOTEntry(method), priorLayer);
        });
    }

    /**
     * The method's GOT entry if image code calls it through the GOT. Code compiled at run time then
     * calls it through the GOT too (see {@link SubstrateMethod#getImageGOTEntry()}).
     */
    private static int imageGOTEntry(HostedMethod hMethod) {
        if (!PLTGOTConfiguration.isEnabled()) {
            return -1;
        }
        GOTEntryAllocator allocator = HostedPLTGOTConfiguration.singleton().getGOTEntryAllocator();
        if (!allocator.hasGOTLayout()) {
            return -1;
        }
        int gotEntry = allocator.queryGOTEntry(hMethod);
        return gotEntry >= 0 ? gotEntry : -1;
    }

    public void registerImmutableObjects(BeforeHeapLayoutAccess access) {
        for (SubstrateMethod method : methods.values()) {
            access.registerAsImmutable(method);
            access.registerAsImmutable(method.getRawImplementations());
            access.registerAsImmutable(method.getEncodedLineNumberTable());
        }
        for (SubstrateField field : fields.values()) {
            access.registerAsImmutable(field);
        }
        for (FieldLocationIdentity fieldLocationIdentity : fieldLocationIdentities.values()) {
            access.registerAsImmutable(fieldLocationIdentity);
        }
        for (SubstrateType type : types.values()) {
            access.registerAsImmutable(type.getRawAllInstanceFields());
        }
        for (SubstrateSignature signature : signatures.values()) {
            access.registerAsImmutable(signature);

            /* SubstrateTypes are not registered as immutable since they cache their name. */
            Object parameterType = signature.getRawParameterTypes();
            if (parameterType instanceof SubstrateType[]) {
                access.registerAsImmutable(parameterType);
            } else {
                assert parameterType == null || (parameterType instanceof SubstrateType) : parameterType;
            }
        }
    }
}
