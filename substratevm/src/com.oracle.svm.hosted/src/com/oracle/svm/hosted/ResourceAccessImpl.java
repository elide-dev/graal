/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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

import java.util.ResourceBundle;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.dynamicaccess.ResourceAccess;
import org.graalvm.nativeimage.impl.RuntimeResourceSupport;

import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIResourceAccess;

import jdk.graal.compiler.vmaccess.ResolvedJavaModule;
import jdk.vm.ci.meta.JavaConstant;

public final class ResourceAccessImpl implements ResourceAccess, JVMCIResourceAccess {

    private final InternalResourceAccess rdaInstance;
    private static ResourceAccessImpl instance;

    private ResourceAccessImpl() {
        rdaInstance = InternalResourceAccess.singleton();
    }

    public static ResourceAccessImpl singleton() {
        if (instance == null) {
            instance = new ResourceAccessImpl();
        }
        return instance;
    }

    @Override
    public void register(AccessCondition condition, Module module, String pattern) {
        DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, pattern);
        rdaInstance.register(condition, module, pattern);
    }

    @Override
    public void registerResourceBundle(AccessCondition condition, ResourceBundle... bundles) {
        for (ResourceBundle bundle : bundles) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, bundle.getBaseBundleName());
            rdaInstance.registerResourceBundle(condition, bundle);
        }
    }

    @Override
    public void register(AccessCondition condition, ResolvedJavaModule module, String pattern) {
        registerInModule(condition, module == null ? null : module.getName(), pattern);
    }

    private void registerInModule(AccessCondition condition, String moduleName, String pattern) {
        DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, pattern);
        ResourcesFeature.withResourceModule(moduleName, module -> rdaInstance.register(condition, module, pattern));
    }

    /** Resolve the guest module against the image layer, without defining it in the builder. */
    @GuestInvoked
    public void registerResource(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Module.class) JavaConstant module, String pattern) {
        registerInModule(JVMCIAccessCondition.guestAccessCondition(condition), GuestResourceAccess.moduleName(module), pattern);
    }

    @Override
    public void registerResourceBundle(AccessCondition condition, JavaConstant... bundles) {
        for (JavaConstant bundle : bundles) {
            registerResourceBundle(condition, bundle);
        }
    }

    /**
     * Guest-invoked method for resource bundle registration.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param bundles a {@link JavaConstant} representing the guest {@code ResourceBundle[]} to register
     * @see ResourceAccess#registerResourceBundle(AccessCondition, java.util.ResourceBundle...)
     */
    @GuestInvoked
    public void registerResourceBundles(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(ResourceBundle[].class) JavaConstant bundles) {
        AccessCondition accessCondition = JVMCIAccessCondition.guestAccessCondition(condition);
        GuestAccess guestAccess = GuestAccess.get();
        guestAccess.asGuestArrayElements(bundles, guestAccess.lookupType(ResourceBundle.class)).forEach(bundle -> registerResourceBundle(accessCondition, bundle));
    }

    private void registerResourceBundle(AccessCondition condition, @GuestType(ResourceBundle.class) JavaConstant bundle) {
        String name = GuestResourceAccess.bundleName(bundle);
        DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, name);
        RuntimeResourceSupport.singleton().addResourceBundles(condition, false, name);
    }
}
