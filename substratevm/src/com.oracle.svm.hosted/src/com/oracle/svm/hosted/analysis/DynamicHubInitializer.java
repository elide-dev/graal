/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.analysis;

import static com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo.InitState.FullyInitialized;
import static com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo.InitState.InitializationError;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.c.function.CFunctionPointer;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.BaseLayerType;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.svm.core.encoder.IdentitySymbolEncoder;
import com.oracle.svm.core.encoder.SymbolEncoder;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.interpreter.InterpreterHostedSupport;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo.InitState;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.DynamicHubCompanion;
import com.oracle.svm.guest.staging.meta.MethodPointer;
import com.oracle.svm.hosted.BootLoaderSupport;
import com.oracle.svm.hosted.ClassLoaderFeature;
import com.oracle.svm.hosted.ExceptionSynthesizer;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.classinitialization.SimulateClassInitializerSupport;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.hosted.imagelayer.SVMImageLayerLoader;
import com.oracle.svm.hosted.jdk.HostedClassLoaderPackageManagement;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.debug.Assertions;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

public class DynamicHubInitializer {

    private final BigBang bb;
    private final SVMHost hostVM;
    private final AnalysisMetaAccess metaAccess;
    private final ConstantReflectionProvider constantReflection;
    private final SymbolEncoder symbolEncoder;

    private final Map<InterfacesEncodingKey, JavaConstant> interfacesEncodings;
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType hubType = guest.lookupType(DynamicHub.class);
    private final ResolvedJavaField companionField = JVMCIReflectionUtil.getUniqueDeclaredField(hubType, "companion");
    private final ResolvedJavaMethod getPackageName = guest.lookupMethod(hubType, "getPackageName");
    private final ResolvedJavaMethod setArrayHub = guest.lookupMethod(hubType, "setArrayHub", DynamicHub.class);
    private final ResolvedJavaMethod setInterfaces = guest.lookupMethod(hubType, "setInterfacesEncoding", Object.class);
    private final ResolvedJavaMethod setInitializationInfo = guest.lookupMethod(hubType, "setClassInitializationInfo", ClassInitializationInfo.class);
    private final ResolvedJavaMethod buildTimeInfo = guest.lookupMethod(guest.lookupType(ClassInitializationInfo.class), "forBuildTimeInitializedClass", InitState.class, boolean.class, boolean.class);
    private final ResolvedJavaMethod runtimeInfo = guest.lookupMethod(guest.lookupType(ClassInitializationInfo.class), "forRuntimeTimeInitializedClass", CFunctionPointer.class, boolean.class);

    private final ResolvedJavaField hubCompanionArrayHubField;
    private final ResolvedJavaField hubCompanionClassInitializationInfo;
    private final ResolvedJavaField hubCompanionInterfacesEncoding;
    private final ResolvedJavaField hubCompanionAnnotationsEnumConstantsReference;
    private final ResolvedJavaField hubCompanionInterpreterType;
    private final SVMImageLayerLoader layerLoader;

    private static final class MetadataInitializationReason extends ScanReason {
        private static final String PREFIX = "Metadata initialization for ";
        private static final String SUFFIX = " triggered from class com.oracle.svm.hosted.analysis.DynamicHubInitializer";

        private final AnalysisType type;

        private MetadataInitializationReason(AnalysisType type) {
            super(null, null);
            this.type = type;
        }

        @Override
        public String toString() {
            return PREFIX + type.toJavaName() + SUFFIX;
        }
    }

    public DynamicHubInitializer(BigBang bb) {
        this.bb = bb;
        this.metaAccess = bb.getMetaAccess();
        this.hostVM = (SVMHost) bb.getHostVM();
        this.constantReflection = bb.getConstantReflectionProvider();
        this.symbolEncoder = SymbolEncoder.singleton();

        this.interfacesEncodings = new ConcurrentHashMap<>();
        ResolvedJavaType dynamicHubCompanionType = GuestAccess.get().lookupType(DynamicHubCompanion.class);
        hubCompanionArrayHubField = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "arrayHub");
        hubCompanionClassInitializationInfo = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "classInitializationInfo");
        hubCompanionInterfacesEncoding = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "interfacesEncoding");
        hubCompanionAnnotationsEnumConstantsReference = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "enumConstantsReference");
        hubCompanionInterpreterType = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "interpreterType");
        layerLoader = HostedImageLayerBuildingSupport.singleton().getLoader();
    }

    public void initializeMetaData(ImageHeapScanner heapScanner, AnalysisType type) {
        assert type.isReachable() : "Type " + type.toJavaName(true) + " is not marked as reachable.";

        AnalysisError.guarantee(!BuildPhaseProvider.isAnalysisFinished(), "Initializing type metadata after analysis for %s.", type.toJavaName(true));

        JavaConstant hub = hostVM.dynamicHubConstant(type);
        JavaConstant companion = companion(hub);
        ScanReason reason = new MetadataInitializationReason(type);
        /*
         * Since the javaClass is java.lang.Object for BaseLayerTypes, the java.lang package would
         * be registered in the wrong class loader.
         */
        if (!(type.getWrapped() instanceof BaseLayerType) && !type.isArray() && !type.isPrimitive()) {
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                registerLayerPackage(heapScanner, OriginalClassProvider.getJavaClass(type), hostVM.dynamicHub(type), reason);
            } else {
                JavaConstant packageName = guest.invoke(getPackageName, hub);
                HostedClassLoaderPackageManagement.singleton().registerGuestPackage(OriginalClassProvider.getOriginalType(type), packageName, map -> heapScanner.rescanConstant(map, reason));
            }
        }

        boolean rescan = shouldRescanHub(heapScanner, hub, reason);

        /*
         * Start by rescanning the hub itself. This ensures the correct scan reason in case this is
         * the first time we see this hub.
         */
        if (rescan) {
            heapScanner.rescanConstant(hub, reason);
        }

        buildClassInitializationInfo(heapScanner, type, hub, companion, rescan, reason);

        if (type.getJavaKind() == JavaKind.Object) {
            if (type.isArray()) {
                JavaConstant componentHub = hostVM.dynamicHubConstant(type.getComponentType());
                JavaConstant componentCompanion = companion(componentHub);
                AnalysisError.guarantee(read(componentCompanion, hubCompanionArrayHubField).isNull(), "Array hub already initialized for %s.", type.getComponentType().toJavaName(true));
                guest.invoke(setArrayHub, componentHub, hub);
                if (shouldRescanHub(heapScanner, componentHub, reason)) {
                    heapScanner.rescanFieldConstant(componentCompanion, hubCompanionArrayHubField, reason);
                }
            }

            fillInterfaces(type, hub);
            if (rescan) {
                heapScanner.rescanFieldConstant(companion, hubCompanionInterfacesEncoding, reason);
            }

            /* Support for Java enumerations. */
            if (type.isEnum()) {
                AnalysisError.guarantee(read(companion, hubCompanionAnnotationsEnumConstantsReference).isNull(), "Enum constants already initialized for %s.", type.toJavaName(true));
                JavaConstant javaClass = guest.getProviders().getConstantReflection().asJavaClass(OriginalClassProvider.getOriginalType(type));
                if (!hostVM.getClassInitializationSupport().maybeInitializeAtBuildTime(type)) {
                    guest.invoke(guest.lookupMethod(hubType, "initEnumConstantsAtRuntime", Class.class), hub, javaClass);
                } else {
                    guest.invoke(guest.lookupMethod(hubType, "initEnumConstants", Enum[].class), hub, retrieveEnumConstantArray(type, javaClass));
                }
                if (rescan) {
                    heapScanner.rescanFieldConstant(companion, hubCompanionAnnotationsEnumConstantsReference, reason);
                }
            }
        }

        if (RuntimeClassLoading.isSupported()) {
            DynamicHub interpreterHub = hostVM.dynamicHub(type);
            ResolvedJavaType interpreterType = InterpreterHostedSupport.singleton().createInterpreterType(interpreterHub, type);
            DynamicHubUtils.setInterpreterType(interpreterHub, interpreterType);
            heapScanner.rescanFieldConstant(companion, hubCompanionInterpreterType, reason);
            heapScanner.rescanObject(CremaSupport.singleton().getAllDeclaredMethods(interpreterType), reason);
        }
    }

    private JavaConstant read(JavaConstant receiver, ResolvedJavaField field) {
        return guest.getProviders().getConstantReflection().readFieldValue(field, receiver);
    }

    private JavaConstant companion(JavaConstant hub) {
        return read(hub, companionField);
    }

    /**
     * The hub should not be rescanned directly if it is from the base layer, as it would try to
     * access the constant again, which would trigger the dynamic hub initialization again. The hub
     * has to be rescanned after the initialization is finished. This will be simplified by
     * GR-60254.
     */
    private boolean shouldRescanHub(ImageHeapScanner heapScanner, JavaConstant hub, ScanReason reason) {
        if (hostVM.buildingExtensionLayer()) {
            ImageHeapConstant hubConstant = (ImageHeapConstant) heapScanner.createImageHeapConstant(hub, reason);
            return hubConstant == null || !hubConstant.isInSharedLayer();
        }
        return true;
    }

    /**
     * For reachable classes, register class's package in appropriate class loader.
     */
    private void registerLayerPackage(ImageHeapScanner heapScanner, Class<?> javaClass, DynamicHub hub, ScanReason reason) {
        /*
         * Due to using {@link NativeImageSystemClassLoader}, a class's ClassLoader during runtime
         * may be different from the class used to load it during native-image generation.
         */
        Package packageValue = javaClass.getPackage();
        /* Array types, primitives and void don't have a package. */
        if (packageValue != null) {
            ClassLoader classloader = javaClass.getClassLoader();
            if (classloader == null) {
                classloader = BootLoaderSupport.getBootLoader();
            }
            ClassLoader runtimeClassLoader = ClassLoaderFeature.getRuntimeClassLoader(classloader);
            VMError.guarantee(runtimeClassLoader != null, "Class loader missing for class %s", hub.getName());
            String packageName = hub.getPackageName();
            if (symbolEncoder instanceof IdentitySymbolEncoder) {
                assert packageName.equals(packageValue.getName()) : Assertions.errorMessage("Package name mismatch:", packageName, packageValue.getName());
            }
            HostedClassLoaderPackageManagement.singleton().registerPackage(runtimeClassLoader, packageName, packageValue, object -> heapScanner.rescanObject(object, reason));
        }
    }

    private JavaConstant retrieveEnumConstantArray(AnalysisType type, JavaConstant javaClass) {
        /*
         * We want to retrieve the enum constant array that is maintained as a private static field
         * in the enumeration class. We do not want a copy because that would mean we have the array
         * twice in the native image: as the static field, and in the enumConstant field of
         * DynamicHub. The only way to get the original value is via a reflective field access, and
         * we even have to guess the field name.
         */
        AnalysisField found = null;
        for (ResolvedJavaField javaField : type.getStaticFields()) {
            AnalysisField f = (AnalysisField) javaField;
            if (f.getName().endsWith("$VALUES")) {
                if (found != null) {
                    /*
                     * Enumeration has more than one static field with enumeration values. Bailout
                     * and use Class.getEnumConstants() to get the value instead.
                     */
                    found = null;
                    break;
                }
                found = f;
            }
        }
        if (found == null) {
            /*
             * We could not find a unique $VALUES field, so we use the value returned by
             * Class.getEnumConstants(). This is not ideal since Class.getEnumConstants() returns a
             * copy of the array, so we will have two arrays with the same content in the image
             * heap, but it is better than failing image generation.
             */
            return guest.invoke(guest.lookupMethod(guest.elements.java_lang_Class, "getEnumConstants"), javaClass);
        }
        JavaConstant array = constantReflection.readFieldValue(found, null);
        JavaConstant values = array instanceof ImageHeapConstant heap ? heap.getHostedObject() : array;
        assert values != null && values.isNonNull();
        return values;
    }

    private void buildClassInitializationInfo(ImageHeapScanner heapScanner, AnalysisType type, JavaConstant hub, JavaConstant companion, boolean rescan, ScanReason reason) {
        AnalysisError.guarantee(read(companion, hubCompanionClassInitializationInfo).isNull(), "Class initialization info already computed for %s.", type.toJavaName(true));
        JavaConstant info;
        if (type.getWrapped() instanceof BaseLayerType) {
            info = guest.getSnippetReflection().forObject(layerLoader.getClassInitializationInfo(type));
        } else {
            boolean hasInitializer = type.getClassInitializer() != null;
            boolean typeReachedTracked = ClassInitializationSupport.singleton().requiresInitializationNodeForTypeReached(type);
            boolean initializedOrSimulated = SimulateClassInitializerSupport.singleton().trySimulateClassInitializer(bb, type);

            if (initializedOrSimulated) {
                info = buildTimeInitializationInfo(FullyInitialized, hasInitializer, typeReachedTracked);
            } else {
                info = buildRuntimeInitializationInfo(type, hasInitializer, typeReachedTracked);
            }
            VMError.guarantee(!type.isInSharedLayer() || layerLoader.isInitializationInfoStable(type, guest.asHostObject(ClassInitializationInfo.class, info)));
        }
        guest.invoke(setInitializationInfo, hub, info);
        if (rescan) {
            heapScanner.rescanFieldConstant(companion, hubCompanionClassInitializationInfo, reason);
        }
    }

    private JavaConstant buildTimeInitializationInfo(InitState state, boolean hasInitializer, boolean tracked) {
        ResolvedJavaType stateType = guest.lookupType(InitState.class);
        stateType.initialize();
        JavaConstant initState = JVMCIReflectionUtil.readStaticField(stateType, state.name());
        return guest.invokeStatic(buildTimeInfo, initState, JavaConstant.forBoolean(hasInitializer), JavaConstant.forBoolean(tracked));
    }

    private JavaConstant runtimeInitializationInfo(MethodPointer initializer, boolean tracked) {
        return guest.invokeStatic(runtimeInfo, MethodRefSupport.asGuestReference(initializer), JavaConstant.forBoolean(tracked));
    }

    private JavaConstant buildRuntimeInitializationInfo(AnalysisType type, boolean hasInitializer, boolean typeReachedTracked) {
        assert !type.isInitialized();
        try {
            /*
             * Check if there are any linking errors. This method throws an error even if linking
             * already failed in a previous attempt.
             */
            type.link();
        } catch (VerifyError e) {
            /* Synthesize a VerifyError to be thrown at run time. */
            AnalysisMethod throwVerifyError = metaAccess.lookupJavaMethod(ExceptionSynthesizer.throwExceptionMethod(VerifyError.class));
            bb.addRootMethod(throwVerifyError, true, "Class initialization error, registered in " + DynamicHubInitializer.class);
            return runtimeInitializationInfo(MethodRefSupport.createMethodPointer(throwVerifyError), typeReachedTracked);
        } catch (Throwable t) {
            /*
             * All other linking errors will be reported as NoClassDefFoundError when initialization
             * is attempted at run time.
             */
            return buildTimeInitializationInfo(InitializationError, hasInitializer, typeReachedTracked);
        }

        /*
         * Now we now that there are no linking errors, we can register the class initialization
         * information.
         */
        assert type.isLinked();
        MethodPointer classInitializerFunction = null;
        AnalysisMethod classInitializer = type.getClassInitializer();
        if (classInitializer != null) {
            assert classInitializer.getCode() != null;
            bb.addRootMethod(classInitializer, true, "Class initialization, registered in " + DynamicHubInitializer.class);
            classInitializerFunction = MethodRefSupport.createMethodPointer(classInitializer);
        }
        return runtimeInitializationInfo(classInitializerFunction, typeReachedTracked);
    }

    class InterfacesEncodingKey {
        final AnalysisType[] aInterfaces;

        InterfacesEncodingKey(AnalysisType[] aInterfaces) {
            this.aInterfaces = aInterfaces;
        }

        JavaConstant createHubs() {
            JavaConstant[] hubs = new JavaConstant[aInterfaces.length];
            for (int i = 0; i < hubs.length; i++) {
                hubs[i] = hostVM.dynamicHubConstant(aInterfaces[i]);
            }
            return guest.asArrayConstant(hubType, hubs);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof InterfacesEncodingKey && Arrays.equals(aInterfaces, ((InterfacesEncodingKey) obj).aInterfaces);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(aInterfaces);
        }
    }

    /**
     * Fill array returned by Class.getInterfaces().
     */
    private void fillInterfaces(AnalysisType type, JavaConstant hub) {
        AnalysisError.guarantee(read(companion(hub), hubCompanionInterfacesEncoding).isNull(), "Interfaces already computed for %s.", type.toJavaName(true));
        AnalysisType[] aInterfaces = type.getInterfaces();
        if (aInterfaces.length == 0) {
            guest.invoke(setInterfaces, hub, JavaConstant.NULL_POINTER);
        } else if (aInterfaces.length == 1) {
            guest.invoke(setInterfaces, hub, hostVM.dynamicHubConstant(aInterfaces[0]));
        } else {
            /*
             * Many interfaces arrays are the same, e.g., all arrays implement the same two
             * interfaces. We want to avoid duplicate arrays with the same content in the native
             * image heap.
             */
            guest.invoke(setInterfaces, hub, interfacesEncodings.computeIfAbsent(new InterfacesEncodingKey(aInterfaces), InterfacesEncodingKey::createHubs));
        }
    }

}
