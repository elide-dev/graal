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
package com.oracle.svm.core;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

/**
 * Registers stateless, no-argument hooks directly in the VM that owns the image heap. The shared
 * builder uses the same registry, so each hook is constructed and scheduled exactly once.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestRuntimeHooks {
    private GuestRuntimeHooks() {
    }

    public static void addInitializationHook(Class<? extends RuntimeSupport.Hook> hook) {
        addHook("addInitializationHook", hook);
    }

    public static void addStartupHook(Class<? extends RuntimeSupport.Hook> hook) {
        addHook("addStartupHook", hook);
    }

    public static void addTearDownHook(Class<? extends RuntimeSupport.Hook> hook) {
        addHook("addTearDownHook", hook);
    }

    private static void addHook(String operation, Class<? extends RuntimeSupport.Hook> hook) {
        GuestAccess guest = GuestAccess.get();
        var register = guest.lookupMethod(guest.lookupType(RuntimeSupport.class), operation, RuntimeSupport.Hook.class);
        guest.invoke(register, GuestImageSingletonSupport.lookup(RuntimeSupport.class), JVMCIReflectionUtil.newInstance(guest.lookupType(hook)));
    }
}
