/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.imagelayer;

import static jdk.graal.compiler.core.common.calc.Condition.NE;

import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.InvocationPluginHelper;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Adds support for layered image singleton features within traditional builds. We know traditional
 * builds have at most exactly one singleton, so we can optimize these calls accordingly.
 */
@AutomaticallyRegisteredFeature
public class NonLayeredImageSingletonFeature implements InternalFeature {

    private final ConcurrentHashMap<ResolvedJavaType, JavaConstant> multiLayeredArrays = new ConcurrentHashMap<>();

    private static ResolvedJavaType keyType(GraphBuilderContext b, ValueNode classNode) {
        return OriginalClassProvider.getOriginalType(b.getConstantReflection().asJavaType(classNode.asJavaConstant()));
    }

    private static JavaConstant inUniverse(GraphBuilderContext b, JavaConstant constant) {
        return b.getMetaAccess() instanceof UniverseMetaAccess metaAccess ? metaAccess.getUniverse().lookup(constant) : constant;
    }

    @Override
    public boolean isInConfiguration(Feature.IsInConfigurationAccess access) {
        return !ImageLayerBuildingSupport.buildingImageLayer();
    }

    @Override
    public void registerInvocationPlugins(Providers providers, GraphBuilderConfiguration.Plugins plugins, ParsingReason reason) {
        // Without layers all singletons are installed in the same registry. Resolve in the
        // VM owning the image heap and share one typed array among all callers of each key.
        InvocationPlugins.Registration r = new InvocationPlugins.Registration(plugins.getInvocationPlugins(), MultiLayeredImageSingleton.class);
        r.register(new InvocationPlugin.RequiredInvocationPlugin("getAllLayers", Class.class) {

            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver unused, ValueNode classNode) {
                JavaConstant array = multiLayeredArrays.computeIfAbsent(keyType(b, classNode),
                                key -> GuestAccess.get().asArrayConstant(key, GuestImageSingletonSupport.lookupForRuntime(key)));
                b.addPush(JavaKind.Object, ConstantNode.forConstant(inUniverse(b, array), 1, true, b.getMetaAccess()));
                return true;
            }
        });

        r.register(new InvocationPlugin.RequiredInvocationPlugin("getForLayer", Class.class, int.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver unused, ValueNode classNode, ValueNode indexNode) {
                try (InvocationPluginHelper helper = new InvocationPluginHelper(b, targetMethod)) {
                    JavaConstant singleton = GuestImageSingletonSupport.lookupForRuntime(keyType(b, classNode));

                    /*
                     * We know this index has to be zero. For performance reasons we validate this
                     * only when assertions are enabled.
                     */
                    if (SubstrateUtil.assertionsEnabled()) {
                        helper.intrinsicRangeCheck(indexNode, NE, ConstantNode.forInt(0));
                    }

                    helper.emitFinalReturn(JavaKind.Object, ConstantNode.forConstant(inUniverse(b, singleton), b.getMetaAccess(), b.getGraph()));
                    return true;
                }
            }
        });
    }
}
