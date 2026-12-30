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
package com.oracle.svm.hosted;

import java.lang.ref.Reference;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.JVMCIFieldValueTransformer;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Snapshot the guest JDK's provider list and verification results together. Both structures and
 * the weak identity keys in the verification cache must refer to the same guest providers.
 */
final class SecurityProviderCache {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType providerType = guest.lookupType(Provider.class);
    private final ResolvedJavaType listType = guest.lookupType("sun.security.jca.ProviderList");
    private final ResolvedJavaType mapType = guest.lookupType(ConcurrentHashMap.class);
    private final ResolvedJavaField providerList = field("sun.security.jca.Providers", "providerList");
    private final ResolvedJavaField verificationResults = field("javax.crypto.JceSecurity", "verificationResults");
    private final ResolvedJavaField classCache = field("java.security.Provider$Service", "classCache");
    private final ResolvedJavaField constructorCache = field("java.security.Provider$Service", "constructorCache");
    private final ResolvedJavaMethod providers = guest.lookupMethod(listType, "providers");
    private final ResolvedJavaMethod getServices = guest.lookupMethod(providerType, "getServices");
    private final ResolvedJavaMethod getReferent = guest.lookupMethod(guest.lookupType(Reference.class), "get");
    private final ResolvedJavaMethod put = guest.lookupMethod(mapType, "put", Object.class, Object.class);
    private final ResolvedJavaMethod mapEquals = guest.lookupMethod(mapType, "equals", Object.class);
    private final Set<JavaConstant> used = ConcurrentHashMap.newKeySet();
    private final Predicate<ResolvedJavaType> explicitlyIncluded;
    private List<JavaConstant> selected;
    private JavaConstant filteredProviders = JavaConstant.NULL_POINTER;
    private JavaConstant filteredResults = JavaConstant.NULL_POINTER;

    SecurityProviderCache(BeforeAnalysisAccessImpl access, Predicate<ResolvedJavaType> explicitlyIncluded, Consumer<List<JavaConstant>> traceRemoved) {
        this.explicitlyIncluded = explicitlyIncluded;
        access.registerFieldValueTransformer(providerList, new ProviderTransformer() {
            @Override
            public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                if (selected != null) {
                    assert selected.equals(filterProviders(originalValue, true));
                    if (traceRemoved != null) {
                        traceRemoved.accept(filterProviders(originalValue, false));
                    }
                }
                return filteredProviders;
            }
        });
        access.registerFieldValueTransformer(verificationResults, new ProviderTransformer() {
            @Override
            public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                assert filteredResults.isNull() || guest.invoke(mapEquals, filteredResults, filterResults(originalValue)).asBoolean();
                return filteredResults;
            }
        });
    }

    private ResolvedJavaField field(String className, String fieldName) {
        return JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(className), fieldName);
    }

    private abstract static class ProviderTransformer implements JVMCIFieldValueTransformer {
        @Override
        public boolean isAvailable() {
            /* Provider registration is only complete once the hosted universe is built. */
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }
    }

    /** Use an explicit instance for JDK providers outside the registered provider list. */
    void registerUsed(Provider provider, JavaConstant explicitInstance) {
        if (!guest.isFullyIsolated()) {
            used.add(guest.getSnippetReflection().forObject(provider));
            return;
        }
        JavaConstant instance = explicitInstance != null ? explicitInstance
                        : guest.invokeStatic(guest.lookupMethod(guest.lookupType(Security.class), "getProvider", String.class), guest.asGuestString(provider.getName()));
        VMError.guarantee(!instance.isNull() && guest.lookupType(provider.getClass()).equals(typeOf(instance)), "Guest provider differs from the selected provider %s", provider.getName());
        /* Initialize the lazy entries and let this VM's JDK perform its own verification. */
        guest.invoke(guest.lookupMethod(providerType, "entrySet"), instance);
        guest.invokeStatic(guest.lookupMethod(verificationResults.getDeclaringClass(), "getVerificationResult", Provider.class), instance);
        used.add(instance);
    }

    private ResolvedJavaType typeOf(JavaConstant provider) {
        return guest.getProviders().getMetaAccess().lookupJavaType(provider);
    }

    private boolean keep(JavaConstant provider) {
        return !provider.isNull() && (used.contains(provider) || explicitlyIncluded.test(typeOf(provider)));
    }

    private List<JavaConstant> filterProviders(JavaConstant original, boolean retained) {
        List<JavaConstant> result = new ArrayList<>();
        GuestCollectionHelper.forEachCollectionElement(guest.invoke(providers, original), provider -> {
            if (keep(provider) == retained) {
                result.add(provider);
            }
        });
        return result;
    }

    private JavaConstant filterResults(JavaConstant original) {
        JavaConstant result = JVMCIReflectionUtil.newInstance(mapType);
        GuestCollectionHelper.forEachMapEntry(original, (key, value) -> {
            if (keep(guest.invoke(getReferent, key))) {
                guest.invoke(put, result, key, value);
            }
        });
        return result;
    }

    private JavaConstant read(ResolvedJavaField field) {
        field.getDeclaringClass().initialize();
        return guest.getProviders().getConstantReflection().readFieldValue(field, null);
    }

    void rescan(DuringAnalysisAccessImpl access, ScanReason reason) {
        AnalysisField verificationResultsField = access.getUniverse().optionalLookup(verificationResults);
        if (verificationResultsField != null && verificationResultsField.isRead()) {
            JavaConstant results = filterResults(read(verificationResults));
            if (filteredResults.isNull() || !guest.invoke(mapEquals, filteredResults, results).asBoolean()) {
                filteredResults = results;
                access.rescanConstant(results, reason);
                access.requireAnalysisIteration();
            }
        }
        AnalysisField providerListField = access.getUniverse().optionalLookup(providerList);
        if (providerListField != null && providerListField.isRead()) {
            List<JavaConstant> current = filterProviders(read(providerList), true);
            if (!current.equals(selected)) {
                selected = current;
                JavaConstant array = guest.asArrayConstant(providerType, current.toArray(JavaConstant[]::new));
                filteredProviders = guest.invokeStatic(guest.lookupMethod(listType, "newList", Provider[].class), array);
                access.rescanConstant(filteredProviders, reason);
                access.requireAnalysisIteration();
            }
            var scanner = access.getUniverse().getHeapScanner();
            for (JavaConstant provider : current) {
                GuestCollectionHelper.forEachCollectionElement(guest.invoke(getServices, provider), service -> {
                    scanner.rescanFieldConstant(service, classCache, reason);
                    scanner.rescanFieldConstant(service, constructorCache, reason);
                });
            }
        }
    }
}
