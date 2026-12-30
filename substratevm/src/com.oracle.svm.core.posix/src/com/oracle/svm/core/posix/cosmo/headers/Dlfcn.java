/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2026, 2026, Elide Technologies, Inc. All rights reserved.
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
package com.oracle.svm.core.posix.cosmo.headers;

import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.constant.CConstant;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.VoidPointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.impl.Word;

// Checkstyle: stop

/**
 * Cosmopolitan 5.1 provides the host loader in libcosmo. Its POSIX dlopen and dlsym are
 * compatibility stubs. Loading and lookup can block, so they need ordinary native transitions.
 */
@CContext(CosmoDirectives.class)
public class Dlfcn {

    @CConstant
    public static native int RTLD_LAZY();

    @CConstant
    public static native int RTLD_NOW();

    @CConstant
    public static native int RTLD_GLOBAL();

    @CConstant
    public static native int RTLD_LOCAL();

    @CConstant
    public static native PointerBase RTLD_DEFAULT();

    private static VoidPointer asVoidPointer(PointerBase value) {
        return Word.pointer(value.rawValue());
    }

    public static PointerBase dlopen(CCharPointer file, int mode) {
        return CosmoLoader.cosmo_dlopen(file, mode);
    }

    public static int dlclose(PointerBase handle) {
        return CosmoLoader.cosmo_dlclose(asVoidPointer(handle));
    }

    public static PointerBase dlsym(PointerBase handle, CCharPointer name) {
        return CosmoLoader.cosmo_dlsym(asVoidPointer(handle), name);
    }

    public static PointerBase dltramp(PointerBase function) {
        return CosmoLoader.cosmo_dltramp(asVoidPointer(function));
    }

    public static CCharPointer dlerror() {
        return CosmoLoader.cosmo_dlerror();
    }
}
