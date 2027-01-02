/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.truffle;

import java.util.Arrays;
import java.util.Comparator;

import com.oracle.svm.hosted.image.ImageHeapValueIdentityHashCodes;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.truffle.api.dsl.InlineSupport.InlinableField;
import com.oracle.truffle.api.dsl.InlineSupport.StateField;
import com.oracle.truffle.api.nodes.NodeClass;
import com.oracle.truffle.api.nodes.UnadoptableNode;
import com.oracle.truffle.api.profiles.InlinedProfile;

import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Keys for immutable descriptors, independent of hosted field offsets and heap traversal order. */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
final class TruffleMetadataKeys implements ImageHeapValueIdentityHashCodes.MetadataKeys {
    private static final String NODE_FIELD_NAME = "com.oracle.truffle.api.nodes.NodeClassImpl$NodeFieldData";
    private static final Class<?> NODE_FIELD = TruffleBaseFeature.lookupClass(NODE_FIELD_NAME);
    private static final Class<?> NODE_FIELDS = TruffleBaseFeature.lookupClass("[L" + NODE_FIELD_NAME + ";");

    /*
     * Read the descriptors through JVMCI. Reflectively opening the profiles package changes the
     * module graph copied into the image. Include inherited bindings, e.g. value profile state.
     */
    private final ClassValue<ResolvedJavaField[]> bindings = new ClassValue<>() {
        @Override
        protected ResolvedJavaField[] computeValue(Class<?> type) {
            GuestAccess access = GuestAccess.get();
            ResolvedJavaType updater = access.lookupType(InlinableField.class);
            return Arrays.stream(access.lookupType(type).getInstanceFields(true))
                            .filter(f -> f.isFinal() && f.getType() instanceof ResolvedJavaType t && updater.isAssignableFrom(t))
                            .sorted(Comparator.comparing(ResolvedJavaField::getName))
                            .toArray(ResolvedJavaField[]::new);
        }
    };

    @Override
    public int keyFor(Object object, JavaConstant constant) {
        Class<?> type = object.getClass();
        if (type == NODE_FIELD) {
            return nodeFieldKey(constant);
        } else if (object instanceof NodeClass metadata) {
            return metadata.getType().getName().hashCode();
        } else if (object instanceof InlinableField field) {
            return inlineKey(field, constant);
        } else if (object instanceof InlinedProfile || (object instanceof UnadoptableNode && type.getName().endsWith("$Inlined"))) {
            ResolvedJavaField[] fields = bindings.get(type);
            if (fields.length == 0) {
                return 0;
            }
            GuestAccess access = GuestAccess.get();
            ConstantReflectionProvider reflection = access.getProviders().getConstantReflection();
            int key = type.getName().hashCode();
            for (ResolvedJavaField field : fields) {
                JavaConstant value = reflection.readFieldValue(field, constant);
                if (value == null) {
                    return 0;
                }
                key = 31 * key + (value.isNull() ? 0 : inlineKey(access.getSnippetReflection().asObject(InlinableField.class, value), value));
            }
            return key;
        } else if (type == NODE_FIELDS) {
            int key = NODE_FIELD_NAME.hashCode();
            for (Object field : (Object[]) object) {
                if (field == null) {
                    return 0;
                }
                key = 31 * key + nodeFieldKey(GuestAccess.get().getSnippetReflection().forObject(field));
            }
            return key;
        }
        return 0;
    }

    private static int nodeFieldKey(JavaConstant field) {
        return memberKey(field, GuestAccess.get().lookupType(NODE_FIELD));
    }

    private static int memberKey(JavaConstant field, ResolvedJavaType holder) {
        GuestAccess access = GuestAccess.get();
        ResolvedJavaType owner = access.getProviders().getConstantReflection().asJavaType(JVMCIReflectionUtil.readInstanceField(field, holder, "declaringClass"));
        String name = access.asHostString(JVMCIReflectionUtil.readInstanceField(field, holder, "name"));
        return 31 * owner.getName().hashCode() + name.hashCode();
    }

    private static int inlineKey(InlinableField field, JavaConstant constant) {
        GuestAccess access = GuestAccess.get();
        int key = 31 * field.getClass().getName().hashCode() + memberKey(constant, access.lookupType(InlinableField.class).getSuperclass());
        if (field instanceof StateField) {
            ResolvedJavaType state = access.lookupType(StateField.class);
            key = 31 * key + JVMCIReflectionUtil.readInstanceField(constant, state, "bitOffset").asInt();
            key = 31 * key + JVMCIReflectionUtil.readInstanceField(constant, state, "bitLength").asInt();
        }
        return key;
    }
}
