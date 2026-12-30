/*
 * Copyright (c) 2014, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.stack;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.word.Pointer;

import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalInt;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/** Thread-local anchor chain and the runtime verification of transitions between Java and native code. */
public final class JavaFrameAnchorSupport {
    private JavaFrameAnchorSupport() {
    }

    public static final FastThreadLocalWord<JavaFrameAnchor> lastAnchorTL = FastThreadLocalFactory.createWord("JavaFrameAnchors.lastAnchor").setMaxOffset(FastThreadLocal.BYTE_OFFSET);
    private static final FastThreadLocalInt verificationInProgressTL = FastThreadLocalFactory.createInt("JavaFrameAnchors.verificationInProgress");

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void verifyFrameAnchorStub(boolean newAnchor) {
        if (verificationInProgressTL.get() != 0 || GuestStagingDependencyBridge.singleton().isFatalErrorHandlingThread()) {
            return;
        }

        verificationInProgressTL.set(verificationInProgressTL.get() + 1);
        try {
            JavaFrameAnchor cur = lastAnchorTL.get();
            verifyFrameAnchor(cur, newAnchor);

            JavaFrameAnchor prev = cur.getPreviousAnchor();
            if (prev.isNonNull()) {
                verifyFrameAnchor(prev, false);
            }
        } finally {
            verificationInProgressTL.set(verificationInProgressTL.get() - 1);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void verifyFrameAnchor(JavaFrameAnchor cur, boolean newAnchor) {
        VMError.guarantee(GuestStagingDependencyBridge.singleton().isThreadInJava(), "Invalid thread status.");
        if (((Pointer) cur).belowThan(KnownIntrinsics.readStackPointer())) {
            throw verificationFailed(cur, "The frame anchor struct is outside of the used stack.");
        }
        if (cur.getMagicBefore() != JavaFrameAnchor.MAGIC) {
            throw verificationFailed(cur, "Magic number at the start of the frame anchor is corrupt.");
        }
        if (cur.getMagicAfter() != JavaFrameAnchor.MAGIC) {
            throw verificationFailed(cur, "Magic number at the end of the frame anchor is corrupt.");
        }
        if (newAnchor != cur.getLastJavaIP().isNull()) {
            throw verificationFailed(cur, "Invalid IP");
        }
        if (newAnchor != cur.getLastJavaSP().isNull()) {
            throw verificationFailed(cur, "Invalid SP");
        }
    }

    @Uninterruptible(reason = "No need to be uninterruptible because we are terminating with a fatal error.", mayBeInlined = true, calleeMustBe = false)
    private static RuntimeException verificationFailed(JavaFrameAnchor cur, String msg) {
        Log log = Log.log();
        log.string("Frame anchor verification failed: ").string(msg).newline();
        log.string("Anchor ").zhex(cur).string(" MagicBefore ").zhex(cur.getMagicBefore()).string(" LastJavaSP ").zhex(cur.getLastJavaSP()).string(" LastJavaIP ").zhex(cur.getLastJavaIP())
                        .string(" Previous ").zhex(cur.getPreviousAnchor()).string(" MagicAfter ").zhex(cur.getMagicAfter()).newline();

        throw VMError.shouldNotReachHere(msg);
    }
}
