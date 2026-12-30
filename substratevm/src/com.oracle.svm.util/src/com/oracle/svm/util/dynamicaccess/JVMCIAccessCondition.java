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
package com.oracle.svm.util.dynamicaccess;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.TypeReachabilityCondition;

import com.oracle.svm.shared.meta.GuestTypeReachabilityCondition;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * A condition on a guest type. Unlike a builder class literal, the resolved type preserves the
 * defining loader. Only an unconditional registration uses the shared SDK marker in both VMs.
 */
public record JVMCIAccessCondition(ResolvedJavaType type, boolean runtimeChecked) implements GuestTypeReachabilityCondition {

    @Override
    public String typeName() {
        return type.toClassName();
    }

    public static AccessCondition guestAccessCondition(JavaConstant condition) {
        if (condition == null || condition.isNull()) {
            return null;
        }
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            return guest.getSnippetReflection().asObject(AccessCondition.class, condition);
        }
        ResolvedJavaType conditionType = guest.lookupType(TypeReachabilityCondition.class);
        if (!conditionType.isInstance(condition)) {
            throw new IllegalArgumentException("Condition must be created by AccessCondition.unconditional or AccessCondition.typeReached.");
        }
        JavaConstant mirror = JVMCIReflectionUtil.readInstanceField(condition, conditionType, "type");
        ResolvedJavaType type = guest.getProviders().getConstantReflection().asJavaType(mirror);
        boolean runtimeChecked = JVMCIReflectionUtil.readInstanceField(condition, conditionType, "runtimeChecked").asBoolean();
        return create(type, runtimeChecked);
    }

    /**
     * @see AccessCondition#typeReached(Class)
     */
    public static AccessCondition typeReached(ResolvedJavaType type) {
        return create(type, true);
    }

    public static AccessCondition create(ResolvedJavaType type, boolean runtimeChecked) {
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            return TypeReachabilityCondition.create(OriginalClassProvider.getJavaClass(type), runtimeChecked);
        }
        if (type.equals(guest.elements.java_lang_Object)) {
            return AccessCondition.unconditional();
        }
        return new JVMCIAccessCondition(type, runtimeChecked);
    }

    /** Recreate the SDK condition in the VM that owns the registered runtime data. */
    public static JavaConstant asGuestCondition(AccessCondition condition) {
        GuestAccess guest = GuestAccess.get();
        var create = guest.lookupMethod(guest.lookupType(TypeReachabilityCondition.class), "create", Class.class, boolean.class);
        var type = guest.getProviders().getConstantReflection().asJavaClass(getType(condition));
        return guest.invokeStatic(create, type, JavaConstant.forBoolean(isRuntimeChecked(condition)));
    }

    public static ResolvedJavaType getType(AccessCondition condition) {
        if (condition instanceof JVMCIAccessCondition resolved) {
            return resolved.type();
        }
        return GuestAccess.get().lookupType(((TypeReachabilityCondition) condition).getType());
    }

    public static boolean isRuntimeChecked(AccessCondition condition) {
        if (condition instanceof JVMCIAccessCondition resolved) {
            return resolved.runtimeChecked();
        }
        return ((TypeReachabilityCondition) condition).isRuntimeChecked();
    }
}
