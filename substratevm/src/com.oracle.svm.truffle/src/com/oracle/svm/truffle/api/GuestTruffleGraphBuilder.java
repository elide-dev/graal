/*
 * Copyright (c) 2019, 2022, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.truffle.api;

import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.NodePlugin;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.graal.compiler.truffle.TruffleCompilerOptions;
import jdk.graal.compiler.truffle.substitutions.GraphBuilderInvocationPluginProvider;
import jdk.graal.compiler.truffle.substitutions.TruffleGraphBuilderPlugins;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;

/**
 * The parsing side of the Truffle compiler in an isolated build. Only the application constructs
 * the compiler and its decoding plugins. The builder needs the parsing configuration and its own
 * invocation plugins, all keyed by the application's analysis types.
 */
public final class GuestTruffleGraphBuilder {
    private GuestTruffleGraphBuilder() {
    }

    public static GraphBuilderConfiguration create(GraphBuilderConfiguration.Plugins parent, Providers providers, SubstrateKnownTruffleTypes types) {
        // Match TruffleCompilerImpl's root configuration and PartialEvaluator's parsing plugins.
        var plugins = new GraphBuilderConfiguration.Plugins(parent);
        var invocations = plugins.getInvocationPlugins();
        TruffleGraphBuilderPlugins.registerInvocationPlugins(invocations, types, providers, true);
        for (GraphBuilderInvocationPluginProvider provider : GraalServices.load(GraphBuilderInvocationPluginProvider.class)) {
            provider.registerInvocationPlugins(invocations, types, providers, providers.getLowerer().getTarget().arch, true);
        }
        SubstrateTruffleGraphBuilderPlugins.registerInvocationPlugins(invocations, true, types);
        if (types.Throwable_jfrTracing != null) {
            plugins.appendNodePlugin(new NodePlugin() {
                @Override
                public boolean handleLoadStaticField(GraphBuilderContext b, ResolvedJavaField field) {
                    if (field.equals(types.Throwable_jfrTracing)) {
                        b.addPush(JavaKind.Boolean, ConstantNode.forBoolean(false));
                        return true;
                    }
                    return false;
                }
            });
        }
        return GraphBuilderConfiguration.getDefault(plugins)
                        .withSkippedExceptionTypes(types.skippedExceptionTypes)
                        .withOmitAssertions(TruffleCompilerOptions.ExcludeAssertions.getDefaultValue())
                        .withBytecodeExceptionMode(GraphBuilderConfiguration.BytecodeExceptionMode.ExplicitOnly)
                        .withEagerResolving(true);
    }
}
