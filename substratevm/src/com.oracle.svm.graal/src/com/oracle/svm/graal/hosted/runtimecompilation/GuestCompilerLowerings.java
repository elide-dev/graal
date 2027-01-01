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

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.genscavenge.graal.BarrierSnippets;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateBasicLoweringProvider;
import com.oracle.svm.core.graal.meta.SubstrateLoweringProvider;
import com.oracle.svm.core.graal.nodes.ThrowBytecodeExceptionNode;
import com.oracle.svm.core.graal.snippets.ExceptionSnippets;
import com.oracle.svm.core.graal.snippets.NonSnippetLowerings;
import com.oracle.svm.core.graal.snippets.OpenTypeWorldSnippets;
import com.oracle.svm.core.graal.snippets.SafepointSnippets;
import com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.graal.snippets.TypeSnippets;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.guest.staging.core.heap.StoredContinuation;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.extended.BytecodeExceptionNode;
import jdk.graal.compiler.nodes.extended.BytecodeExceptionNode.BytecodeExceptionKind;
import jdk.graal.compiler.nodes.java.LoadExceptionObjectNode;
import jdk.graal.compiler.nodes.spi.SnippetParameterInfo;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Transfer the metadata of the lowering rules selected by the image's features. The application
 * creates its own templates, counters and lowering instances. The method handles and memory
 * locations must be shared with its encoded snippets.
 */
final class GuestCompilerLowerings {
    private final GuestAccess guest = GuestAccess.get();
    private final GuestCompilerMetadata metadata;
    private final GuestCompilerForeignCalls calls;
    private final ResolvedJavaMethod createParameters;
    private final ResolvedJavaMethod createSnippet;

    private GuestCompilerLowerings(GuestCompilerMetadata metadata, GuestCompilerForeignCalls calls) {
        this.metadata = metadata;
        this.calls = calls;
        var meta = guest.getProviders().getMetaAccess();
        createParameters = JVMCIReflectionUtil.getDeclaredConstructor(meta, SnippetParameterInfo.class, String[].class, int.class, int.class, int.class);
        createSnippet = JVMCIReflectionUtil.getDeclaredConstructor(meta, SnippetInfo.class, ResolvedJavaMethod.class, LocationIdentity[].class, Object.class, SnippetParameterInfo.class);
    }

    static GuestCompilerLowerings install(GuestCompilerMetadata metadata, GuestCompilerForeignCalls calls) {
        var transfer = new GuestCompilerLowerings(metadata, calls);
        var guest = transfer.guest;
        var source = (SubstrateBasicLoweringProvider) RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders().getLowerer();
        var stack = transfer.snippet(StackOverflowCheckImpl.getRuntimeSnippet(source.getLowerings()), Map.of());
        var safepoint = transfer.snippet(SafepointSnippets.getRuntimeSnippet(source.getLowerings()), Map.of());
        var boxing = source.getRuntimeBoxingSnippets();
        var config = guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeCompilationSupport.class), "getImageBuildRuntimeConfig"));
        var install = guest.lookupMethod(guest.lookupType(SubstrateBasicLoweringProvider.class), "installGuestLowerings", RuntimeConfiguration.class,
                        SnippetInfo.class, SnippetInfo.class, Map.class, Map.class);
        guest.invokeStatic(install, config, stack, safepoint, transfer.boxingSnippets(boxing.getBoxSnippets()), transfer.boxingSnippets(boxing.getUnboxSnippets()));
        transfer.installAllocationLowerings(source, config);
        transfer.installTypeCheckLowerings(source, config);
        transfer.installWriteBarriers(source, config);
        var common = guest.lookupMethod(guest.lookupType(NonSnippetLowerings.InvokeLowering.class), "registerGuestLowerings", RuntimeConfiguration.class,
                        ForeignCallDescriptor.class, boolean.class, boolean.class, boolean.class);
        var verifyError = SubstrateOptions.VerifyTypes.getValue() ? calls.descriptor(NonSnippetLowerings.ForeignCalls.REPORT_VERIFY_TYPES_ERROR) : JavaConstant.NULL_POINTER;
        guest.invokeStatic(common, config, verifyError, JavaConstant.forBoolean(SubstrateOptions.useClosedTypeWorld()), JavaConstant.forBoolean(SubstrateOptions.useClosedTypeWorldHubLayout()),
                        JavaConstant.forBoolean(SubstrateOptions.useRelativeCodePointers()));
        // A call across a Truffle boundary can retain an exception edge even without a bytecode
        // exception. Only the LIR backend reads the exception from the fixed return register.
        boolean loadExceptionObject = source.getLowerings().get(LoadExceptionObjectNode.class) instanceof ExceptionSnippets.LoadExceptionObjectLowering;
        var unwind = transfer.snippet(ExceptionSnippets.getRuntimeSnippet(source.getLowerings()), Map.of());
        var handling = guest.lookupMethod(guest.lookupType(ExceptionSnippets.class), "registerGuestLowerings", RuntimeConfiguration.class, SnippetInfo.class, boolean.class);
        guest.invokeStatic(handling, config, unwind, JavaConstant.forBoolean(loadExceptionObject));
        if (source.getLowerings().containsKey(BytecodeExceptionNode.class)) {
            var exceptions = guest.lookupMethod(guest.lookupType(NonSnippetLowerings.class), "registerGuestExceptionLowerings", RuntimeConfiguration.class, EnumMap.class, EnumMap.class);
            guest.invokeStatic(exceptions, config, transfer.exceptionDescriptors(source, BytecodeExceptionNode.class), transfer.exceptionDescriptors(source, ThrowBytecodeExceptionNode.class));
        }
        return transfer;
    }

    private void installWriteBarriers(SubstrateLoweringProvider source, JavaConstant config) {
        var snippets = BarrierSnippets.getRuntimeSnippets(source.getLowerings());
        if (snippets.length != 0) {
            var install = guest.lookupMethod(guest.lookupType(BarrierSnippets.class), "registerGuestLowerings", RuntimeConfiguration.class,
                            ResolvedJavaType.class, SnippetInfo.class, SnippetInfo.class);
            guest.invokeStatic(install, config, metadata.type(guest.lookupType(StoredContinuation.class)), snippet(snippets[0], Map.of()), snippet(snippets[1], Map.of()));
        }
    }

    private void installTypeCheckLowerings(SubstrateLoweringProvider source, JavaConstant config) {
        boolean closedLayout = SubstrateOptions.useClosedTypeWorldHubLayout();
        var holder = guest.lookupType(closedLayout ? TypeSnippets.class : OpenTypeWorldSnippets.class);
        var snippets = closedLayout ? TypeSnippets.getRuntimeSnippets(source.getLowerings()) : OpenTypeWorldSnippets.getRuntimeSnippets(source.getLowerings());
        var transferred = Arrays.stream(snippets).map(info -> snippet(info, Map.of())).toArray(JavaConstant[]::new);
        var install = guest.lookupMethod(holder, "registerGuestLowerings", RuntimeConfiguration.class, SnippetInfo[].class);
        guest.invokeStatic(install, config, guest.asArrayConstant(guest.lookupType(SnippetInfo.class), transferred));
    }

    private void installAllocationLowerings(SubstrateLoweringProvider source, JavaConstant config) {
        var snippets = SubstrateAllocationSnippets.Templates.getRuntimeSnippets(source.getLowerings());
        if (snippets.length == 0) {
            return;
        }
        // The instance snippets share a stateless receiver. Construct it once in the application VM.
        var receiver = JVMCIReflectionUtil.newInstance(guest.lookupType(SubstrateAllocationSnippets.class));
        var transferred = Arrays.stream(snippets).filter(Objects::nonNull).map(info -> {
            if (info.getReceiver() == null) {
                return snippet(info, Map.of());
            }
            VMError.guarantee(info.getReceiver().getClass() == SubstrateAllocationSnippets.class, "Unexpected allocation snippet receiver for %s", info);
            return snippet(info, Map.of(), receiver);
        }).toArray(JavaConstant[]::new);
        var install = guest.lookupMethod(guest.lookupType(SubstrateAllocationSnippets.Templates.class), "installGuestLowerings", RuntimeConfiguration.class, SnippetInfo[].class);
        guest.invokeStatic(install, config, guest.asArrayConstant(guest.lookupType(SnippetInfo.class), transferred));
    }

    private JavaConstant boxingSnippets(Map<JavaKind, SnippetInfo> snippets) {
        return enumMap(JavaKind.class, snippets, info -> snippet(info, Map.of()));
    }

    private JavaConstant exceptionDescriptors(SubstrateLoweringProvider source, Class<? extends Node> nodeType) {
        return enumMap(BytecodeExceptionKind.class, NonSnippetLowerings.runtimeExceptionDescriptors(source, nodeType), calls::descriptor);
    }

    private <K extends Enum<K>, V> JavaConstant enumMap(Class<K> kindType, Map<K, V> source, Function<V, JavaConstant> convert) {
        var kinds = guest.lookupType(kindType);
        kinds.initialize();
        var map = guest.lookupType(EnumMap.class);
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(map, guest.elements.java_lang_Class);
        var result = guest.invoke(constructor, null, guest.getProviders().getConstantReflection().asJavaClass(kinds));
        var put = guest.lookupMethod(map, "put", Enum.class, Object.class);
        source.forEach((kind, value) -> {
            var guestKind = JVMCIReflectionUtil.readStaticField(kinds, kind.name());
            guest.invoke(put, result, guestKind, convert.apply(value));
        });
        return result;
    }

    JavaConstant snippet(SnippetInfo source, Map<LocationIdentity, JavaConstant> featureLocations) {
        return snippet(source, featureLocations, JavaConstant.NULL_POINTER);
    }

    private JavaConstant snippet(SnippetInfo source, Map<LocationIdentity, JavaConstant> featureLocations, JavaConstant receiver) {
        if (source == null) {
            return JavaConstant.NULL_POINTER;
        }
        VMError.guarantee((source.getReceiver() == null) == receiver.isNull(), "Mismatched receiver for lowering snippet %s", source);
        var locations = Arrays.stream(source.getPrivateLocations()).map(location -> {
            JavaConstant local = featureLocations.get(location);
            return local != null ? local : calls.location(location);
        }).toArray(JavaConstant[]::new);
        return guest.invoke(createSnippet, null, metadata.method(source.getMethod()), guest.asArrayConstant(guest.lookupType(LocationIdentity.class), locations), receiver, parameters(source));
    }

    private JavaConstant parameters(SnippetInfo source) {
        int constant = 0;
        int varargs = 0;
        int nonNull = 0;
        JavaConstant[] names = new JavaConstant[source.getParameterCount()];
        for (int i = 0; i < names.length; i++) {
            // SnippetParameterInfo uses "%<index>" for an absent local variable table. Do not
            // turn that display name into an asserted parameter name in the runtime compiler.
            String name = source.getParameterName(i);
            names[i] = name == null || name.equals("%" + i) ? JavaConstant.NULL_POINTER : guest.asGuestString(name);
            if (source.isConstantParameter(i)) {
                constant |= 1 << i;
            }
            if (source.isVarargsParameter(i)) {
                varargs |= 1 << i;
            }
            if (source.isNonNullParameter(i)) {
                nonNull |= 1 << i;
            }
        }
        return guest.invoke(createParameters, null, guest.asArrayConstant(guest.elements.java_lang_String, names), JavaConstant.forInt(constant), JavaConstant.forInt(varargs),
                        JavaConstant.forInt(nonNull));
    }
}
