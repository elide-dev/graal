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
package com.oracle.svm.graal.hosted.runtimecompilation;

import java.util.IdentityHashMap;
import java.util.Map;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.graal.nodes.SubstrateNarrowOopStamp;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.core.common.type.FloatStamp;
import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.Stamp;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.PiNode;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ProfileData.ProfileSource;
import jdk.graal.compiler.nodes.ProfileData.SwitchProbabilityData;
import jdk.graal.compiler.nodes.calc.IntegerBelowNode;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode;
import jdk.graal.compiler.vector.nodes.type.VectorStamp;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Rebuild immutable graph values with the application compiler's own factories. Some stamps are
 * compared by identity, and a stamp inside a pair or vector may also occur in the object table.
 */
final class GuestCompilerValues {
    private final GuestAccess guest = GuestAccess.get();
    private final GuestCompilerMetadata metadata;
    private final Map<Object, JavaConstant> values = new IdentityHashMap<>();
    private final ResolvedJavaMethod createInteger;
    private final ResolvedJavaMethod createFloat;
    private final ResolvedJavaMethod newObject;
    private final ResolvedJavaMethod newVector;
    private final ResolvedJavaMethod createPair;
    private final ResolvedJavaMethod createBranch;
    private final ResolvedJavaMethod createSwitch;

    GuestCompilerValues(GuestCompilerMetadata metadata) {
        this.metadata = metadata;
        var meta = guest.getProviders().getMetaAccess();
        createInteger = guest.lookupMethod(guest.lookupType(IntegerStamp.class), "create", int.class, long.class, long.class, long.class, long.class, boolean.class);
        createFloat = guest.lookupMethod(guest.lookupType(FloatStamp.class), "create", int.class, double.class, double.class, boolean.class);
        newObject = JVMCIReflectionUtil.getDeclaredConstructor(meta, ObjectStamp.class, ResolvedJavaType.class, boolean.class, boolean.class, boolean.class, boolean.class);
        newVector = JVMCIReflectionUtil.getDeclaredConstructor(meta, VectorStamp.class, Stamp.class);
        createPair = guest.lookupMethod(guest.lookupType(StampPair.class), "create", Stamp.class, Stamp.class);
        createBranch = guest.lookupMethod(guest.lookupType(BranchProbabilityData.class), "create", double.class, ProfileSource.class);
        createSwitch = guest.lookupMethod(guest.lookupType(SwitchProbabilityData.class), "create", double[].class, ProfileSource.class);

        var factory = guest.lookupType(StampFactory.class);
        var forKind = guest.lookupMethod(factory, "forKind", JavaKind.class);
        var empty = guest.lookupMethod(factory, "empty", JavaKind.class);
        for (JavaKind kind : JavaKind.values()) {
            JavaConstant guestKind = staticField(JavaKind.class, kind.name());
            values.put(StampFactory.forKind(kind), guest.invokeStatic(forKind, guestKind));
            values.put(StampFactory.empty(kind), guest.invokeStatic(empty, guestKind));
        }
        cache(StampFactory.pointer(), "pointer");
        cache(StampFactory.objectNonNull(), "objectNonNull");
        cache(StampFactory.alwaysNull(), "alwaysNull");
        cache(StampFactory.tautology(), "tautology");
        cache(StampFactory.contradiction(), "contradiction");
        cache(StampFactory.positiveInt(), "positiveInt");
        cache(StampFactory.nonZeroInt(), "nonZeroInt");
        cache(StampFactory.nonZeroLong(), "nonZeroLong");
    }

    private void cache(Stamp stamp, String name) {
        values.put(stamp, guest.invokeStatic(guest.lookupMethod(guest.lookupType(StampFactory.class), name)));
    }

    /** Returns a builder null for unsupported values, including unsupported nested stamps. */
    JavaConstant value(Object original) {
        JavaConstant existing = values.get(original);
        if (existing != null) {
            return existing;
        }
        // A recursive lookup may add entries, so do not use computeIfAbsent here.
        JavaConstant result = switch (original) {
            case IntegerStamp stamp -> integer(stamp);
            case FloatStamp stamp -> floating(stamp);
            case PiNode.PlaceholderStamp _ -> guest.invokeStatic(guest.lookupMethod(guest.lookupType(PiNode.PlaceholderStamp.class), "singleton"));
            case ObjectStamp stamp when stamp.getClass() == ObjectStamp.class -> object(stamp);
            case SubstrateNarrowOopStamp stamp -> {
                var ctor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), SubstrateNarrowOopStamp.class, ResolvedJavaType.class,
                                boolean.class, boolean.class, boolean.class, boolean.class, CompressEncoding.class);
                var type = stamp.type() == null ? JavaConstant.NULL_POINTER : metadata.type(stamp.type());
                yield guest.invoke(ctor, null, type, JavaConstant.forBoolean(stamp.isExactType() || stamp.isEmpty()), JavaConstant.forBoolean(stamp.nonNull()),
                                JavaConstant.forBoolean(stamp.alwaysNull()), JavaConstant.forBoolean(stamp.isAlwaysArray()), GuestImageSingletonSupport.lookup(CompressEncoding.class));
            }
            case VectorStamp stamp when stamp.getClass() == VectorStamp.class -> {
                JavaConstant element = value(stamp.getElementStamp());
                yield element == null ? null : guest.invoke(newVector, null, element);
            }
            case StampPair pair -> {
                JavaConstant trusted = value(pair.getTrustedStamp());
                JavaConstant unchecked = pair.getUncheckedStamp() == null ? JavaConstant.NULL_POINTER : value(pair.getUncheckedStamp());
                yield trusted == null || unchecked == null ? null : guest.invokeStatic(createPair, trusted, unchecked);
            }
            case BranchProbabilityData profile -> guest.invokeStatic(createBranch, JavaConstant.forDouble(profile.getDesignatedSuccessorProbability()), source(profile.getProfileSource()));
            case SwitchProbabilityData profile -> guest.invokeStatic(createSwitch, guest.getSnippetReflection().forObject(profile.getKeyProbabilities()), source(profile.getProfileSource()));
            case IntegerBelowNode.BelowOp op when op.getClass() == IntegerBelowNode.BelowOp.class -> staticField(IntegerBelowNode.class, "OP");
            case IntegerLessThanNode.LessThanOp op when op.getClass() == IntegerLessThanNode.LessThanOp.class -> staticField(IntegerLessThanNode.class, "OP");
            case null, default -> null;
        };
        if (result != null) {
            values.put(original, result);
        }
        return result;
    }

    private JavaConstant integer(IntegerStamp stamp) {
        JavaConstant bits = JavaConstant.forInt(stamp.getBits());
        if (stamp.isUnrestricted()) {
            return guest.invokeStatic(guest.lookupMethod(guest.lookupType(IntegerStamp.class), "create", int.class), bits);
        }
        // A stamp can exclude zero even if both the bounds and masks allow it.
        return guest.invokeStatic(createInteger, bits, JavaConstant.forLong(stamp.lowerBound()), JavaConstant.forLong(stamp.upperBound()),
                        JavaConstant.forLong(stamp.mustBeSet()), JavaConstant.forLong(stamp.mayBeSet()), JavaConstant.forBoolean(stamp.contains(0)));
    }

    private JavaConstant floating(FloatStamp stamp) {
        JavaConstant bits = JavaConstant.forInt(stamp.getBits());
        // Empty stamps do not expose their bounds.
        if (stamp.isEmpty() || stamp.isNaN() || stamp.isUnrestricted()) {
            String name = stamp.isEmpty() ? "createEmpty" : stamp.isNaN() ? "createNaN" : "createUnrestricted";
            return guest.invokeStatic(guest.lookupMethod(guest.lookupType(FloatStamp.class), name, int.class), bits);
        }
        return guest.invokeStatic(createFloat, bits, JavaConstant.forDouble(stamp.lowerBound()), JavaConstant.forDouble(stamp.upperBound()), JavaConstant.forBoolean(stamp.isNonNaN()));
    }

    private JavaConstant object(ObjectStamp stamp) {
        JavaConstant type = stamp.type() == null ? JavaConstant.NULL_POINTER : metadata.type(stamp.type());
        // A null type with the exact bit set encodes the empty stamp. isExactType hides that bit.
        return guest.invoke(newObject, null, type, JavaConstant.forBoolean(stamp.isExactType() || stamp.isEmpty()), JavaConstant.forBoolean(stamp.nonNull()),
                        JavaConstant.forBoolean(stamp.alwaysNull()), JavaConstant.forBoolean(stamp.isAlwaysArray()));
    }

    private JavaConstant source(ProfileSource source) {
        return staticField(ProfileSource.class, source.name());
    }

    private JavaConstant staticField(Class<?> owner, String name) {
        var type = guest.lookupType(owner);
        type.initialize();
        return JVMCIReflectionUtil.readStaticField(type, name);
    }
}
