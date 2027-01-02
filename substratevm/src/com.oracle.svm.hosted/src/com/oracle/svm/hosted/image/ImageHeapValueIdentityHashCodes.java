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
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;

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
 * <li>At the same time, the byte array that holds the string's characters gets
 * {@link IdentityHashCodeSupport#identityHashCodeFromValueHash} of
 * {@link IdentityHashCodeSupport#byteArrayValueHash} of its contents, again only if nobody has
 * hashed it yet. A byte array is written without a slot only if it is immutable, which places it in
 * a read-only partition (mapped read-only at run time, so its contents never change), and its
 * build-time identity hash code equals the value derived from the contents that are written.</li>
 * </ul>
 *
 * The decision depends only on that equality, so it is correct regardless of who hashed the object
 * at build time. The injection only determines how many objects qualify.
 *
 * Objects whose identity hash code cannot be derived from an immutable value keep their slot. In
 * particular, a hash derived from the address of an object is not possible: the builder hashes
 * every object it scans (snapshots are cached by hosted constant), so a random identity hash code is
 * installed before the address is known, and any build-time code that later hashes the object
 * observes that random value.
 */
public final class ImageHeapValueIdentityHashCodes {

    /**
     * Optional hosted metadata keys. Return zero for unsupported objects. The key must depend only
     * on immutable metadata and must not hash the object itself. Unlike a value-derived string hash,
     * a metadata hash is stored in the normal slot and need not be reproducible by the runtime.
     */
    public interface MetadataKeys {
        int keyFor(Object object, JavaConstant constant);
    }

    private ImageHeapValueIdentityHashCodes() {
    }

    public static boolean isEnabled() {
        if (!SubstrateOptions.ElideImageHeapIdentityHashSlots.getValue() || ImageLayerBuildingSupport.buildingImageLayer()) {
            return false;
        }
        /* WebImageJSHeap (Web Image JS and WasmGC backends) has no object header. */
        ObjectHeader objectHeader = Heap.getHeap().getObjectHeader();
        return objectHeader != null && objectHeader.supportsIdentityHashFromValue();
    }

    /**
     * Called before the builder looks up (and thereby hashes) a hosted constant for the first time.
     * If the constant is a string that has no identity hash code yet, its identity hash code becomes
     * the value-derived one. Hosted metadata may also receive a stable hash before the first
     * lookup, but retains its identity hash slot. Never overwrite an already observed hash.
     */
    public static void beforeFirstLookup(JavaConstant constant, MetadataKeys metadataKeys) {
        if (constant instanceof ImageHeapConstant || constant.getJavaKind() != JavaKind.Object || constant.isNull()) {
            return;
        }
        JavaConstant uncompressed = CompressibleConstant.uncompress(constant);
        GuestAccess access = GuestAccess.get();
        Object object = access.getSnippetReflection().asObject(Object.class, uncompressed);
        if (object instanceof String string) {
            ConstantReflectionProvider constantReflection = access.getProviders().getConstantReflection();
            int valueHash = string.hashCode();
            if (valueHash != 0) {
                constantReflection.makeIdentityHashCode(uncompressed, IdentityHashCodeSupport.identityHashCodeFromValueHash(valueHash));
            }
            JavaConstant value = constantReflection.readFieldValue(stringValueField(access), uncompressed);
            if (value != null && value.getJavaKind() == JavaKind.Object && !value.isNull() &&
                            access.getSnippetReflection().asObject(Object.class, value) instanceof byte[] array) {
                constantReflection.makeIdentityHashCode(value, byteArrayIdentityHashCode(array));
            }
        } else if (metadataKeys != null && object != null) {
            int key = metadataKeys.keyFor(object, uncompressed);
            if (key != 0) {
                access.getProviders().getConstantReflection().makeIdentityHashCode(uncompressed, IdentityHashCodeSupport.identityHashCodeFromValueHash(key));
            }
        }
    }

    private static volatile ResolvedJavaField stringValueField;

    private static ResolvedJavaField stringValueField(GuestAccess access) {
        ResolvedJavaField field = stringValueField;
        if (field == null) {
            for (ResolvedJavaField f : access.lookupType(String.class).getInstanceFields(false)) {
                if (f.getName().equals("value")) {
                    field = f;
                }
            }
            if (field == null) {
                throw VMError.shouldNotReachHere("java.lang.String.value not found");
            }
            stringValueField = field;
        }
        return field;
    }

    /** The value-derived identity hash code of a byte array with the given contents. */
    public static int byteArrayIdentityHashCode(byte[] array) {
        return IdentityHashCodeSupport.identityHashCodeFromValueHash(IdentityHashCodeSupport.byteArrayValueHash(array));
    }

    /**
     * Returns true if an immutable byte array (which is placed in a read-only partition) with the
     * given contents and build-time identity hash code can be written without an identity hash code
     * slot.
     */
    public static boolean canDeriveFromValue(byte[] immutableContents, int buildTimeIdentityHashCode) {
        return buildTimeIdentityHashCode == byteArrayIdentityHashCode(immutableContents);
    }

    /**
     * Returns true if a string with the given precomputed hash code and build-time identity hash
     * code can be written without an identity hash code slot.
     */
    public static boolean canDeriveFromValue(int stringHash, int buildTimeIdentityHashCode) {
        return stringHash != 0 && buildTimeIdentityHashCode == IdentityHashCodeSupport.identityHashCodeFromValueHash(stringHash);
    }
}
