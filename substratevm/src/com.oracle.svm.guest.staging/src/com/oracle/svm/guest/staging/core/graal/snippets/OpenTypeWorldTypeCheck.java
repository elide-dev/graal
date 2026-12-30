/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.graal.snippets;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.word.SignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.espresso.classfile.JavaKind;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.util.DuplicatedInNativeCode;

/**
 * Interface scan shared by the inline and outlined paths of {@code OpenTypeWorldSnippets}.
 * The compiler supplies the immutable location identity for slot reads in {@code TypeCheckFeature}.
 */
public final class OpenTypeWorldTypeCheck {
    private OpenTypeWorldTypeCheck() {
    }

    @GuestFold
    private static int slotBaseOffset() {
        return ObjectLayout.singleton().getArrayBaseOffset(JavaKind.Int);
    }

    private static native int readTypeCheckSlot(int[] slots, SignedWord offset);

    @DuplicatedInNativeCode
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean iterativeInterfaceTypeCheck(int interfaceID, DynamicHub checkedHub) {
        int numClassTypes = checkedHub.getNumClassTypes();
        int numInterfaceTypes = checkedHub.getNumIterableInterfaceTypes();
        int[] checkedTypeIds = checkedHub.getOpenTypeWorldTypeCheckSlots();
        // The class display is followed by (interface ID, itable offset) pairs.
        for (int i = 0; i < numInterfaceTypes * 2; i += 2) {
            int offset = slotBaseOffset() + (numClassTypes + i) * Integer.BYTES;
            int checkedInterfaceId = readTypeCheckSlot(checkedTypeIds, Word.signed(offset));
            if (checkedInterfaceId == interfaceID) {
                return true;
            }
        }
        return false;
    }

    @Uninterruptible(reason = "The outlined interface check must not safepoint.")
    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    private static boolean outlinedIterativeInterfaceTypeCheck(int interfaceID, DynamicHub checkedHub) {
        return iterativeInterfaceTypeCheck(interfaceID, checkedHub);
    }
}
