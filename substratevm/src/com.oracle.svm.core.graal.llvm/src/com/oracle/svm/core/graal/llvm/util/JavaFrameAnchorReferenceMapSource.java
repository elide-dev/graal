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
package com.oracle.svm.core.graal.llvm.util;

import jdk.graal.compiler.code.CompilationResult;

/**
 * Records, for a native call that fills the JavaFrameAnchor, which statepoint's reference map the
 * anchor's return address must use. The generator records it while emitting a method, and
 * {@link LLVMObjectFileReader} reads it back when it maps stack maps to call sites. It lives apart
 * from the generator so that the object file reader, which every LLVM-based backend shares, does
 * not depend on a particular LLVM binding.
 */
public final class JavaFrameAnchorReferenceMapSource extends CompilationResult.CodeAnnotation {
    private final int referenceMapPatchpointId;

    private JavaFrameAnchorReferenceMapSource(int anchorPatchpointId, int referenceMapPatchpointId) {
        super(anchorPatchpointId);
        this.referenceMapPatchpointId = referenceMapPatchpointId;
    }

    public static void record(CompilationResult compilationResult, int anchorPatchpointId, int referenceMapPatchpointId) {
        compilationResult.addAnnotation(new JavaFrameAnchorReferenceMapSource(anchorPatchpointId, referenceMapPatchpointId));
    }

    public static Integer lookup(CompilationResult compilationResult, int anchorPatchpointId) {
        for (CompilationResult.CodeAnnotation annotation : compilationResult.getCodeAnnotations()) {
            if (annotation instanceof JavaFrameAnchorReferenceMapSource referenceMapSource && referenceMapSource.getPosition() == anchorPatchpointId) {
                return referenceMapSource.referenceMapPatchpointId;
            }
        }
        return null;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj instanceof JavaFrameAnchorReferenceMapSource other) {
            return getPosition() == other.getPosition() && referenceMapPatchpointId == other.referenceMapPatchpointId;
        }
        return false;
    }
}
