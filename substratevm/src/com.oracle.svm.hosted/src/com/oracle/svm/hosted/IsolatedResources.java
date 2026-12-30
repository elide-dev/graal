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
package com.oracle.svm.hosted;

import com.oracle.svm.core.compress.CompressedBlob;
import java.io.IOException;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.svm.core.ClassLoaderSupport.ConditionWithOrigin;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.jdk.Resources;
import com.oracle.svm.core.jdk.Resources.ModuleResourceKey;
import com.oracle.svm.core.jdk.Resources.RequestedPattern;
import com.oracle.svm.core.jdk.resources.CompressedGlobTrie.CompressedGlobTrie.GlobWithInfo;
import com.oracle.svm.core.jdk.resources.ResourceExceptionEntry;
import com.oracle.svm.core.jdk.resources.ResourceStorageEntry;
import com.oracle.svm.core.jdk.resources.ResourceStorageEntryBase;
import com.oracle.svm.guest.staging.configure.RuntimeDynamicAccessMetadata;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Publishes resources to the VM that owns the image heap. Registration and the interpretation of
 * loader keys stay in the builder. The guest receives the same resolved modules as the boot layer.
 */
final class IsolatedResources {
    private final GuestAccess guest = GuestAccess.get();
    private final JavaConstant target = GuestImageSingletonSupport.lookup(Resources.class);
    private final ResolvedJavaType type = guest.lookupType(Resources.class);
    private final ResolvedJavaType entryType = guest.lookupType(ResourceStorageEntry.class);
    private final ResolvedJavaMethod newEntry = JVMCIReflectionUtil.getDeclaredConstructor(entryType, guest.elements.primitiveBoolean, guest.elements.primitiveBoolean);
    private final ResolvedJavaMethod addData = guest.lookupMethod(entryType, "addData", byte[].class, int.class);
    private final ResolvedJavaMethod install = guest.lookupMethod(type, "installResource", String.class, Module.class, String.class, ResourceStorageEntryBase.class, Class[].class, boolean.class);
    private final ResolvedJavaMethod installPattern = guest.lookupMethod(type, "installPattern", String.class, String.class, Class[].class, boolean.class);
    private final ResolvedJavaMethod installGlobs = guest.lookupMethod(type, "installGlobs", String[].class, long.class);
    private final ImageClassLoader loader;
    private final List<GlobWithInfo<ConditionWithOrigin>> globs;

    /* A later iteration may replace a negative query, merge conditions or append a new root. */
    private record Snapshot(ResourceStorageEntryBase storage, int length, RuntimeDynamicAccessMetadata metadata) {
    }

    private final Map<ModuleResourceKey, Snapshot> published = new HashMap<>();
    private final Map<RequestedPattern, RuntimeDynamicAccessMetadata> patterns = new HashMap<>();
    private final Map<ResourceStorageEntry, JavaConstant> entries = new IdentityHashMap<>();
    private final CompressedBlob.GuestCopies copies = new CompressedBlob.GuestCopies();
    private List<String> reachableGlobs;
    private long timestamp;

    IsolatedResources(ImageClassLoader loader, List<GlobWithInfo<ConditionWithOrigin>> globs) {
        this.loader = loader;
        this.globs = globs;
    }

    void update(DuringAnalysisAccessImpl access) {
        Resources source = Resources.currentLayer();
        source.forEachResource((key, value) -> {
            ResourceStorageEntryBase storage = value.getValueUnconditionally();
            RuntimeDynamicAccessMetadata metadata = value.getDynamicAccessMetadata();
            Snapshot snapshot = new Snapshot(storage, storage.hasData() ? storage.getData().length : 0, metadata);
            if (!snapshot.equals(published.put(key, snapshot))) {
                JavaConstant module = loader.guestResourceModule((Module) key.module());
                guest.invoke(install, target, string(key.loaderKey()), module, string(key.resource()), copyEntry(storage), conditions(metadata), JavaConstant.forBoolean(metadata.isPreserved()));
                access.requireAnalysisIteration();
            }
        });
        source.forEachPattern((key, metadata) -> {
            if (patterns.put(key, metadata) != metadata) {
                guest.invoke(installPattern, target, string(key.module()), string(key.pattern()), conditions(metadata), JavaConstant.forBoolean(metadata.isPreserved()));
                access.requireAnalysisIteration();
            }
        });

        List<String> active = globs.stream().filter(glob -> access.isReachable(JVMCIAccessCondition.getType(glob.additionalContent().condition())))
                        .map(GlobWithInfo::pattern).distinct().toList();
        if (!active.equals(reachableGlobs) || timestamp != source.hostedLastModifiedTime()) {
            reachableGlobs = active;
            timestamp = source.hostedLastModifiedTime();
            guest.invoke(installGlobs, target, guest.asGuestStringArray(active.toArray(String[]::new)), JavaConstant.forLong(timestamp));
            var reason = new OtherReason("Resource registrations changed");
            var scanner = access.getUniverse().getHeapScanner();
            scanner.rescanFieldConstant(target, JVMCIReflectionUtil.getUniqueDeclaredField(type, "resourcesTrieRoot"), reason);
            scanner.rescanFieldConstant(target, JVMCIReflectionUtil.getUniqueDeclaredField(type, "lastModifiedTime"), reason);
            access.requireAnalysisIteration();
        }
    }

    private JavaConstant string(String value) {
        return value == null ? JavaConstant.NULL_POINTER : guest.asGuestString(value);
    }

    private JavaConstant conditions(RuntimeDynamicAccessMetadata metadata) {
        var types = DynamicAccessSupport.getTypesForEncoding(metadata);
        JavaConstant[] classes = new JavaConstant[types.size()];
        int i = 0;
        for (ResolvedJavaType condition : types) {
            classes[i++] = guest.getProviders().getConstantReflection().asJavaClass(condition);
        }
        return guest.asArrayConstant(guest.elements.java_lang_Class, classes);
    }

    private JavaConstant copyEntry(ResourceStorageEntryBase value) {
        if (value == Resources.NEGATIVE_QUERY_MARKER) {
            return JVMCIReflectionUtil.readStaticField(type, "NEGATIVE_QUERY_MARKER");
        }
        if (value.isException()) {
            Exception error = value.getException();
            var errorType = guest.optionalLookupType(error.getClass());
            var constructor = errorType == null ? null : JVMCIReflectionUtil.getDeclaredConstructor(true, errorType, guest.elements.java_lang_String);
            JavaConstant exception = constructor == null
                            ? guest.invoke(JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(IOException.class), guest.elements.java_lang_String), null, string(error.toString()))
                            : guest.invoke(constructor, null, string(error.getMessage()));
            var wrapper = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(ResourceExceptionEntry.class), guest.lookupType(Exception.class));
            return guest.invoke(wrapper, null, exception);
        }
        ResourceStorageEntry entry = (ResourceStorageEntry) value;
        JavaConstant copy = guest.invoke(newEntry, null, JavaConstant.forBoolean(entry.isDirectory()), JavaConstant.forBoolean(entry.isFromJar()));
        for (int i = 0; i < entry.getData().length; i++) {
            JavaConstant bytes = copies.copy(entry.getData()[i]);
            guest.invoke(addData, copy, bytes, JavaConstant.forInt(entry.getRootId(i)));
        }
        entries.put(entry, copy);
        return copy;
    }

    void registerImmutableData(JVMCIFeatureAccess.AfterCompilationAccess access) {
        Resources.prepareForImage(value -> access.registerAsImmutable(copies.copy(value)));
        entries.forEach((entry, targetEntry) -> entry.installCompression(targetEntry, copies));
        if (ImageSingletons.contains(HeapBreakdownProvider.class)) {
            Map<byte[], JavaConstant> contents = new IdentityHashMap<>();
            entries.keySet().forEach(entry -> entry.forEachImageHeapArray(bytes -> contents.put(bytes, copies.copy(bytes))));
            HeapBreakdownProvider.singleton().setGuestResourceContents(contents);
        }
    }
}
