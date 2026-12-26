/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2026, 2026, Elide Technologies, Inc. All rights reserved.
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
package com.oracle.svm.core.code;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CLibrary;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Standalone images can exit with live runtime code. LeakSanitizer cannot see its owners in the
 * mapped image heap. Register just the two table pointer slots, which stay fixed even when the
 * tables grow. Explicit isolate teardown unregisters each slot before freeing its table.
 */
@CLibrary(value = "libchelper", requireStatic = true)
final class RuntimeCodeTableRoots {
    private RuntimeCodeTableRoots() {
    }

    @Uninterruptible(reason = "Called when creating or tearing down a runtime code table.")
    static void update(Object owner, long offset, boolean register) {
        if (Platform.includedIn(Platform.LINUX.class)) {
            assert Heap.getHeap().isInImageHeap(owner);
            updateRoot(Word.objectToUntrackedPointer(owner).add(Word.unsigned(offset)), register);
        }
    }

    @Platforms(Platform.LINUX.class)
    @CFunction(value = "svm_update_code_table_root", transition = CFunction.Transition.NO_TRANSITION)
    private static native void updateRoot(Pointer slot, boolean register);
}
