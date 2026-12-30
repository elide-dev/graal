/*
 * Copyright (c) 2015, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.identityhashcode;

import java.util.SplittableRandom;

import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;

import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.identityhashcode.IdentityHashCodeRuntime;
import com.oracle.svm.shared.Uninterruptible;

import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.IdentityHashCodeSnippets;

public final class IdentityHashCodeSupport {
    public static final LocationIdentity IDENTITY_HASHCODE_LOCATION = NamedLocationIdentity.mutable("identityHashCode");

    /**
     * Location representing the {@linkplain Heap#getIdentityHashSalt salt values used for the
     * identity hash code of objects}. These values change between collections, so this location
     * must be killed at safepoint checks and allocation slow-paths.
     */
    public static final LocationIdentity IDENTITY_HASHCODE_SALT_LOCATION = NamedLocationIdentity.mutable("identityHashCodeSalt");

    /**
     * Initialization can require synchronization which is not allowed during safepoints, so this
     * method can be called before using identity hash codes during a safepoint operation.
     */
    public static void ensureInitialized() {
        new SplittableRandom().nextInt();
    }

    public static IdentityHashCodeSnippets.Templates createSnippetTemplates(OptionValues options, Providers providers) {
        return SubstrateIdentityHashCodeSnippets.createTemplates(options, providers);
    }

    @Uninterruptible(reason = "Prevent a GC interfering with the object's identity hash state.")
    public static int computeHashCodeFromAddress(Object obj) {
        return IdentityHashCodeRuntime.computeHashCodeFromAddress(obj);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int identityHashCodeFromValueHash(int valueHash) {
        return IdentityHashCodeRuntime.identityHashCodeFromValueHash(valueHash);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int byteArrayValueHash(byte[] array) {
        return IdentityHashCodeRuntime.byteArrayValueHash(array);
    }

    public static boolean hasIdentityHashCodeFromValue(Object obj) {
        return IdentityHashCodeRuntime.hasIdentityHashCodeFromValue(obj);
    }

    public static int generateRandomHashCode() {
        return IdentityHashCodeRuntime.generateRandomHashCode();
    }

    /** This method may only be called after the hub pointer was already written. */
    public static void writeIdentityHashCodeToImageHeap(Pointer hashCodePtr, int value) {
        IdentityHashCodeRuntime.writeIdentityHashCodeToImageHeap(hashCodePtr, value);
    }
}
