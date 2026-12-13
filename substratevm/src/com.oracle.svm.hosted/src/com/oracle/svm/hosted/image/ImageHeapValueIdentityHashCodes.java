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
package com.oracle.svm.hosted.image;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

/**
 * Image heap objects whose identity hash code is derived from their immutable value, so that they
 * need no identity hash code slot (see {@link SubstrateOptions#ElideImageHeapIdentityHashSlots}).
 *
 * The identity hash code of an image heap object must be the same at run time as during the image
 * build: hash-based collections that are built during the image build and stored in the image heap
 * place their entries by the build-time identity hash code, and so does any other code that captures
 * an identity hash code at build time. Which objects were hashed during the image build is not
 * knowable (the builder itself hashes every object), so instead this support makes the build-time
 * identity hash code equal to a value that the run time can recompute without a slot:
 *
 * <ul>
 * <li>Before the builder first looks up a hosted {@link String}, it asks the hosted VM to install
 * {@link IdentityHashCodeSupport#identityHashCodeFromValueHash} of the string's hash code as the
 * identity hash code of the hosted object. This succeeds only if nobody has hashed the object yet;
 * otherwise, the hosted VM keeps its existing identity hash code.</li>
 * <li>When the string is added to the image heap, it is written without a slot only if its
 * build-time identity hash code (which is what any build-time code observed) <em>equals</em> the
 * derived value, and its hash code is precomputed and non-zero, so the {@code hash} field never
 * changes at run time. All other objects keep their slot.</li>
 * </ul>
 *
 * The decision depends only on that equality, so it is correct regardless of who hashed the object
 * at build time. The injection only determines how many strings qualify.
 */
public final class ImageHeapValueIdentityHashCodes {

    private ImageHeapValueIdentityHashCodes() {
    }

    public static boolean isEnabled() {
        return SubstrateOptions.ElideImageHeapIdentityHashSlots.getValue() &&
                        Heap.getHeap().getObjectHeader().supportsIdentityHashFromValue() &&
                        !ImageLayerBuildingSupport.buildingImageLayer();
    }

    /**
     * Called before the builder looks up (and thereby hashes) a hosted constant for the first time.
     * If the constant is a string that has no identity hash code yet, its identity hash code becomes
     * the value-derived one.
     */
    public static void beforeFirstLookup(JavaConstant constant) {
        if (constant instanceof ImageHeapConstant || constant.getJavaKind() != JavaKind.Object || constant.isNull()) {
            return;
        }
        JavaConstant uncompressed = CompressibleConstant.uncompress(constant);
        GuestAccess access = GuestAccess.get();
        if (access.getSnippetReflection().asObject(Object.class, uncompressed) instanceof String string) {
            int valueHash = string.hashCode();
            if (valueHash != 0) {
                access.getProviders().getConstantReflection().makeIdentityHashCode(uncompressed, IdentityHashCodeSupport.identityHashCodeFromValueHash(valueHash));
            }
        }
    }

    /**
     * Returns true if a string with the given precomputed hash code and build-time identity hash
     * code can be written without an identity hash code slot.
     */
    public static boolean canDeriveFromValue(int stringHash, int buildTimeIdentityHashCode) {
        return stringHash != 0 && buildTimeIdentityHashCode == IdentityHashCodeSupport.identityHashCodeFromValueHash(stringHash);
    }
}
