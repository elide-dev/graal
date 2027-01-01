/*
 * Copyright (c) 2020, 2021, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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
package com.oracle.truffle.espresso.substitutions.standard;

import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;
import com.oracle.truffle.espresso.substitutions.EspressoSubstitutions;
import com.oracle.truffle.espresso.substitutions.Inject;
import com.oracle.truffle.espresso.substitutions.JavaType;
import com.oracle.truffle.espresso.substitutions.Substitution;

/**
 * Espresso uses the Java implementations of vector operations. During image generation the
 * application's compiler separately supplies the CPU features of the Native Image target.
 */
@EspressoSubstitutions
public final class Target_jdk_internal_vm_vector_VectorSupport {
    @Substitution
    public static int registerNatives() {
        return 0;
    }

    @Substitution
    public static int getMaxLaneCount(@SuppressWarnings("unused") @JavaType(Class.class) StaticObject elementType) {
        // VectorShape uses its portable minimum when the VM has no vector intrinsics.
        return -1;
    }

    @Substitution
    public static @JavaType(String.class) StaticObject getCPUFeatures(@Inject EspressoContext context) {
        return context.getMeta().toGuestString("");
    }
}
