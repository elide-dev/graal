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
package com.oracle.svm.graal.meta;

import java.util.Arrays;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Constructs compiler metadata in the guest from analysis identities in the builder. A specialized
 * universe can supply a final argument to each guest factory, for example partial evaluation
 * metadata. The argument itself must already belong to the guest.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public class GuestUniverseFactory {
    protected final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaMethod createType;
    private final ResolvedJavaMethod createMethod;
    private final ResolvedJavaMethod createField;

    GuestUniverseFactory() {
        var type = guest.lookupType(SubstrateType.class);
        createType = JVMCIReflectionUtil.getDeclaredMethod(type, "createInGuest", type, guest.elements.primitiveInt, DynamicHubUtils.guestType());
        createMethod = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "createInGuest",
                        int.class, byte[].class, int.class, String.class, int.class, SubstrateType.class, SubstrateType[].class, SubstrateType.class);
        createField = guest.lookupMethod(guest.lookupType(SubstrateField.class), "createInGuest", String.class, int.class, int.class, SubstrateType.class, SubstrateType.class);
    }

    protected GuestUniverseFactory(ResolvedJavaMethod createType, ResolvedJavaMethod createMethod, ResolvedJavaMethod createField) {
        this.createType = createType;
        this.createMethod = createMethod;
        this.createField = createField;
    }

    public final JavaConstant createType(AnalysisType type, JavaConstant hub) {
        return create(createType, typeInfo(type), JavaConstant.forInt(type.getJavaKind().ordinal()), hub);
    }

    public final JavaConstant createMethod(AnalysisMethod method, JavaConstant holder, JavaConstant parameters, JavaConstant result) {
        // Preserve the hash used in the snippet offset table. The line table is a primitive array.
        byte[] lines = EncodedLineNumberTable.encode(method.getLineNumberTable());
        return create(createMethod, methodInfo(method), JavaConstant.forInt(SubstrateMethod.computeFlags(method)), guest.getSnippetReflection().forObject(lines),
                        JavaConstant.forInt(method.getModifiers()), guest.asGuestString(method.getName()), JavaConstant.forInt(method.hashCode()), holder, parameters, result);
    }

    public final JavaConstant createField(AnalysisField field, JavaConstant type, JavaConstant holder) {
        return create(createField, fieldInfo(field), guest.asGuestString(field.getName()), JavaConstant.forInt(SubstrateField.runtimeModifiers(field)),
                        JavaConstant.forInt(field.hashCode()), type, holder);
    }

    private JavaConstant create(ResolvedJavaMethod factory, JavaConstant info, JavaConstant... args) {
        // A null guest reference is a real argument. Only a builder null means no extra parameter.
        if (info == null) {
            return guest.invokeStatic(factory, args);
        }
        JavaConstant[] extended = Arrays.copyOf(args, args.length + 1);
        extended[args.length] = info;
        return guest.invokeStatic(factory, extended);
    }

    protected JavaConstant typeInfo(AnalysisType type) {
        return null;
    }

    protected JavaConstant methodInfo(AnalysisMethod method) {
        return null;
    }

    protected JavaConstant fieldInfo(AnalysisField field) {
        return null;
    }
}
