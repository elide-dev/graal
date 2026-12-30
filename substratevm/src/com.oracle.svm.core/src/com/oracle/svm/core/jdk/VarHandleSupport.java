/*
 * Copyright (c) 2018, 2024, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.jdk;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.core.StaticFieldsSupport;
import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.core.graal.nodes.FieldOffsetNode;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;

/**
 * See VarHandleFeature in the hosted project for an overview. VarHandleSubstitutions in
 * guest staging refers to the field value transformers below by name.
 */
public abstract class VarHandleSupport {
    public static VarHandleSupport singleton() {
        return ImageSingletons.lookup(VarHandleSupport.class);
    }

    protected abstract ResolvedJavaField findVarHandleField(CoreProviders providers, JavaConstant varHandle, boolean guaranteeUnsafeAccessed);
}

abstract class VarHandleFieldOffsetComputer implements JVMCIFieldValueTransformerWithAvailability {

    private final JavaKind kind;

    VarHandleFieldOffsetComputer(JavaKind kind) {
        this.kind = kind;
    }

    @Override
    public boolean isAvailable() {
        return BuildPhaseProvider.isHostedUniverseBuilt();
    }

    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        ResolvedJavaField field = VarHandleSupport.singleton().findVarHandleField(GuestAccess.get().getProviders(), receiver, true);
        int offset = field.getOffset();
        if (offset <= 0) {
            throw VMError.shouldNotReachHere("Field is not marked as unsafe accessed: " + field);
        }

        switch (kind) {
            case Int:
                return JavaConstant.forInt(offset);
            case Long:
                return JavaConstant.forLong(offset);
            default:
                throw VMError.shouldNotReachHere("Invalid kind: " + kind);
        }
    }

    @Override
    public ValueNode intrinsify(CoreProviders providers, JavaConstant receiver) {
        if (receiver != null) {
            ResolvedJavaField field = VarHandleSupport.singleton().findVarHandleField(providers, receiver, false);
            return FieldOffsetNode.create(kind, field);
        }
        return null;
    }
}

class VarHandleFieldOffsetAsIntComputer extends VarHandleFieldOffsetComputer {
    VarHandleFieldOffsetAsIntComputer() {
        super(JavaKind.Int);
    }
}

class VarHandleFieldOffsetAsLongComputer extends VarHandleFieldOffsetComputer {
    VarHandleFieldOffsetAsLongComputer() {
        super(JavaKind.Long);
    }
}

class VarHandleStaticBaseComputer implements JVMCIFieldValueTransformerWithAvailability {

    @Override
    public boolean isAvailable() {
        return BuildPhaseProvider.isHostedUniverseBuilt();
    }

    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        ResolvedJavaField varHandleField = VarHandleSupport.singleton().findVarHandleField(GuestAccess.get().getProviders(), receiver, false);
        StaticFieldsSupport.StaticFieldValidator.checkFieldOffsetAllowed(varHandleField);
        return StaticFieldsSupport.getStaticFieldBaseTransformation(varHandleField);
    }

    @Override
    public ValueNode intrinsify(CoreProviders providers, JavaConstant receiver) {
        if (receiver.isNonNull()) {
            ResolvedJavaField field = VarHandleSupport.singleton().findVarHandleField(providers, receiver, false);
            StaticFieldsSupport.StaticFieldValidator.checkFieldOffsetAllowed(field);
            return StaticFieldsSupport.createStaticFieldBaseNode(field);
        }
        return null;
    }
}
