/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.espresso.vmaccess;

import org.graalvm.polyglot.Value;

import com.oracle.truffle.espresso.jvmci.meta.EspressoResolvedObjectType;

import jdk.vm.ci.common.JVMCIError;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

final class EspressoExternalObjectConstant implements JavaConstant {
    private final EspressoExternalVMAccess access;
    private volatile EspressoResolvedObjectType type;
    private final Value value;
    private int identityHash;

    EspressoExternalObjectConstant(EspressoExternalVMAccess access, Value value) {
        this(access, value, value.isNull());
    }

    private EspressoExternalObjectConstant(EspressoExternalVMAccess access, Value value, boolean isNull) {
        JVMCIError.guarantee(!isNull, "Value must not be null");
        this.access = access;
        this.value = value;
    }

    static JavaConstant forValue(EspressoExternalVMAccess access, Value value) {
        return value.isNull() ? JavaConstant.NULL_POINTER : new EspressoExternalObjectConstant(access, value, false);
    }

    @Override
    public JavaKind getJavaKind() {
        return JavaKind.Object;
    }

    @Override
    public boolean isNull() {
        return false;
    }

    @Override
    public boolean isDefaultForKind() {
        return false;
    }

    @Override
    public Object asBoxedPrimitive() {
        throw new IllegalArgumentException();
    }

    @Override
    public int asInt() {
        throw new IllegalArgumentException();
    }

    @Override
    public boolean asBoolean() {
        throw new IllegalArgumentException();
    }

    @Override
    public long asLong() {
        throw new IllegalArgumentException();
    }

    @Override
    public float asFloat() {
        throw new IllegalArgumentException();
    }

    @Override
    public double asDouble() {
        throw new IllegalArgumentException();
    }

    @Override
    public String toValueString() {
        return "Instance<" + getType().toJavaName() + ":" + value + ">";
    }

    public EspressoResolvedObjectType getType() {
        // Many heap edges resolve to an already scanned object. Avoid crossing into the
        // guest for its mirror until a consumer actually needs the type.
        EspressoResolvedObjectType result = type;
        if (result == null) {
            Value mirror = value.getMetaObject();
            JVMCIError.guarantee(mirror != null, "Value must have a meta object");
            type = result = access.objectType(mirror);
        }
        return result;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        EspressoExternalObjectConstant that = (EspressoExternalObjectConstant) o;
        // Never assign a hash for an equality check. An unknown hash or a collision
        // still requires the ordinary identity check.
        int hash = identityHash;
        int otherHash = that.identityHash;
        if (hash != 0 && otherHash != 0 && hash != otherHash) {
            return false;
        }
        // Different guest classes cannot denote the same object. In particular, most heap
        // constants can skip polyglot identity checks against the standard streams.
        EspressoResolvedObjectType left = type;
        EspressoResolvedObjectType right = that.type;
        return (left == null || right == null || left.equals(right)) && value.equals(that.value);
    }

    @Override
    public int hashCode() {
        return guestHashCode();
    }

    int guestHashCode() {
        // Delay assignment until requested. The image writer can install a specific guest
        // identity hash before the first lookup. Once assigned, the hash is immutable.
        int hash = identityHash;
        if (hash == 0) {
            hash = value.hashCode();
            identityHash = hash;
        }
        return hash;
    }

    Value getValue() {
        return value;
    }
}
