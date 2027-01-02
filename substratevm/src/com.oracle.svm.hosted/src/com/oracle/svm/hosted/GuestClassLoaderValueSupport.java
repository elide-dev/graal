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

import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.layeredimagesingleton.LoadedLayeredImageSingletonInfo;
import com.oracle.svm.guest.staging.core.jdk.RuntimeClassLoaderValueSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.module.ServicesCatalog;
import jdk.vm.ci.meta.JavaConstant;

/** Registers the runtime class-loader value maps in the VM that owns the module layers. */
@AutomaticallyRegisteredFeature
final class GuestClassLoaderValueSupport implements InternalFeature {
    @Override
    public void duringSetup(DuringSetupAccess access) {
        if (ImageSingletons.lookup(LoadedLayeredImageSingletonInfo.class).handledDuringLoading(RuntimeClassLoaderValueSupport.class)) {
            return;
        }
        GuestAccess guest = GuestAccess.get();
        var type = guest.lookupType(RuntimeClassLoaderValueSupport.class);
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.lookupType(ClassLoader.class));
        /* ClassLoaders.bootLoader() is package-private. Resolve it in the same VM as the maps. */
        JavaConstant bootLoader = BootLoaderSupport.getGuestBootLoader();
        JavaConstant support = guest.invoke(constructor, null, bootLoader);
        // Assign reproducible buckets in the owning VM before either image key is used.
        var reflection = guest.getProviders().getConstantReflection();
        JavaConstant services = reflection.readFieldValue(JVMCIReflectionUtil.getUniqueDeclaredField(type, "servicesCatalogCLV"), support);
        JavaConstant layers = reflection.readFieldValue(JVMCIReflectionUtil.getUniqueDeclaredField(type, "moduleLayerCLV"), support);
        reflection.makeIdentityHashCode(services, ServicesCatalog.class.getName().hashCode() & Integer.MAX_VALUE);
        reflection.makeIdentityHashCode(layers, ModuleLayer.class.getName().hashCode() & Integer.MAX_VALUE);
        GuestImageSingletonSupport.add(type, support);
    }

    static @GuestType(ConcurrentHashMap.class) JavaConstant createPrototype(@GuestType(ModuleLayer.class) JavaConstant runtimeLayer) {
        GuestAccess guest = GuestAccess.get();
        var type = guest.lookupType(RuntimeClassLoaderValueSupport.class);
        return guest.invoke(guest.lookupMethod(type, "createPrototype", ModuleLayer.class), GuestImageSingletonSupport.lookup(type), runtimeLayer);
    }

    static void update(@GuestType(ModuleLayer.class) JavaConstant runtimeLayer) {
        GuestAccess guest = GuestAccess.get();
        var type = guest.lookupType(RuntimeClassLoaderValueSupport.class);
        guest.invoke(guest.lookupMethod(type, "update", ModuleLayer.class), GuestImageSingletonSupport.lookup(type), runtimeLayer);
    }
}
