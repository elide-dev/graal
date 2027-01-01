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

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.genscavenge.HeapChunk;
import com.oracle.svm.core.genscavenge.graal.BarrierSnippets;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallLinkage;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.nodes.SubstrateFieldLocationIdentity;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.threadlocal.VMThreadLocalInfo;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.VMThreadLocalTable;
import com.oracle.svm.hosted.thread.VMThreadLocalCollector;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect;
import jdk.graal.compiler.core.common.spi.ForeignCallSignature;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.SnippetCounterNode;
import jdk.graal.compiler.replacements.arraycopy.ArrayCopyLookup;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Replay the feature-selected foreign calls in the isolated runtime compiler. A linkage captures
 * its provider and a method whose offsets are assigned late in the image build. Neither may come
 * from the generator's VM. Snippet decoding must use the same descriptors and memory identities
 * as these linkages.
 */
final class GuestCompilerForeignCalls {
    private final GuestAccess guest = GuestAccess.get();
    private final GuestCompilerMetadata metadata;
    private final JavaConstant provider;
    private final ResolvedJavaMethod register;
    private final ResolvedJavaMethod createDescriptor;
    private final ResolvedJavaMethod createLinkage;
    private final ResolvedJavaMethod createSignature;
    private final Map<SubstrateForeignCallLinkage, JavaConstant> linkages = new IdentityHashMap<>();
    private final Map<ForeignCallDescriptor, JavaConstant> descriptors = new IdentityHashMap<>();
    private final Map<LocationIdentity, JavaConstant> locations = new IdentityHashMap<>();

    static GuestCompilerForeignCalls install(GuestCompilerMetadata metadata) {
        var source = (SubstrateForeignCallsProvider) RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders().getForeignCalls();
        var calls = new GuestCompilerForeignCalls(metadata);
        source.visitRegistrations(calls::registerCall);
        if (source.getArrayCopyLookupClass() != null) {
            calls.installArrayCopyLookup(source.getArrayCopyLookupClass());
        }
        return calls;
    }

    private GuestCompilerForeignCalls(GuestCompilerMetadata metadata) {
        this.metadata = metadata;
        var config = guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeCompilationSupport.class), "getImageBuildRuntimeConfig"));
        var providers = guest.invoke(guest.lookupMethod(guest.lookupType(RuntimeConfiguration.class), "getProviders"), config);
        provider = guest.invoke(guest.lookupMethod(guest.lookupType(Providers.class), "getForeignCalls"), providers);
        var meta = guest.getProviders().getMetaAccess();
        register = guest.lookupMethod(guest.lookupType(SubstrateForeignCallsProvider.class), "registerInGuest", ForeignCallSignature.class, SubstrateForeignCallLinkage.class, Enum[].class);
        createDescriptor = JVMCIReflectionUtil.getDeclaredConstructor(meta, SubstrateForeignCallDescriptor.class, String.class, Method.class, CallSideEffect.class, LocationIdentity[].class,
                        boolean.class, boolean.class);
        createLinkage = JVMCIReflectionUtil.getDeclaredConstructor(meta, SubstrateForeignCallLinkage.class, SubstrateForeignCallsProvider.class, SubstrateForeignCallDescriptor.class,
                        ResolvedJavaMethod.class);
        createSignature = JVMCIReflectionUtil.getDeclaredConstructor(meta, ForeignCallSignature.class, String.class, Class.class, Class[].class);
    }

    private void installArrayCopyLookup(Class<? extends ArrayCopyLookup> lookup) {
        var install = guest.lookupMethod(guest.lookupType(SubstrateForeignCallsProvider.class), "registerArrayCopyForeignCallsDelegate", ArrayCopyLookup.class);
        guest.invoke(install, provider, JVMCIReflectionUtil.newInstance(guest.lookupType(lookup)));
    }

    private void registerCall(ForeignCallSignature signature, SubstrateForeignCallLinkage linkage, EnumSet<?> features) {
        JavaConstant target = linkages.computeIfAbsent(linkage, key -> guest.invoke(createLinkage, null, provider, descriptor(key.getDescriptor()), metadata.method(key.getMethod())));
        JavaConstant key;
        if (signature.equals(linkage.getDescriptor().getSignature())) {
            key = JVMCIReflectionUtil.readInstanceField(descriptor(linkage.getDescriptor()), guest.lookupType(ForeignCallDescriptor.class), "signature");
        } else {
            // The public signature of an intrinsic can differ from the selected stub's signature.
            key = guest.invoke(createSignature, null, guest.asGuestString(signature.getName()), guestClass(signature.getResultType()), argumentTypes(signature));
        }
        JavaConstant required = features == null ? JavaConstant.NULL_POINTER
                        : guest.asArrayConstant(guest.lookupType(Enum.class), features.stream().map(this::enumConstant).toArray(JavaConstant[]::new));
        guest.invoke(register, provider, key, target, required);
    }

    private JavaConstant guestClass(Class<?> type) {
        return guest.getProviders().getConstantReflection().asJavaClass(guest.lookupType(type));
    }

    private JavaConstant argumentTypes(ForeignCallSignature signature) {
        return guest.asArrayConstant(guest.elements.java_lang_Class, Arrays.stream(signature.getArgumentTypes()).map(this::guestClass).toArray(JavaConstant[]::new));
    }

    private JavaConstant enumConstant(Enum<?> value) {
        return staticField(value.getDeclaringClass(), value.name());
    }

    JavaConstant descriptor(ForeignCallDescriptor descriptor) {
        return descriptors.computeIfAbsent(descriptor, key -> {
            var name = guest.asGuestString(key.getName());
            var sideEffect = enumConstant(key.getSideEffect());
            var locationsKilled = Arrays.stream(key.getKilledLocations()).map(this::location).toArray(JavaConstant[]::new);
            var killed = guest.asArrayConstant(guest.lookupType(LocationIdentity.class), locationsKilled);
            var canDeoptimize = JavaConstant.forBoolean(key.canDeoptimize());
            var safepoint = JavaConstant.forBoolean(key.isGuaranteedSafepoint());
            if (key instanceof SubstrateForeignCallDescriptor call) {
                var method = call.findMethod(guest.getProviders().getMetaAccess());
                return guest.invoke(createDescriptor, null, name, guest.asExecutableConstant(method), sideEffect, killed, canDeoptimize, safepoint);
            }
            // Graal intrinsics may carry the requested signature instead of the selected stub.
            VMError.guarantee(key.getClass() == ForeignCallDescriptor.class, "Unexpected runtime foreign call descriptor %s", key);
            var create = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), ForeignCallDescriptor.class, String.class, Class.class, Class[].class,
                            CallSideEffect.class, LocationIdentity[].class, boolean.class, boolean.class, boolean.class);
            return guest.invoke(create, null, name, guestClass(key.getResultType()), argumentTypes(key.getSignature()), sideEffect, killed, canDeoptimize, safepoint,
                            JavaConstant.forBoolean(key.isLazilyResolved()));
        });
    }

    JavaConstant threadLocal(FastThreadLocal key) {
        return ImageSingletons.lookup(VMThreadLocalCollector.class).guestKey(key);
    }

    JavaConstant threadLocalInfo(VMThreadLocalInfo info) {
        return ImageSingletons.lookup(VMThreadLocalCollector.class).guestInfo(info);
    }

    JavaConstant location(LocationIdentity location) {
        return locations.computeIfAbsent(location, this::resolveLocation);
    }

    private JavaConstant resolveLocation(LocationIdentity location) {
        if (VMThreadLocalTable.isThreadLocalLocation(location)) {
            return ImageSingletons.lookup(VMThreadLocalCollector.class).guestLocation(location);
        }
        if (location instanceof FieldLocationIdentity field) {
            var create = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), SubstrateFieldLocationIdentity.class, ResolvedJavaField.class, boolean.class);
            return guest.invoke(create, null, metadata.field(field.getField()), JavaConstant.forBoolean(field.isImmutable()));
        }
        if (location == SnippetCounterNode.SNIPPET_COUNTER_LOCATION) {
            return staticField(SnippetCounterNode.class, "SNIPPET_COUNTER_LOCATION");
        }
        if (location == LocationIdentity.any()) {
            return staticField(LocationIdentity.class, "ANY_LOCATION");
        }
        if (location == LocationIdentity.init()) {
            return staticField(LocationIdentity.class, "INIT_LOCATION");
        }
        if (location == NamedLocationIdentity.FINAL_LOCATION) {
            return staticField(NamedLocationIdentity.class, "FINAL_LOCATION");
        }
        if (location == NamedLocationIdentity.ARRAY_LENGTH_LOCATION) {
            return staticField(NamedLocationIdentity.class, "ARRAY_LENGTH_LOCATION");
        }
        if (location == NamedLocationIdentity.OFF_HEAP_LOCATION) {
            return staticField(NamedLocationIdentity.class, "OFF_HEAP_LOCATION");
        }
        for (JavaKind kind : JavaKind.values()) {
            if (location == NamedLocationIdentity.getArrayLocation(kind)) {
                return staticField(NamedLocationIdentity.class, kind.name().toUpperCase(Locale.ROOT) + "_ARRAY_LOCATION");
            }
        }
        if (location == SubstrateAllocationSnippets.TLAB_START_IDENTITY) {
            return staticField(SubstrateAllocationSnippets.class, "TLAB_START_IDENTITY");
        }
        if (location == SubstrateAllocationSnippets.TLAB_TOP_IDENTITY) {
            return staticField(SubstrateAllocationSnippets.class, "TLAB_TOP_IDENTITY");
        }
        if (location == SubstrateAllocationSnippets.TLAB_END_IDENTITY) {
            return staticField(SubstrateAllocationSnippets.class, "TLAB_END_IDENTITY");
        }
        if (location == IdentityHashCodeSupport.IDENTITY_HASHCODE_LOCATION) {
            return staticField(IdentityHashCodeSupport.class, "IDENTITY_HASHCODE_LOCATION");
        }
        if (location == IdentityHashCodeSupport.IDENTITY_HASHCODE_SALT_LOCATION) {
            return staticField(IdentityHashCodeSupport.class, "IDENTITY_HASHCODE_SALT_LOCATION");
        }
        if (location == BarrierSnippets.CARD_REMEMBERED_SET_LOCATION) {
            return staticField(BarrierSnippets.class, "CARD_REMEMBERED_SET_LOCATION");
        }
        if (location == HeapChunk.CHUNK_HEADER_TOP_IDENTITY) {
            return staticField(HeapChunk.class, "CHUNK_HEADER_TOP_IDENTITY");
        }
        throw VMError.shouldNotReachHere("Unmapped runtime compiler location " + location + " (" + location.getClass().getName() + ")");
    }

    private JavaConstant staticField(Class<?> holder, String name) {
        var type = guest.lookupType(holder);
        type.initialize();
        return JVMCIReflectionUtil.readStaticField(type, name);
    }
}
