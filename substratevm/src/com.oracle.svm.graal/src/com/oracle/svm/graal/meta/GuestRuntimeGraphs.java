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

import java.util.EnumSet;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.meta.SubstrateReplacements;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/** Rebuild graph indices in the application VM, using its own compiler's node classes. */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestRuntimeGraphs {
    private GuestRuntimeGraphs() {
    }

    /** Rebuild the encoder's exact index order. Duplicate classes would shift all later IDs. */
    public static NodeClassMap nodeClasses(Class<?>[] types) {
        NodeClassMap result = new NodeClassMap();
        for (int i = 0; i < types.length; i++) {
            VMError.guarantee(result.getId(NodeClass.get(types[i].asSubclass(Node.class))) == i, "Inconsistent graph node class index for %s", types[i]);
        }
        return result;
    }

    static void installSnippets(byte[] encoding, Object[] objects, NodeClassMap classes, ResolvedJavaMethod[] methods, int[] offsets,
                    ResolvedJavaMethod[] targets, Class<?>[] implementations) {
        var providers = RuntimeCompilationSupport.getImageBuildRuntimeConfig().getProviders();
        var replacements = (SubstrateReplacements) providers.getReplacements();
        var plugins = GuestSnippetPlugins.create(providers, targets, implementations);
        replacements.installGuestSnippets(encoding, objects, classes, methods, offsets, plugins);
    }

    static Register register(int number) {
        Register register = SubstrateTarget.getArchitecture().getRegisters().get(number);
        VMError.guarantee(register.number == number);
        return register;
    }

    static <T extends Enum<T>> EnumSet<T> enumSet(Class<T> type, T[] values) {
        var result = EnumSet.noneOf(type);
        for (T value : values) {
            result.add(value);
        }
        return result;
    }
}
