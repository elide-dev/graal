/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import static com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import static com.oracle.svm.interpreter.hosted.InterpreterFeature.assertionsEnabled;
import static com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod.VTBL_NO_DISPATCH;
import static com.oracle.svm.util.GuestAnnotationAccess.newAnnotationValue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.Pointer;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.code.SubstrateBackendWithAssembler;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport;
import com.oracle.svm.core.interpreter.InterpreterJNIFieldIds;
import com.oracle.svm.core.interpreter.InterpreterJNIMethodIds;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.core.jni.CallVariant;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.NativeImageOptions;
import com.oracle.svm.hosted.classloading.RuntimeClassLoadingFeature;
import com.oracle.svm.hosted.code.CEntryPointCallStubSupport;
import com.oracle.svm.hosted.code.CEntryPointData;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedInstanceClass;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.interpreter.CremaSupportImpl;
import com.oracle.svm.interpreter.InterpreterForeignFunctionsSupportImpl;
import com.oracle.svm.interpreter.InterpreterStubSection;
import com.oracle.svm.interpreter.hosted.jni.InterpreterJNIUpcallWrapperMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaField;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaType;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.jvmci.shared.meta.DeoptStub;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;

/**
 * In this mode the interpreter is used to execute previously (= image build-time) unknown methods,
 * i.e. methods that are loaded or created at run-time.
 */

@Platforms(Platform.HOSTED_ONLY.class)
@AutomaticallyRegisteredFeature
public class CremaFeature implements InternalFeature {
    private static final String VTABLE_HOLDER_FIELD = "vtableHolder";

    private AnalysisMethod enterVTableInterpreterStub;
    private AnalysisMethod enterDirectInterpreterStub;
    private AnalysisMethod enterInterpreterForFFMUpcall;
    private AnalysisMethod enterInterpreterJNIUpcallVarargsVirtualWrapper;
    private AnalysisMethod enterInterpreterJNIUpcallArrayVirtualWrapper;
    private AnalysisMethod enterInterpreterJNIUpcallVaListVirtualWrapper;
    private AnalysisMethod enterInterpreterJNIUpcallVarargsNonVirtualWrapper;
    private AnalysisMethod enterInterpreterJNIUpcallArrayNonVirtualWrapper;
    private AnalysisMethod enterInterpreterJNIUpcallVaListNonVirtualWrapper;

    /** Constructors registered as roots by {@link #keepInlinedSuperConstructorsCompiled}. */
    private final Set<AnalysisMethod> rootedSuperConstructors = new HashSet<>();
    private Set<AnalysisMethod> retainedSuperConstructors;

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return RuntimeClassLoading.isSupported();
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(InterpreterFeature.class, RuntimeClassLoadingFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(CremaSupport.class, new CremaSupportImpl());
        GuestImageSingletonSupport.installRuntimeInstance(CremaSupportImpl.class, CremaSupport.class);
        VMError.guarantee(!RuntimeClassLoading.isSupported() || ClassRegistries.respectClassLoader());
        if (SubstrateOptions.isForeignAPIEnabled()) {
            ImageSingletons.add(InterpreterForeignFunctionsSupport.class, new InterpreterForeignFunctionsSupportImpl());
            GuestImageSingletonSupport.installRuntimeInstance(InterpreterForeignFunctionsSupportImpl.class, InterpreterForeignFunctionsSupport.class);
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        FeatureImpl.BeforeAnalysisAccessImpl accessImpl = (FeatureImpl.BeforeAnalysisAccessImpl) access;
        try {
            var metaAccess = accessImpl.getMetaAccess();
            AnalysisType declaringClass = metaAccess.lookupJavaType(InterpreterStubSection.class);

            enterVTableInterpreterStub = (AnalysisMethod) JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, declaringClass,
                            "enterVTableInterpreterStub", int.class, Pointer.class);
            accessImpl.registerAsRoot(enterVTableInterpreterStub, true, "stub for interpreter");

            enterDirectInterpreterStub = (AnalysisMethod) JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, declaringClass,
                            "enterDirectInterpreterStub", InterpreterResolvedJavaMethod.class, Pointer.class);
            accessImpl.registerAsRoot(enterDirectInterpreterStub, true, "stub for interpreter");

            if (InterpreterForeignFunctionsSupport.isAvailable()) {
                if (GuestAccess.get().isFullyIsolated()) {
                    /* Even an image without a direct FFM caller installs an upcall entry point. */
                    accessImpl.rescanConstant(GuestImageSingletonSupport.lookup(InterpreterForeignFunctionsSupport.class), new OtherReason("Crema foreign upcall support"));
                }
                AnalysisMethod enterInterpreterForFFMUpcallTarget = (AnalysisMethod) JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, declaringClass,
                                "enterInterpreterForFFMUpcall", Pointer.class, Isolate.class, Pointer.class);
                CEntryPointData entryPointData = CEntryPointData.create(enterInterpreterForFFMUpcallTarget);
                enterInterpreterForFFMUpcall = CEntryPointCallStubSupport.singleton().registerStubForMethod(enterInterpreterForFFMUpcallTarget, () -> entryPointData, List.of(
                                newAnnotationValue(DeoptStub.class, "stubType", DeoptStub.StubType.InterpreterFFMUpcallStub)));
            }

            access.registerAsInHeap(InterpreterJNIFieldIds.InterpreterJNIStaticFieldId.class);
            access.registerAsInHeap(InterpreterJNIMethodIds.InterpreterJNIMethodId.class);

            CEntryPointData unpublished = CEntryPointData.createCustomUnpublished();
            enterInterpreterJNIUpcallVarargsVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.VARARGS, false, unpublished);
            enterInterpreterJNIUpcallArrayVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.ARRAY, false, unpublished);
            enterInterpreterJNIUpcallVaListVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.VA_LIST, false, unpublished);
            enterInterpreterJNIUpcallVarargsNonVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.VARARGS, true, unpublished);
            enterInterpreterJNIUpcallArrayNonVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.ARRAY, true, unpublished);
            enterInterpreterJNIUpcallVaListNonVirtualWrapper = registerInterpreterJNIUpcallWrapperMethod(accessImpl, CallVariant.VA_LIST, true, unpublished);

            AnalysisType invokers = accessImpl.findTypeByName("java.lang.invoke.Invokers$Holder");
            for (AnalysisMethod invokersMethod : invokers.getDeclaredMethods(false)) {
                accessImpl.registerAsRoot(invokersMethod, false, "Used by method handles with crema");
            }

            registerReflectionEntryPoints(accessImpl);
        } catch (NoSuchMethodError e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    /**
     * The core reflection entry points ({@code Method.invoke}, {@code Constructor.newInstance} and
     * the {@code get} and {@code set} methods of {@code Field}) are how run-time loaded code reaches
     * members it does not link against, and are public {@code @ForceInline} methods. Image code
     * that never uses one of them leaves it without compiled code, which the interpreter needs to
     * call it, so keep them all compiled (see {@link #keepInlineOnlyApiMethodsCompiled}).
     */
    private static void registerReflectionEntryPoints(FeatureImpl.BeforeAnalysisAccessImpl access) {
        for (Class<?> reflectionClass : List.of(Method.class, Constructor.class, Field.class)) {
            for (AnalysisMethod method : access.getMetaAccess().lookupJavaType(reflectionClass).getDeclaredMethods(false)) {
                if (method.isPublic() && access.getHostVM().hasAlwaysInlineDirective(method)) {
                    access.registerAsRoot(method, true, "Reflection entry point that run-time loaded code calls through its compiled code");
                }
            }
        }
    }

    private static AnalysisMethod registerInterpreterJNIUpcallWrapperMethod(FeatureImpl.BeforeAnalysisAccessImpl access, CallVariant callVariant, boolean nonVirtual, CEntryPointData entryPointData) {
        InterpreterJNIUpcallWrapperMethod wrapper = new InterpreterJNIUpcallWrapperMethod(callVariant, nonVirtual, access.getUniverse().getOriginalMetaAccess(), access.getBigBang()
                        .getWordTypes());
        AnalysisMethod analysisWrapper = access.getUniverse().lookup(wrapper);
        access.getBigBang().addRootMethod(analysisWrapper, true, "Registered in " + CremaFeature.class);
        analysisWrapper.registerAsNativeEntryPoint(entryPointData);
        return analysisWrapper;
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        AnalysisUniverse aUniverse = ((FeatureImpl.AfterAnalysisAccessImpl) access).getUniverse();
        InterpreterHostedSupportImpl metadata = InterpreterHostedSupportImpl.singleton();

        keepSuperConstructorsCompiled(aUniverse, metadata);
        keepInlineOnlyApiMethodsCompiled(aUniverse, metadata);

        if (assertionsEnabled()) {
            for (AnalysisType analysisType : aUniverse.getTypes()) {
                if (!analysisType.isReachable()) {
                    continue;
                }
                assert metadata.hasType(analysisType) : "type is reachable but not part of interpreter universe: " + analysisType;
            }
        }
    }

    /**
     * Whether run-time loaded subclasses of the declaring class can call {@code method} as their
     * super constructor.
     */
    private static boolean isSuperConstructorCandidate(AnalysisMethod method) {
        if (!method.isConstructor() || method.isPrivate()) {
            return false;
        }
        AnalysisType declaringClass = method.getDeclaringClass();
        return !declaringClass.isFinalFlagSet() && !declaringClass.isHidden();
    }

    /**
     * A class loaded at run time can extend any non-final image class, and its constructors must
     * then call a constructor of that class. The interpreter calls an image method through the
     * method's compiled code, because image methods keep no bytecodes; so a constructor that image
     * code calls must keep compiled code of its own, even when every image caller inlines it (the
     * usual fate of a trivial constructor), or a run-time loaded subclass could not be instantiated
     * (elide-dev/runtime#2508).
     * <p>
     * Inlining before analysis leaves such a constructor reachable but never invoked on its own,
     * with no graph the compile queue could compile. Registering it as a root here makes the
     * analysis parse it, and the compile queue then compiles it as an entry point. A special-invoke
     * root links only once the analysis sees an instance of the declaring class or of a subclass,
     * which it may never do (the inlined allocation may have been dead), so the constructor is
     * registered as implementation-invoked outright, as {@link BigBang#forcedAddRootMethod} does
     * for the constructors of abstract classes: run-time class loading implies the open type world,
     * whose analysis saturates the flows of such a method, so its code is sound for any subclass.
     * Constructors that image code never calls are left alone: calling one raises a
     * {@link NoSuchMethodError} that names the metadata which keeps it.
     *
     * @return whether a root was registered, which requires another analysis iteration
     */
    private boolean keepInlinedSuperConstructorsCompiled(FeatureImpl.DuringAnalysisAccessImpl access) {
        boolean added = false;
        for (AnalysisMethod method : access.getUniverse().getMethods()) {
            if (isSuperConstructorCandidate(method) && method.isInlined() && !method.isSimplyImplementationInvoked() && !method.isDirectRootMethod() && rootedSuperConstructors.add(method)) {
                String reason = "Constructor of a subclassable image class that image code inlines; run-time loaded subclasses call it";
                access.getBigBang().forcedAddRootMethod(method, true, reason);
                method.registerAsImplementationInvoked(reason);
                added = true;
            }
        }
        return added;
    }

    /**
     * The compile queue compiles a method only when compiled code still calls it after inlining, so
     * a constructor that the analysis linked can still end up without compiled code of its own.
     * Compile the super constructor candidates the analysis linked on their own, see
     * {@link #keepInlinedSuperConstructorsCompiled}.
     */
    private void keepSuperConstructorsCompiled(AnalysisUniverse aUniverse, InterpreterHostedSupportImpl metadata) {
        if (NativeImageOptions.PrintMethodHistogram.getValue()) {
            retainedSuperConstructors = new HashSet<>();
        }
        for (AnalysisMethod method : aUniverse.getMethods()) {
            if (isSuperConstructorCandidate(method) && method.isSimplyImplementationInvoked() && metadata.hasMethod(method)) {
                SubstrateCompilationDirectives.singleton().registerForcedCompilation(method);
                if (retainedSuperConstructors != null) {
                    retainedSuperConstructors.add(method);
                }
            }
        }
    }

    /**
     * Whether code loaded at run time can link against {@code method} without special access: a
     * public or protected method of a public class in a package that its module exports to all
     * modules (every package of an unnamed module is exported).
     */
    private static boolean isExportedApi(AnalysisMethod method) {
        if (!method.isPublic() && !method.isProtected()) {
            return false;
        }
        AnalysisType declaringClass = method.getDeclaringClass();
        return declaringClass.isPublic() && JVMCIReflectionUtil.getModule(declaringClass).isExported(JVMCIReflectionUtil.getPackageName(declaringClass));
    }

    /**
     * Image methods with an always-inline directive ({@code @ForceInline} in the JDK, such as
     * {@code Method.invoke}, {@code Field.getInt}, {@code Constructor.newInstance} or the accessors
     * of {@code sun.misc.Unsafe}) are inlined into every image caller, so the compile queue, which
     * compiles a method only when compiled code still calls it after inlining, never compiles them
     * on their own. The interpreter calls an image method through the method's compiled code,
     * because image methods keep no bytecodes, so code loaded at run time that calls such a method
     * would get a {@link NoSuchMethodError} although the image calls it too (elide-dev/graal#161).
     * Compile the ones that the analysis linked and that run-time loaded code can link against
     * (exported API, see {@link #isExportedApi}) on their own as well.
     */
    private static void keepInlineOnlyApiMethodsCompiled(AnalysisUniverse aUniverse, InterpreterHostedSupportImpl metadata) {
        for (AnalysisMethod method : aUniverse.getMethods()) {
            if (method.isSimplyImplementationInvoked() && aUniverse.hostVM().hasAlwaysInlineDirective(method) && isExportedApi(method) && metadata.hasMethod(method)) {
                SubstrateCompilationDirectives.singleton().registerForcedCompilation(method);
            }
        }
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess access) {
        FeatureImpl.DuringAnalysisAccessImpl accessImpl = (FeatureImpl.DuringAnalysisAccessImpl) access;
        if (keepInlinedSuperConstructorsCompiled(accessImpl)) {
            accessImpl.requireAnalysisIteration();
        }
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        FeatureImpl.BeforeCompilationAccessImpl accessImpl = (FeatureImpl.BeforeCompilationAccessImpl) access;
        HostedUniverse hUniverse = accessImpl.getUniverse();
        ScanReason reason = new OtherReason("Manual rescan triggered before compilation from " + CremaFeature.class);
        ResolvedJavaField vtableHolderField = JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupType(InterpreterResolvedObjectType.class), VTABLE_HOLDER_FIELD);
        GuestInterpreterMetadata guestMetadata = InterpreterHostedSupportImpl.singleton().guestMetadata();
        if (guestMetadata != null) {
            guestMetadata.prepareDispatch(accessImpl, vtableHolderField, reason);
            installGuestEntryPoints(accessImpl, hUniverse);
            return;
        }

        BuildTimeInterpreterUniverse iUniverse = BuildTimeInterpreterUniverse.singleton();
        for (HostedMethod method : hUniverse.getMethods()) {
            InterpreterResolvedJavaMethod iMethod = iUniverse.getMethod(method);
            if (iMethod != null) {
                int index = interpreterVTableIndex(method);
                if (index != InterpreterResolvedJavaMethod.VTBL_UNINITIALIZED) {
                    iMethod.setVTableIndex(index);
                }
            }
        }
        for (HostedType hType : hUniverse.getTypes()) {
            iUniverse.mirrorSVMVTable(hType, objectType -> accessImpl.getHeapScanner().rescanField(objectType, vtableHolderField, reason));
        }

        InterpreterFeature.prepareSignatures();

        accessImpl.registerAsImmutable(CremaSupport.singleton());
        CremaSupport.singleton().setEnterDirectInterpreterStubEntryPoint(MethodRefSupport.createMethodPointer(hUniverse.lookup(enterDirectInterpreterStub)));
        if (InterpreterForeignFunctionsSupport.isAvailable()) {
            accessImpl.registerAsImmutable(InterpreterForeignFunctionsSupport.singleton());
            InterpreterForeignFunctionsSupport.singleton().setUpcallStubPointer(MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterForFFMUpcall)));
        }
        InterpreterSupport.singleton().setInterpreterJNIUpcallWrapperEntryPoints(MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallVarargsVirtualWrapper)),
                        MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallArrayVirtualWrapper)),
                        MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallVaListVirtualWrapper)),
                        MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallVarargsNonVirtualWrapper)),
                        MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallArrayNonVirtualWrapper)),
                        MethodRefSupport.createMethodPointer(hUniverse.lookup(enterInterpreterJNIUpcallVaListNonVirtualWrapper)));
    }

    static int interpreterVTableIndex(HostedMethod method) {
        if (method.hasVTableIndex()) {
            return method.getVTableIndex();
        }
        /* A private or final instance method can still be called with VTABLE_LOOKUP. */
        if (!(method.isStatic() || method.isConstructor()) && (method.isPrivate() || method.isFinal() || method.getDeclaringClass().isFinalFlagSet())) {
            return VTBL_NO_DISPATCH;
        }
        return InterpreterResolvedJavaMethod.VTBL_UNINITIALIZED;
    }

    private void installGuestEntryPoints(FeatureImpl.BeforeCompilationAccessImpl access, HostedUniverse universe) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant crema = GuestImageSingletonSupport.lookup(CremaSupport.class);
        access.registerAsImmutable(crema);
        guest.invoke(guest.lookupMethod(guest.lookupType(CremaSupport.class), "setEnterDirectInterpreterStubEntryPoint", CFunctionPointer.class), crema,
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterDirectInterpreterStub)));
        if (InterpreterForeignFunctionsSupport.isAvailable()) {
            JavaConstant ffi = GuestImageSingletonSupport.lookup(InterpreterForeignFunctionsSupport.class);
            access.registerAsImmutable(ffi);
            guest.invoke(guest.lookupMethod(guest.lookupType(InterpreterForeignFunctionsSupport.class), "setUpcallStubPointer", CFunctionPointer.class), ffi,
                            MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterForFFMUpcall)));
        }
        var setWrappers = guest.lookupMethod(guest.lookupType(InterpreterSupport.class), "setInterpreterJNIUpcallWrapperEntryPoints",
                        CFunctionPointer.class, CFunctionPointer.class, CFunctionPointer.class, CFunctionPointer.class, CFunctionPointer.class, CFunctionPointer.class);
        guest.invoke(setWrappers, GuestImageSingletonSupport.lookup(InterpreterSupport.class),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallVarargsVirtualWrapper)),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallArrayVirtualWrapper)),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallVaListVirtualWrapper)),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallVarargsNonVirtualWrapper)),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallArrayNonVirtualWrapper)),
                        MethodRefSupport.createGuestMethodPointer(universe.lookup(enterInterpreterJNIUpcallVaListNonVirtualWrapper)));
    }

    /**
     * Record the actual retention decisions independently of the number of compiled callers.
     * Forced compilation can overlap with ordinary calls, so these sizes are not savings estimates.
     */
    private void reportSuperConstructors(FeatureImpl.AfterCompilationAccessImpl access) {
        ReportUtils.report("Crema super constructors", SubstrateOptions.reportsPath(), "crema_super_constructors", "txt", out -> {
            out.println("Code Size; Retention; Exported API; Abstract Holder; Method");
            access.getCompilationTasks().stream().filter(task -> !task.method.isDeoptTarget() && retainedSuperConstructors.contains(task.method.getWrapped()))
                            .sorted(Comparator.comparing(task -> task.method.format("%H.%n(%P)"))).forEach(task -> {
                                AnalysisMethod method = task.method.getWrapped();
                                String retention = rootedSuperConstructors.contains(method) ? "inlined-root" : "linked";
                                out.format("%8d; %s; %b; %b; %s%n", task.result.getTargetCodeSize(), retention, isExportedApi(method), method.getDeclaringClass().isAbstract(),
                                                task.method.format("%H.%n(%P)"));
                            });
        });
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        FeatureImpl.AfterCompilationAccessImpl accessImpl = (FeatureImpl.AfterCompilationAccessImpl) access;
        if (retainedSuperConstructors != null) {
            reportSuperConstructors(accessImpl);
        }
        BuildTimeInterpreterUniverse iUniverse = BuildTimeInterpreterUniverse.singleton();

        for (HostedType type : accessImpl.getUniverse().getTypes()) {
            if (type.isPrimitive() || type.isArray()) {
                continue;
            }
            InterpreterResolvedJavaType iType = iUniverse.getType(type.getWrapped());
            if (iType == null) {
                assert !type.getWrapped().isReachable() : "No interpreter type for " + type;
                continue;
            }

            // Setup fields info
            InterpreterResolvedObjectType objectType = (InterpreterResolvedObjectType) iType;
            initializeInterpreterFields(iUniverse, (HostedField[]) type.getStaticFields());
            if (!type.isInterface()) {
                HostedInstanceClass instanceClass = (HostedInstanceClass) type;
                objectType.setAfterFieldsOffset(instanceClass.getAfterFieldsOffset());
                initializeInterpreterFields(iUniverse, instanceClass.getInstanceFields(false));
            }
            objectType.sortDeclaredFields();
        }
    }

    private static void initializeInterpreterFields(BuildTimeInterpreterUniverse iUniverse, HostedField[] fields) {
        for (HostedField hostedField : fields) {
            InterpreterResolvedJavaField iField = iUniverse.getField(hostedField.getWrapped());
            if (iField == null) {
                assert !hostedField.isAccessed() : "No interpreter field for " + hostedField;
                continue;
            }
            if (iField.isArtificiallyReachable()) {
                VMError.guarantee(iField.isUnmaterializedConstant());
                continue;
            }
            iUniverse.initializeJavaFieldFromHosted(hostedField, iField);
        }
    }

    @Override
    public void afterAbstractImageCreation(AfterAbstractImageCreationAccess access) {
        FeatureImpl.AfterAbstractImageCreationAccessImpl accessImpl = ((FeatureImpl.AfterAbstractImageCreationAccessImpl) access);
        InterpreterStubSectionBuilder stubSection = ImageSingletons.lookup(InterpreterStubSectionBuilder.class);

        SubstrateBackend b = accessImpl.getRuntimeConfiguration().getBackendForNormalMethod();
        if (b instanceof SubstrateBackendWithAssembler<?> bAsm) {
            stubSection.createInterpreterVTableEnterStubSection(accessImpl.getImage(), bAsm);
        } else {
            throw VMError.shouldNotReachHere("Needs a backend with an assembler, it is not available with backend %s", b.getClass());
        }
    }

    @Override
    public void beforeImageWrite(BeforeImageWriteAccess access) {
        FeatureImpl.BeforeImageWriteAccessImpl accessImpl = (FeatureImpl.BeforeImageWriteAccessImpl) access;
        InterpreterStubSectionBuilder stubSection = ImageSingletons.lookup(InterpreterStubSectionBuilder.class);
        stubSection.markEnterStubPatch(accessImpl.getHostedUniverse().lookup(enterVTableInterpreterStub));
    }
}
