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
package com.oracle.svm.core.stack;

import static com.oracle.svm.guest.staging.core.stack.JavaFrameAnchorSupport.lastAnchorTL;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.SubstrateDiagnostics;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.core.stack.JavaFrameAnchor;
import com.oracle.svm.guest.staging.core.stack.JavaFrameAnchorSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.thread.VMOperation;
import com.oracle.svm.core.thread.VMThreads.StatusSupport;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;

/**
 * Maintains the linked list of {@link JavaFrameAnchor} for stack walking. Note that a thread may
 * only push/pop/modify a frame anchor while its thread status is
 * {@link StatusSupport#STATUS_IN_JAVA}. This is necessary to guarantee that we can walk the stack
 * of other threads consistently while in a VM operation.
 */
public class JavaFrameAnchors {
    static final SnippetRuntime.SubstrateForeignCallDescriptor VERIFY_FRAME_ANCHOR_STUB = SnippetRuntime.findForeignCall(JavaFrameAnchorSupport.class, "verifyFrameAnchorStub", NO_SIDE_EFFECT);

    @Fold
    static FastThreadLocalWord<JavaFrameAnchor> lastAnchor() {
        return lastAnchorTL;
    }

    @Fold
    static boolean verifyFrameAnchors() {
        return SubstrateOptions.VerifyFrameAnchors.getValue();
    }

    @Fold
    static ForeignCallDescriptor verifyFrameAnchorDescriptor() {
        return VERIFY_FRAME_ANCHOR_STUB;
    }

    public static void pushFrameAnchor(JavaFrameAnchor newAnchor) {
        if (verifyFrameAnchors()) {
            newAnchor.setMagicBefore(JavaFrameAnchor.MAGIC);
            newAnchor.setMagicAfter(JavaFrameAnchor.MAGIC);
        }

        /*
         * Set IP and SP to null during initialization, these values will later be overwritten by
         * proper ones (see usages of KnownOffsets.getJavaFrameAnchorLastSPOffset() in the backend).
         * The intention is to not see stale values when debugging or in signal handlers.
         */
        newAnchor.setLastJavaIP(Word.nullPointer());
        newAnchor.setLastJavaSP(Word.nullPointer());

        JavaFrameAnchor prev = lastAnchor().get();
        newAnchor.setPreviousAnchor(prev);
        lastAnchor().set(newAnchor);

        verifyFrameAnchor(true);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void popFrameAnchor() {
        verifyFrameAnchor(false);

        JavaFrameAnchor cur = lastAnchor().get();
        JavaFrameAnchor prev = cur.getPreviousAnchor();
        lastAnchor().set(prev);
    }

    /** Returns the last Java frame anchor for the current thread, or null if there is none. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static JavaFrameAnchor getFrameAnchor() {
        return lastAnchorTL.get();
    }

    /**
     * Returns the last Java frame anchor for the given thread, or null if there is none. Note that
     * even at a safepoint, there is no guarantee that all stopped {@link IsolateThread}s have a
     * Java frame anchor (e.g., threads that are currently attaching don't necessarily have a frame
     * anchor).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static JavaFrameAnchor getFrameAnchor(IsolateThread thread) {
        assert thread == CurrentIsolate.getCurrentThread() || VMOperation.isInProgressAtSafepoint() || SubstrateDiagnostics.canUnsafelyWalkOtherThreadStacks();
        return lastAnchorTL.get(thread);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void verifyFrameAnchor(boolean newAnchor) {
        if (verifyFrameAnchors()) {
            call(verifyFrameAnchorDescriptor(), newAnchor);
        }
    }

    /**
     * Verifies that the top {@link JavaFrameAnchor} is in a part of the stack that is safe to
     * access. This method should be called whenever code manipulates the Java stack significantly.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void verifyTopFrameAnchor(Pointer safeStackBegin) {
        Pointer anchor = (Pointer) JavaFrameAnchors.getFrameAnchor();
        if (anchor.isNonNull()) {
            VMError.guarantee(anchor.aboveOrEqual(safeStackBegin), "The frame anchor struct is outside of the stack that is safe to use.");
        }
    }

    @Node.NodeIntrinsic(value = ForeignCallNode.class)
    private static native void call(@Node.ConstantNodeParameter ForeignCallDescriptor descriptor, boolean newAnchor);
}

@AutomaticallyRegisteredFeature
class JavaFrameAnchorsFeature implements InternalFeature {
    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(JavaFrameAnchors.VERIFY_FRAME_ANCHOR_STUB);
    }
}
