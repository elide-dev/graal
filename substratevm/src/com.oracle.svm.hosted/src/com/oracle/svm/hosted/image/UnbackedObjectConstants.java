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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.JavaConstant;

/**
 * Object constants of code metadata (e.g., the frame info object constants of the image code) are
 * installed into hosted {@code Object[]} arrays, which the image heap then contains. An
 * {@link ImageHeapConstant} that is not backed by a hosted object (e.g., created by simulated class
 * initialization) has no hosted object to store there, so it used to be stored as {@code null}. It
 * is now stored as a {@link Placeholder}, which the image heap replaces with the constant.
 * <p>
 * Graphs encoded for runtime compilation likewise wrap a {@link Placeholder} into the object
 * constant of such an {@link ImageHeapConstant} (see {@code SubstrateGraalUtils#hostedToRuntime}).
 * They use {@linkplain #canonicalPlaceholderFor canonical placeholders}.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class UnbackedObjectConstants {

    private final Map<ImageHeapConstant, Placeholder> canonicalPlaceholders = new ConcurrentHashMap<>();

    private final Map<JavaConstant, ImageHeapConstant> guestPlaceholders = new ConcurrentHashMap<>();

    UnbackedObjectConstants() {
    }

    /** Stands for an unbacked constant in a hosted object; never reaches the image heap. */
    public record Placeholder(ImageHeapConstant constant) {
    }

    /** Returns the object to store in a hosted array for {@code constant}, or {@code null}. */
    public static Placeholder placeholderFor(JavaConstant constant) {
        if (constant instanceof ImageHeapConstant heapConstant && !heapConstant.isBackedByHostedObject()) {
            return new Placeholder((ImageHeapConstant) CompressibleConstant.uncompress(heapConstant));
        }
        return null;
    }

    /**
     * Returns the placeholder for a constant that has no object in the builder VM. This includes
     * guest-backed constants in an isolated build. Reuse the token across graph encodings so
     * constants that refer to the same object compare equal.
     */
    public static Placeholder canonicalPlaceholderFor(ImageHeapConstant constant) {
        VMError.guarantee(!constant.isBackedByHostedObject() || GuestAccess.get().isFullyIsolated(), "Constant is backed by a builder object: %s", constant);
        ImageHeapConstant uncompressed = (ImageHeapConstant) CompressibleConstant.uncompress(constant);
        return ImageSingletons.lookup(UnbackedObjectConstants.class).canonicalPlaceholders.computeIfAbsent(uncompressed, Placeholder::new);
    }

    /**
     * A guest Object[] cannot hold a builder-side Placeholder. Use a fresh guest Object as a token
     * until the heap scanner replaces it with the original unbacked constant.
     */
    public static JavaConstant guestPlaceholderFor(ImageHeapConstant constant) {
        VMError.guarantee(!constant.isBackedByHostedObject(), "Constant is backed by a hosted object: %s", constant);
        JavaConstant token = JVMCIReflectionUtil.newInstance(GuestAccess.get().elements.java_lang_Object);
        ImageSingletons.lookup(UnbackedObjectConstants.class).guestPlaceholders.put(token, (ImageHeapConstant) CompressibleConstant.uncompress(constant));
        return token;
    }

    ImageHeapConstant replaceGuest(JavaConstant constant) {
        return guestPlaceholders.isEmpty() ? null : guestPlaceholders.get(CompressibleConstant.uncompress(constant));
    }

    static ImageHeapConstant replace(Object object) {
        return (object instanceof Placeholder placeholder) ? placeholder.constant() : null;
    }
}

@AutomaticallyRegisteredFeature
final class UnbackedObjectConstantsFeature implements InternalFeature {
    @Override
    public void duringSetup(DuringSetupAccess a) {
        var support = new UnbackedObjectConstants();
        ImageSingletons.add(UnbackedObjectConstants.class, support);
        DuringSetupAccessImpl access = (DuringSetupAccessImpl) a;
        if (GuestAccess.get().isFullyIsolated()) {
            access.registerJVMCIObjectToConstantReplacer(support::replaceGuest);
            return;
        }
        var hostedValuesProvider = access.getUniverse().getHostedValuesProvider();
        access.registerJVMCIObjectToConstantReplacer(constant -> UnbackedObjectConstants.replace(hostedValuesProvider.asObject(Object.class, constant)));
    }
}
