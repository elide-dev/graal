/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.graal.stubs;

import static jdk.vm.ci.amd64.AMD64.CPUFeature.AVX;

import java.util.EnumSet;

import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.impl.InternalPlatform;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.cpufeature.RuntimeCPUFeatureCheckImpl;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.copying.RawMemCopyNode;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.graal.RuntimeCPUFeatureRegion;
import com.oracle.svm.guest.staging.graal.stubs.ArrayCopyRuntimeCalls;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;

import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration.Plugins;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInlineOnlyInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins.Registration;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;

@AutomaticallyRegisteredFeature
@Platforms(InternalPlatform.NATIVE_ONLY.class)
class ArrayCopyForeignCallsFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return !SubstrateOptions.useLLVMBackend();
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        BeforeAnalysisAccessImpl impl = (BeforeAnalysisAccessImpl) access;
        impl.registerForeignCallRoots(SubstrateArrayCopyLookup.FOREIGN_CALLS, "Array copy foreign calls, registered in " + ArrayCopyForeignCallsFeature.class);
    }

    @Override
    public void registerInvocationPlugins(Providers providers, Plugins plugins, ParsingReason reason) {
        Registration registration = new Registration(plugins.getInvocationPlugins(), ArrayCopyRuntimeCalls.class);
        registration.register(new RequiredInlineOnlyInvocationPlugin("isAVXSupported") {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver unused) {
                return RuntimeCPUFeatureCheckImpl.intrinsify(b, AVX);
            }
        });
        registration.register(new RequiredInlineOnlyInvocationPlugin("copyRawMemory", char.class, boolean.class, Word.class, Word.class, Word.class, boolean.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver unused, ValueNode elementType, ValueNode disjoint, ValueNode source, ValueNode destination,
                            ValueNode length, ValueNode useAVX) {
                GraalError.guarantee(elementType.isConstant() && disjoint.isConstant() && useAVX.isConstant(), "Array copy kind, direction and AVX mode must be constant");
                JavaKind kind = JavaKind.fromPrimitiveOrVoidTypeChar((char) elementType.asJavaConstant().asInt());
                boolean isDisjoint = disjoint.asJavaConstant().asInt() != 0;
                if (useAVX.asJavaConstant().asInt() != 0) {
                    RuntimeCPUFeatureRegion.GraphBuilder.addInRegion(b, EnumSet.of(AVX), new RawMemCopyNode(kind, isDisjoint, source, destination, length, AVX));
                } else {
                    b.add(new RawMemCopyNode(kind, isDisjoint, source, destination, length));
                }
                return true;
            }
        });
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(SubstrateArrayCopyLookup.FOREIGN_CALLS);
        foreignCalls.registerArrayCopyForeignCallsDelegate(new SubstrateArrayCopyLookup());
    }
}
