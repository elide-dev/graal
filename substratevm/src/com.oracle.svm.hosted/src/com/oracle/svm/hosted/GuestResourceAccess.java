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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeResourceSupport;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;

import jdk.vm.ci.meta.JavaConstant;

/** Reads resource registration arguments in the guest and leaves collection to the builder. */
public final class GuestResourceAccess {
    private final RuntimeResourceSupport<AccessCondition> registry = RuntimeResourceSupport.singleton();

    private GuestResourceAccess() {
    }

    static void install() {
        GuestAccess guest = GuestAccess.get();
        var key = guest.lookupType(RuntimeResourceSupport.class);
        GuestImageSingletonSupport.add(key, guest.createHostProxy(new GuestResourceAccess(), key));
    }

    static String moduleName(@GuestType(Module.class) JavaConstant module) {
        if (module == null || module.isNull()) {
            return null;
        }
        GuestAccess guest = GuestAccess.get();
        return guest.asHostString(guest.invoke(guest.lookupMethod(guest.lookupType(Module.class), "getName"), module));
    }

    /** Use the same cache key as InternalResourceAccess, including its defining module. */
    static String bundleName(@GuestType(ResourceBundle.class) JavaConstant bundle) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant cache = JVMCIReflectionUtil.readInstanceField(bundle, guest.lookupType(ResourceBundle.class), "cacheKey");
        if (cache.isNull()) {
            throw UserError.abort("ResourceBundle instances must be obtained via ResourceBundle#getBundle.");
        }
        var key = guest.lookupType("java.util.ResourceBundle$CacheKey");
        String module = moduleName(guest.invoke(guest.lookupMethod(key, "getModule"), cache));
        String name = guest.asHostString(guest.invoke(guest.lookupMethod(key, "getName"), cache));
        return module == null ? name : module + ":" + name;
    }

    @GuestInvoked
    public void addResources(@GuestType(AccessCondition.class) JavaConstant condition, String pattern, @GuestType(String.class) JavaConstant origin) {
        registry.addResources(JVMCIAccessCondition.guestAccessCondition(condition), pattern, GuestAccess.get().asHostString(origin));
    }

    @GuestInvoked
    public void addGlob(@GuestType(AccessCondition.class) JavaConstant condition, String module, String glob, @GuestType(String.class) JavaConstant origin) {
        registry.addGlob(JVMCIAccessCondition.guestAccessCondition(condition), module, glob, GuestAccess.get().asHostString(origin));
    }

    @GuestInvoked
    public void ignoreResources(@GuestType(AccessCondition.class) JavaConstant condition, String pattern, @GuestType(String.class) JavaConstant origin) {
        registry.ignoreResources(JVMCIAccessCondition.guestAccessCondition(condition), pattern, GuestAccess.get().asHostString(origin));
    }

    @GuestInvoked
    public void addResourceBundles(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, String name) {
        registry.addResourceBundles(JVMCIAccessCondition.guestAccessCondition(condition), preserved, name);
    }

    @GuestInvoked
    public void addResourceBundles(@GuestType(AccessCondition.class) JavaConstant condition, String name, @GuestType(Collection.class) JavaConstant locales) {
        GuestAccess guest = GuestAccess.get();
        var toLanguageTag = guest.lookupMethod(guest.lookupType(Locale.class), "toLanguageTag");
        List<Locale> values = new ArrayList<>();
        GuestCollectionHelper.forEachCollectionElement(locales, locale -> values.add(Locale.forLanguageTag(guest.asHostString(guest.invoke(toLanguageTag, locale)))));
        registry.addResourceBundles(JVMCIAccessCondition.guestAccessCondition(condition), name, values);
    }

    @GuestInvoked
    public void addCondition(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Module.class) JavaConstant module, String path) {
        AccessCondition resolved = JVMCIAccessCondition.guestAccessCondition(condition);
        ResourcesFeature.withResourceModule(moduleName(module), owner -> registry.addCondition(resolved, owner, path));
    }

    @GuestInvoked
    public void addResourceEntry(@GuestType(Module.class) JavaConstant module, String path, @GuestType(String.class) JavaConstant origin) {
        String source = GuestAccess.get().asHostString(origin);
        ResourcesFeature.withResourceModule(moduleName(module), owner -> registry.addResourceEntry(owner, path, source));
    }

    @GuestInvoked
    public void addResource(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Module.class) JavaConstant module, String path, @GuestType(String.class) JavaConstant origin) {
        AccessCondition resolved = JVMCIAccessCondition.guestAccessCondition(condition);
        String source = GuestAccess.get().asHostString(origin);
        ResourcesFeature.registerModuleResource(resolved, false, moduleName(module), path, source);
    }

    @GuestInvoked
    public void injectResource(@GuestType(Module.class) JavaConstant module, String path, @GuestType(byte[].class) JavaConstant content, @GuestType(String.class) JavaConstant origin) {
        GuestAccess guest = GuestAccess.get();
        String source = guest.asHostString(origin);
        byte[] bytes = new byte[guest.getProviders().getConstantReflection().readArrayLength(content)];
        guest.copyMemory(content, 0, bytes.length, bytes, 0);
        ResourcesFeature.withResourceModule(moduleName(module), owner -> registry.injectResource(owner, path, bytes, source));
    }
}
