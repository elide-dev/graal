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
package com.oracle.svm.graal.meta;

import java.util.EnumMap;
import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.genscavenge.graal.SubstrateCardTableBarrierSet;
import com.oracle.svm.core.graal.amd64.SubstrateAMD64Backend;
import com.oracle.svm.core.graal.amd64.SubstrateAMD64LoweringProvider;
import com.oracle.svm.core.graal.amd64.SubstrateAMD64RegisterConfig;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.code.SubstrateMetaAccessExtensionProvider;
import com.oracle.svm.core.graal.code.SubstratePlatformConfigurationProvider;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.meta.SubstrateRegisterConfig.ConfigKind;
import com.oracle.svm.core.graal.meta.SubstrateReplacements;
import com.oracle.svm.core.graal.meta.SubstrateSnippetReflectionProvider;
import com.oracle.svm.core.graal.meta.SubstrateStampProvider;
import com.oracle.svm.core.graal.word.SubstrateWordTypes;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.shared.config.ObjectLayout;

import jdk.graal.compiler.nodes.gc.BarrierSet;
import jdk.graal.compiler.nodes.gc.NoBarrierSet;
import jdk.graal.compiler.nodes.loop.LoopsDataProviderImpl;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.printer.GraalDebugHandlersFactory;
import jdk.graal.compiler.vector.architecture.amd64.VectorAMD64;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.code.RegisterConfig;

/**
 * Assemble the runtime providers inside the application VM. Hosted analysis providers and
 * the generator's live JIT must never be retained by the application.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestRuntimeConfiguration {
    private GuestRuntimeConfiguration() {
    }

    static void installAMD64(boolean preserveFramePointer, boolean useCardTable, SubstrateType hubType, SubstrateType objectArrayType,
                    SubstrateType wordBase, SubstrateType word, SubstrateType objectAccess, SubstrateType barrieredAccess, SubstrateField stringValue, SubstrateField stringHash) {
        SubstrateTarget target = SubstrateTarget.singleton();
        SubstrateMetaAccess meta = SubstrateMetaAccess.singleton();
        var registers = new EnumMap<ConfigKind, RegisterConfig>(ConfigKind.class);
        for (ConfigKind kind : ConfigKind.values()) {
            registers.put(kind, new SubstrateAMD64RegisterConfig(kind, meta, target, preserveFramePointer, true));
        }
        var words = new SubstrateWordTypes(target.wordJavaKind, wordBase, word, objectAccess, barrieredAccess);
        var snippets = new SubstrateSnippetReflectionProvider(words);
        BarrierSet barriers = useCardTable ? new SubstrateCardTableBarrierSet(objectArrayType) : new NoBarrierSet();
        var platform = new SubstratePlatformConfigurationProvider(barriers);
        var extension = new SubstrateMetaAccessExtensionProvider();
        var foreignCalls = new SubstrateForeignCallsProvider(meta, registers.get(ConfigKind.NORMAL));
        ObjectLayout layout = ObjectLayout.singleton();
        var vectors = new VectorAMD64((AMD64) target.arch, true, layout.getReferenceSize(), true, layout.getAlignment(), barriers.supportsObjectArrayRangeBarriers());
        var lowerer = new SubstrateAMD64LoweringProvider(meta, foreignCalls, platform, extension, target, vectors, hubType, words);
        var initial = new Providers(meta, null, new SubstrateConstantReflectionProvider(meta), new SubstrateConstantFieldProvider(stringValue, stringHash), foreignCalls, lowerer, null,
                        new SubstrateStampProvider(hubType), platform, extension, snippets, words, new LoopsDataProviderImpl());
        var replacements = SubstrateReplacements.forGuest(initial, target);
        var providers = replacements.getProviders();
        var backends = new EnumMap<ConfigKind, SubstrateBackend>(ConfigKind.class);
        for (ConfigKind kind : ConfigKind.values()) {
            var cache = new SubstrateCodeCacheProvider(target, registers.get(kind));
            var backendProviders = new Providers(meta, cache, providers.getConstantReflection(), providers.getConstantFieldProvider(), foreignCalls, lowerer, replacements,
                            providers.getStampProvider(), platform, extension, snippets, words, providers.getLoopsDataProvider());
            backends.put(kind, new SubstrateAMD64Backend(backendProviders));
        }
        var configuration = new RuntimeConfiguration(providers, backends, List.of(new GraalDebugHandlersFactory(snippets)));
        ImageSingletons.add(RuntimeCompilationSupport.class, new RuntimeCompilationSupport(configuration));
    }
}
