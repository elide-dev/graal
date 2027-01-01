/*
 * Copyright (c) 2015, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.meta;

import java.util.EnumSet;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.LocationIdentity;

import com.oracle.graal.pointsto.ObjectScanner;
import com.oracle.graal.pointsto.heap.AbstractImageHeapSnippetReflectionProvider;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.graal.pointsto.heap.TypedConstant;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.CalleeSavedRegisters;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.allocationprofile.AllocationSite;
import com.oracle.svm.core.cpufeature.RuntimeCPUFeatureCheckImpl;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.nodes.TLABObjectHeaderConstant;
import com.oracle.svm.core.graal.snippets.GCAllocationSupport;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.guest.staging.core.RuntimeCPUFeatureMask;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.core.meta.SubstrateObjectConstant;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.hosted.SubstrateBytecodeHandlerStubHelper.HandlerTable;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.core.common.spi.ForeignCallSignature;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.NonFoldingConstantNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.ZeroExtendNode;
import jdk.graal.compiler.replacements.AllocationSnippets.FillContent;
import jdk.graal.compiler.replacements.SnippetCounter;
import jdk.graal.compiler.replacements.SnippetIntegerHistogram;
import jdk.graal.compiler.replacements.SnippetObjectConstant;
import jdk.graal.compiler.replacements.Snippets;
import jdk.graal.compiler.word.WordTypes;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.code.CPUFeatureName;
import jdk.vm.ci.code.TargetDescription;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

public class HostedSnippetReflectionProvider extends AbstractImageHeapSnippetReflectionProvider implements SubstrateAllocationSnippets.AllocationCounterProvider {
    private final AnalysisMetaAccess metaAccess;
    private final SubstrateForeignCallsProvider foreignCalls;

    public HostedSnippetReflectionProvider(ImageHeapScanner heapScanner, WordTypes wordTypes, AnalysisMetaAccess metaAccess, SubstrateForeignCallsProvider foreignCalls) {
        super(heapScanner, wordTypes);
        this.metaAccess = metaAccess;
        this.foreignCalls = foreignCalls;
    }

    /**
     * A snippet receiver selects an implementation during inlining. Locations, thread-local keys,
     * and descriptors are inputs to compiler plugins. None of these objects belong in the guest heap.
     */
    private static final class BuilderSnippetConstant extends SnippetObjectConstant implements TypedConstant {
        private final AnalysisType type;

        BuilderSnippetConstant(Object value, AnalysisType type) {
            super(value);
            this.type = type;
        }

        @Override
        public AnalysisType getType() {
            return type;
        }
    }

    static boolean isSnippetCounter(Object object) {
        return object instanceof SnippetCounter || object instanceof SnippetIntegerHistogram || object instanceof SnippetCounter.Holder;
    }

    private static boolean isCompilerMetadata(Object object) {
        /* Intrinsic stubs use CPU feature sets as constant node parameters. */
        if (object instanceof EnumSet<?> features && !features.isEmpty() && features.iterator().next() instanceof CPUFeatureName) {
            return true;
        }
        if (isSnippetCounter(object)) {
            return true;
        }
        return object instanceof Snippets || object instanceof GCAllocationSupport || object instanceof LocationIdentity || object instanceof ForeignCallDescriptor ||
                        object instanceof FastThreadLocal;
    }

    @Override
    public JavaConstant forObject(Object object) {
        if (object instanceof HandlerTable table) {
            return getHeapScanner().createImageHeapConstant(table.array(), ObjectScanner.OtherReason.UNKNOWN);
        }
        if ((object instanceof JavaKind || object instanceof FillContent) && GuestAccess.get().isFullyIsolated()) {
            /*
             * Enum comparisons in snippets must use the same constants as getstatic in the VM
             * that parsed the snippet.
             */
            Enum<?> value = (Enum<?>) object;
            var type = GuestAccess.get().lookupType(value.getDeclaringClass());
            type.initialize();
            return getHeapScanner().createImageHeapConstant(JVMCIReflectionUtil.readStaticField(type, value.name()), ObjectScanner.OtherReason.UNKNOWN);
        }
        if (GuestAccess.get().isFullyIsolated() &&
                        (object instanceof ReservedRegisters || object instanceof CalleeSavedRegisters || object instanceof SubstrateTarget || object instanceof Architecture)) {
            // Generated @Fold plugins run in the builder. Their results must refer to the same
            // target as the register configurations in the application.
            // Use direct lookups here. Calling a @Fold accessor during bootstrap would embed
            // the native generator's own register configuration in these identity checks.
            JavaConstant constant;
            if (object instanceof ReservedRegisters) {
                VMError.guarantee(object == ImageSingletons.lookup(ReservedRegisters.class));
                constant = GuestImageSingletonSupport.lookup(ReservedRegisters.class);
            } else if (object instanceof CalleeSavedRegisters) {
                VMError.guarantee(object == ImageSingletons.lookup(CalleeSavedRegisters.class));
                constant = GuestImageSingletonSupport.lookup(CalleeSavedRegisters.class);
            } else {
                constant = GuestImageSingletonSupport.lookup(SubstrateTarget.class);
                if (object instanceof SubstrateTarget) {
                    VMError.guarantee(object == ImageSingletons.lookup(SubstrateTarget.class));
                } else {
                    VMError.guarantee(object == ImageSingletons.lookup(SubstrateTarget.class).arch);
                    constant = JVMCIReflectionUtil.readInstanceField(constant, GuestAccess.get().lookupType(TargetDescription.class), "arch");
                }
            }
            return getHeapScanner().createImageHeapConstant(constant, ObjectScanner.OtherReason.UNKNOWN);
        }
        if (object instanceof RuntimeCPUFeatureMask && GuestAccess.get().isFullyIsolated()) {
            // Both the intrinsic and the backend must address the same live field in the image.
            VMError.guarantee(object == RuntimeCPUFeatureCheckImpl.currentLayer().getRuntimeMask());
            return getHeapScanner().createImageHeapConstant(GuestImageSingletonSupport.lookup(RuntimeCPUFeatureMask.class), ObjectScanner.OtherReason.UNKNOWN);
        }
        if (isCompilerMetadata(object) && GuestAccess.get().isFullyIsolated()) {
            return new BuilderSnippetConstant(object, metaAccess.lookupJavaType(object.getClass()));
        }
        return super.forObject(object);
    }

    @Override
    public JavaConstant internString(JavaConstant receiver) {
        JavaConstant string = receiver instanceof ImageHeapConstant constant ? constant.getHostedObject() : receiver;
        if (string == null) {
            return null;
        }
        // Intern the original guest object. A copy can change identity on the first call.
        GuestAccess guest = GuestAccess.get();
        JavaConstant interned = guest.invoke(guest.lookupMethod(guest.elements.java_lang_String, "intern"), string);
        return getHeapScanner().createImageHeapConstant(interned, ObjectScanner.OtherReason.UNKNOWN);
    }

    @Override
    public JavaConstant createAllocationCounter(String siteName, String className, String counterName) {
        GuestAccess guest = GuestAccess.get();
        var create = guest.lookupMethod(guest.lookupType(AllocationSite.class), "createCounter", String.class, String.class, String.class);
        JavaConstant counter = guest.invokeStatic(create, guest.asGuestString(siteName), guest.asGuestString(className), guest.asGuestString(counterName));
        return getHeapScanner().createImageHeapConstant(counter, ObjectScanner.OtherReason.UNKNOWN);
    }

    @Override
    public ValueNode forTLABObjectHeader(JavaConstant hub, StructuredGraph graph) {
        int constantHeaderSize = Heap.getHeap().getObjectHeader().constantHeaderSize();
        if (constantHeaderSize < 0) {
            return null;
        }
        if (DeoptimizationSupport.enabled() && SubstrateCompilationDirectives.isDeoptTarget(graph.method())) {
            /*
             * This implies the existence of alternative entry points of the method. Since the
             * object header constant is a floating node, if it moves to before a method entry, we
             * lose its value if the method starts executing at that entry because it is not in the
             * frame state.
             */
            return null;
        }

        JavaConstant constant = new TLABObjectHeaderConstant(hub, constantHeaderSize);
        ValueNode res = NonFoldingConstantNode.create(constant, graph);
        if (constantHeaderSize == Integer.BYTES) {
            res = graph.addOrUniqueWithInputs(ZeroExtendNode.create(res, Long.SIZE, NodeView.DEFAULT));
        }
        return res;
    }

    /**
     * Descriptors in static fields of snippet holders are initialized separately in each VM.
     * Resolve the registered linkage so the plugin uses the builder's memory effects and target.
     */
    private SubstrateForeignCallDescriptor lookupForeignCall(GuestAccess guest, JavaConstant descriptor) {
        var signature = JVMCIReflectionUtil.readInstanceField(descriptor, guest.lookupType(ForeignCallDescriptor.class), "signature");
        String name = guest.asHostString(JVMCIReflectionUtil.readInstanceField(signature, guest.lookupType(ForeignCallSignature.class), "name"));
        var holder = JVMCIReflectionUtil.readInstanceField(descriptor, guest.lookupType(SubstrateForeignCallDescriptor.class), "declaringClass");
        var declaringType = guest.getProviders().getConstantReflection().asJavaType(holder);
        SubstrateForeignCallDescriptor result = null;
        for (var linkage : foreignCalls.getForeignCalls()) {
            var candidate = linkage.getDescriptor();
            if (candidate.getName().equals(name) && guest.lookupType(candidate.getDeclaringClass()).equals(declaringType)) {
                VMError.guarantee(result == null || result == candidate, "Ambiguous foreign call %s.%s", declaringType, name);
                result = candidate;
            }
        }
        VMError.guarantee(result != null, "Unregistered foreign call %s.%s", declaringType, name);
        return result;
    }

    @Override
    protected <T> T asObjectFromUnwrapped(Class<T> type, JavaConstant constant) {
        if (constant instanceof BuilderSnippetConstant snippet) {
            return snippet.asObject(type);
        }
        if (constant.getJavaKind().isObject() && !constant.isNull() && !(constant instanceof PatchedWordConstant)) {
            GuestAccess guest = GuestAccess.get();
            if (guest.isFullyIsolated()) {
                // Intrinsic arguments such as JavaKind and Stride are compiler enums in both VMs.
                var guestType = guest.getProviders().getMetaAccess().lookupJavaType(constant);
                if (guestType.isEnum() && guestType.toClassName().equals(type.getName())) {
                    String module = guest.getModule(guestType).getName();
                    if ("jdk.internal.vm.ci".equals(module) || "jdk.graal.compiler".equals(module)) {
                        return guest.asSafeHostObject(type, constant);
                    }
                }
                if ((type == ForeignCallDescriptor.class || type == SubstrateForeignCallDescriptor.class) &&
                                guestType.equals(guest.lookupType(SubstrateForeignCallDescriptor.class))) {
                    return type.cast(lookupForeignCall(guest, constant));
                }
                if (type == LocationIdentity.class) {
                    var location = guest.lookupType(LocationIdentity.class);
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(location, "ANY_LOCATION"))) {
                        return type.cast(LocationIdentity.any());
                    }
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(location, "INIT_LOCATION"))) {
                        return type.cast(LocationIdentity.init());
                    }
                    // The compiler must see the same identities that its allocation and GC
                    // snippets declare killed, including for accesses through C struct fields.
                    var allocation = guest.lookupType(SubstrateAllocationSnippets.class);
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(allocation, "TLAB_START_IDENTITY"))) {
                        return type.cast(SubstrateAllocationSnippets.TLAB_START_IDENTITY);
                    }
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(allocation, "TLAB_TOP_IDENTITY"))) {
                        return type.cast(SubstrateAllocationSnippets.TLAB_TOP_IDENTITY);
                    }
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(allocation, "TLAB_END_IDENTITY"))) {
                        return type.cast(SubstrateAllocationSnippets.TLAB_END_IDENTITY);
                    }
                    var identityHash = guest.lookupType(IdentityHashCodeSupport.class);
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(identityHash, "IDENTITY_HASHCODE_SALT_LOCATION"))) {
                        return type.cast(IdentityHashCodeSupport.IDENTITY_HASHCODE_SALT_LOCATION);
                    }
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(identityHash, "IDENTITY_HASHCODE_LOCATION"))) {
                        return type.cast(IdentityHashCodeSupport.IDENTITY_HASHCODE_LOCATION);
                    }
                    var namedLocation = guest.lookupType(NamedLocationIdentity.class);
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(namedLocation, "FINAL_LOCATION"))) {
                        return type.cast(NamedLocationIdentity.FINAL_LOCATION);
                    }
                    if (constant.equals(JVMCIReflectionUtil.readStaticField(namedLocation, "OFF_HEAP_LOCATION"))) {
                        return type.cast(NamedLocationIdentity.OFF_HEAP_LOCATION);
                    }
                }
            }
        }
        if (!GuestAccess.get().isFullyIsolated() && type == Class.class && constant.getJavaKind().isObject()) {
            /* Only unwrap the DynamicHub if a Class object is required explicitly. */
            if (getHeapScanner().getHostedValuesProvider().asObject(Object.class, constant) instanceof DynamicHub hub) {
                return type.cast(hub.getHostedJavaClass());
            }
        }
        VMError.guarantee(!(constant instanceof SubstrateObjectConstant));
        return getHeapScanner().getHostedValuesProvider().asObject(type, constant);
    }
}
