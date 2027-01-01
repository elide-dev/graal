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

import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.nodes.graphbuilderconf.GeneratedInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.GeneratedPluginInjectionProvider;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Rebuild the delayed snippet plugins selected by the builder. Their injected word types,
 * snippet reflection and foreign calls must belong to the application compiler.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestSnippetPlugins {
    private GuestSnippetPlugins() {
    }

    public static InvocationPlugins create(Providers providers, ResolvedJavaMethod[] targets, Class<?>[] implementations) {
        VMError.guarantee(targets.length == implementations.length, "Missing implementation for a delayed snippet plugin");
        GeneratedPluginInjectionProvider injection = providers.getReplacements();
        Map<ResolvedJavaMethod, InvocationPlugin> plugins = new HashMap<>(targets.length);
        for (int i = 0; i < targets.length; i++) {
            ResolvedJavaMethod target = targets[i];
            Class<? extends GeneratedInvocationPlugin> implementation = implementations[i].asSubclass(GeneratedInvocationPlugin.class);
            // Generated constructors are package-private. Open just the declaring package to
            // ReflectionUtil during image generation and retain only the initialized plugin.
            var constructor = ReflectionUtil.lookupConstructor(implementation, GeneratedPluginInjectionProvider.class);
            InvocationPlugin plugin = ReflectionUtil.newInstance(constructor, injection);
            VMError.guarantee(plugin.matchesMethod(target), "Delayed snippet plugin %s does not match %s", implementation, target);
            InvocationPlugin previous = plugins.put(target, plugin);
            VMError.guarantee(previous == null, "Duplicate delayed snippet plugin for %s", target);
        }
        return new InvocationPlugins(plugins, null);
    }
}
