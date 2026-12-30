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

import java.lang.module.ModuleDescriptor;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.NativeImageClassLoaderOptions;
import com.oracle.svm.guest.staging.core.jdk.GuestModuleLayerBuilder;
import com.oracle.svm.shared.option.LocatableMultiOptionValue.ValueWithOrigin;
import com.oracle.svm.shared.option.OptionOrigin;
import com.oracle.svm.shared.util.ReflectionUtil;

import jdk.graal.compiler.test.AddExports;

@AddExports({"java.base/jdk.internal.loader", "java.base/jdk.internal.module"})
public class GuestModuleLayerBuilderTest {
    @Test
    public void dynamicProxyModuleRetainsDescriptorAndLoader() {
        ClassLoader loader = getClass().getClassLoader();
        Module module = Proxy.newProxyInstance(loader, new Class<?>[]{Runnable.class}, (proxy, method, args) -> null).getClass().getModule();
        var descriptor = module.getDescriptor();
        var packages = GuestModuleLayerBuilder.proxyPackages(descriptor);
        Assert.assertEquals(descriptor, GuestModuleLayerBuilder.proxyDescriptor(module.getName(), Set.of(packages)));
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        Module runtime = builder.runtimeModule(loader, module.getName(), descriptor, false);
        Assert.assertSame(descriptor, runtime.getDescriptor());
        Assert.assertSame(loader, runtime.getClassLoader());
        Assert.assertNull(runtime.getLayer());

        // A compiled builder can find its own proxy by name even though a new guest cannot
        // resolve it through a module finder.
        Module base = builder.runtimeModule(null, "java.base", null, false);
        ModuleLayer layer = builder.build(new String[]{"java.base"}, new Module[]{base, runtime}, true);
        Assert.assertSame(runtime, layer.findModule(module.getName()).orElseThrow());
        Assert.assertFalse(ModuleLayerFeature.hasModuleReference(runtime));
        Assert.assertTrue(ModuleLayerFeature.hasModuleReference(base));
        Assert.assertSame(runtime, builder.runtimeModule(loader, module.getName(), null, false));
    }

    @Test
    public void resynthesisKeepsIdentityAndRemovesPrototypeEntries() {
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        Module base = builder.runtimeModule(null, "java.base", null, false);
        Module logging = builder.runtimeModule(null, "java.logging", null, false);
        ModuleLayer prototype = builder.build(new String[]{"java.base", "java.logging"}, new Module[]{base, logging}, false);
        Assert.assertSame(prototype, logging.getLayer());
        Assert.assertSame(base, prototype.findModule("java.base").orElseThrow());
        Map<String, ?> packages = ReflectionUtil.readField(GuestModuleLayerBuilder.class, "packageToModule", builder);
        Assert.assertNotNull(packages.get("java.lang"));
        Assert.assertSame(packages.get("java.lang"), packages.get("java.util"));
        Assert.assertNotNull(packages.get("java.util.logging"));
        Assert.assertNotSame(packages.get("java.lang"), packages.get("java.util.logging"));

        GuestModuleLayerBuilder.setPackages(base, true, new String[]{"java.lang"}, new Module[][]{{logging}}, true);
        Assert.assertTrue(base.isOpen("java.lang", logging));
        ModuleLayer runtime = builder.build(new String[]{"java.base"}, new Module[]{base}, true);
        Assert.assertFalse(base.isOpen("java.lang", logging));
        Assert.assertSame(base, builder.runtimeModule(null, "java.base", null, false));
        Assert.assertSame(runtime, base.getLayer());
        Assert.assertEquals(Set.of(base), runtime.modules());
        Assert.assertFalse(packages.containsKey("java.util.logging"));
        Assert.assertNotNull(packages.get("java.lang"));
        Assert.assertSame(ModuleLayer.boot(), Object.class.getModule().getLayer());
    }

    @Test
    public void loaderMapSurvivesAnEmptySelection() {
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        ClassLoader platform = ClassLoader.getPlatformClassLoader();
        Map<String, ?> selected = builder.loaderModules(platform);
        Assert.assertTrue(selected.isEmpty());
        Module base = builder.runtimeModule(null, "java.base", null, false);
        Module logging = builder.runtimeModule(platform, "java.logging", null, false);
        builder.build(new String[]{"java.base", "java.logging"}, new Module[]{base, logging}, false);
        Assert.assertEquals(Set.of("java.logging"), selected.keySet());

        builder.build(new String[]{"java.base"}, new Module[]{base}, true);
        Assert.assertSame(selected, builder.loaderModules(platform));
        Assert.assertTrue(selected.isEmpty());
    }

    @Test
    public void mixedTargetsResolveInTheImageLayer() {
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        Module base = builder.runtimeModule(null, "java.base", null, false);
        Module logging = builder.runtimeModule(null, "java.logging", null, false);
        ModuleLayer layer = builder.build(new String[]{"java.base", "java.logging"}, new Module[]{base, logging}, false);
        var value = new ValueWithOrigin<>("java.base/java.lang=ALL-UNNAMED,java.logging", OptionOrigin.commandLineAPIOptionOriginSingleton);
        var grant = NativeImageClassLoaderSupport.asAddExportsAndOpensAndReadsFormatValue(NativeImageClassLoaderOptions.AddOpens, value, layer::findModule);
        Assert.assertSame(base, grant.module());
        Assert.assertTrue(grant.allUnnamed());
        Assert.assertEquals(1, grant.targetModules().size());
        Assert.assertSame(logging, grant.targetModules().getFirst());
    }

    @Test
    public void privateModuleRetainsOnlyItsOwnNativeAccess() {
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        ModuleDescriptor runtime = ModuleDescriptor.newModule("runtime.internal").build();
        ModuleDescriptor app = ModuleDescriptor.newModule("application").build();
        Module library = builder.runtimeModule(loader, runtime.name(), runtime, true);
        Module client = builder.runtimeModule(loader, app.name(), app, false);
        Assert.assertNull(library.getLayer());
        Assert.assertTrue(library.isNativeAccessEnabled());
        Assert.assertFalse(client.isNativeAccessEnabled());
        Assert.assertSame(library, builder.runtimeModule(loader, runtime.name(), runtime, false));
        Assert.assertTrue(library.isNativeAccessEnabled());
    }

    @Test
    public void grantsRetainTheirSpecificTargets() {
        GuestModuleLayerBuilder builder = new GuestModuleLayerBuilder();
        Module base = builder.runtimeModule(null, "java.base", null, false);
        Module logging = builder.runtimeModule(null, "java.logging", null, false);
        Module other = builder.runtimeModule(ClassLoader.getPlatformClassLoader(), null, null, false);
        GuestModuleLayerBuilder.setAccess(logging, new Module[]{base}, true);
        GuestModuleLayerBuilder.setPackages(base, false, new String[]{"java.lang"}, new Module[][]{{logging}}, true);
        GuestModuleLayerBuilder.setPackages(base, true, new String[]{"java.util"}, new Module[][]{{other}}, true);
        Assert.assertTrue(logging.canRead(base));
        Assert.assertFalse(logging.canRead(other));
        Assert.assertTrue(base.isExported("java.lang", logging));
        Assert.assertFalse(base.isOpen("java.lang", logging));
        Assert.assertFalse(base.isExported("java.lang", other));
        Assert.assertFalse(base.isOpen("java.util", logging));
        Assert.assertTrue(base.isOpen("java.util", other));
        Assert.assertEquals(Boolean.TRUE, ReflectionUtil.readField(Module.class, "enableNativeAccess", logging));
    }
}
