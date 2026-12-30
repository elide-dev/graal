/*
 * Copyright (c) 2017, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.invoke;

import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;

/** Populates the lazily initialized stable caches in the VM that owns the handle. */
@Platforms(Platform.HOSTED_ONLY.class)
public final class VarHandleInitialization {
    private VarHandleInitialization() {
    }

    public static void initialize(Object obj) {
        if (obj instanceof VarHandle varHandle) {
            eagerlyInitializeVarHandle(varHandle);
        } else if (varFormClass.isInstance(obj)) {
            /*
             * VarForm is initialized as a part of VarHandle initialization, but VarForm is in some
             * cases discovered sooner than its VarHandle, so we make sure it is initialized eagerly
             * even then.
             */
            eagerlyInitializeVarForm(obj);
        }
    }

    private static final Field varHandleVFormField = ReflectionUtil.lookupField(VarHandle.class, "vform");
    private static final Class<?> varFormClass = ReflectionUtil.lookupClass(false, "java.lang.invoke.VarForm");
    private static final Method varFormGetMethodTypeMethod = ReflectionUtil.lookupMethod(varFormClass, "getMethodType_V", int.class);
    private static final Method varFormGetMemberNameOrNullMethod = ReflectionUtil.lookupMethod(varFormClass, "getMemberNameOrNull", int.class);
    private static final Method varHandleGetMethodHandleMethod = ReflectionUtil.lookupMethod(VarHandle.class, "getMethodHandle", int.class);

    public static void eagerlyInitializeVarHandle(VarHandle varHandle) {
        try {
            eagerlyInitializeVarForm(varHandleVFormField.get(varHandle));

            /*
             * The AccessMode used for the access that we are going to intrinsify is hidden in a
             * AccessDescriptor object that is also passed in as a parameter to the intrinsified
             * method. Initializing all AccessMode enum values is easier than trying to extract the
             * actual AccessMode.
             */
            for (VarHandle.AccessMode accessMode : VarHandle.AccessMode.values()) {
                /*
                 * Force initialization of the @Stable field VarHandle.vform.memberName_table.
                 */
                boolean isAccessModeSupported = varHandle.isAccessModeSupported(accessMode);
                /*
                 * Force initialization of the @Stable field
                 * VarHandle.typesAndInvokers.methodType_table.
                 */
                varHandle.accessModeType(accessMode);

                if (isAccessModeSupported) {
                    /* Force initialization of the @Stable field VarHandle.methodHandleTable. */
                    varHandleGetMethodHandleMethod.invoke(varHandle, accessMode.ordinal());
                }
            }
        } catch (ReflectiveOperationException ex) {
            throw VMError.shouldNotReachHere(ex);
        }
    }

    private static void eagerlyInitializeVarForm(Object varForm) {
        try {
            /*
             * The field VarHandle.vform.methodType_V_table is a @Stable field but initialized
             * lazily on first access. Therefore, constant folding can happen only after
             * initialization has happened. We force initialization by invoking the method
             * VarHandle.vform.getMethodType_V(0).
             */
            varFormGetMethodTypeMethod.invoke(varForm, 0);
            try {
                for (VarHandle.AccessMode accessMode : VarHandle.AccessMode.values()) {
                    /* Make sure VarForm.memberName_table is initialized. */
                    varFormGetMemberNameOrNullMethod.invoke(varForm, accessMode.ordinal());
                }
            } catch (IllegalArgumentException | InvocationTargetException ignored) {
                /*
                 * VarForm.memberName_table can be null for VarForms used by IndirectVarHandles,
                 * which leads to IllegalArgumentException or InvocationTargetException.
                 */
            }
        } catch (ReflectiveOperationException ex) {
            throw VMError.shouldNotReachHere(ex);
        }
    }
}
