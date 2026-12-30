/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.guest.staging.core.c.NonmovableObjectArray;
import com.oracle.svm.core.code.InstantReferenceAdjuster;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.api.replacements.SnippetReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;

public class HostedInstantReferenceAdjuster extends InstantReferenceAdjuster {
    private final SnippetReflectionProvider snippetReflection;

    public HostedInstantReferenceAdjuster(SnippetReflectionProvider snippetReflection) {
        this.snippetReflection = snippetReflection;
    }

    @Override
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Platforms(Platform.HOSTED_ONLY.class)
    protected Object getObject(JavaConstant constant) {
        /* Isolated code info retains constants for verification and later guest installation. */
        return GuestAccess.get().isFullyIsolated() ? constant : snippetReflection.asObject(Object.class, constant);
    }

    /**
     * Unbacked image heap constants have no hosted object (asObject would return null): store a
     * {@link UnbackedObjectConstants.Placeholder} instead, which the image heap replaces with the
     * constant.
     */
    @Override
    @SuppressWarnings("unchecked")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    @Platforms(Platform.HOSTED_ONLY.class)
    public <T> void setConstantTargetInArray(NonmovableObjectArray<T> array, int index, JavaConstant constant) {
        UnbackedObjectConstants.Placeholder placeholder = GuestAccess.get().isFullyIsolated() ? null : UnbackedObjectConstants.placeholderFor(constant);
        if (placeholder != null) {
            NonmovableArrays.setObject(array, index, (T) placeholder);
        } else {
            super.setConstantTargetInArray(array, index, constant);
        }
    }
}
