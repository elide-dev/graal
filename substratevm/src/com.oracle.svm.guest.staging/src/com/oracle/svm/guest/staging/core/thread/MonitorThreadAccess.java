/*
 * Copyright (c) 2017, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.thread;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalLong;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.SharedIntrinsics;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.SubstrateUtil;

/**
 * Thread state used by monitors and the thread scheduler. These operations come from
 * {@code JavaThreads}, whose other dependencies are still builder-side. Monitor ownership must
 * follow the mounted virtual thread across carrier switches.
 */
public final class MonitorThreadAccess {
    private MonitorThreadAccess() {
    }

    /**
     * The ID of the mounted virtual thread or the platform thread itself. Thread attachment,
     * detachment and mounting update this key. Only the owning thread may read the cached ID.
     */
    public static final FastThreadLocalLong currentVThreadId = FastThreadLocalFactory.createLong("JavaThreads.currentVThreadId").setMaxOffset(FastThreadLocal.BYTE_OFFSET);

    /* VMThreadFeature supplies the builder's key and assertion setting during snippet parsing. */
    private static native FastThreadLocalLong snippetThreadIdKey();

    private static native boolean snippetAssertionsEnabled();

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static long getCurrentThreadId() {
        boolean inSnippet = SharedIntrinsics.inIntrinsic();
        long id = (inSnippet ? snippetThreadIdKey() : currentVThreadId).get();
        if (inSnippet) {
            /* Avoid reading the carrier and mounted thread when snippet assertions are off. */
            if (snippetAssertionsEnabled()) {
                SharedIntrinsics.dynamicAssert(id != 0 && id == getThreadId(CarrierThreadAccess.getCurrentThread()), "ids must match");
            }
        } else {
            assert id != 0 && id == getThreadId(CarrierThreadAccess.getCurrentThread());
        }
        return id;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static long getThreadId(Thread thread) {
        if (SubstrateUtil.HOSTED) {
            return thread.threadId();
        }
        return SubstrateUtil.cast(thread, Target_java_lang_Thread.class).tid;
    }

    /** Read the flag directly because user subclasses can override Thread.isInterrupted(). */
    public static boolean readInterruptedFlag(Thread thread) {
        return SubstrateUtil.cast(thread, Target_java_lang_Thread.class).interrupted;
    }

    /** Excludes bound virtual threads, which behave like platform threads for monitors. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isVirtual(Thread thread) {
        return Target_java_lang_VirtualThread.class.isInstance(thread);
    }

    @NeverInline("Prevent a reference to the current carrier thread from leaking into the caller frame.")
    public static boolean isCurrentThreadVirtualAndPinned() {
        Thread carrier = CarrierThreadAccess.getCurrentCarrierThread();
        return CarrierThreadAccess.hasMountedVirtualThread(carrier) && Target_jdk_internal_vm_Continuation.isPinned(SubstrateUtil.cast(carrier, Target_java_lang_Thread.class).cont.scope);
    }
}

@TargetClass(className = "java.lang.VirtualThread")
final class Target_java_lang_VirtualThread {
}

@TargetClass(className = "jdk.internal.vm.Continuation")
final class Target_jdk_internal_vm_Continuation {
    @Alias Target_jdk_internal_vm_ContinuationScope scope;

    @Alias
    static native boolean isPinned(Target_jdk_internal_vm_ContinuationScope scope);
}

@TargetClass(className = "jdk.internal.vm.ContinuationScope")
final class Target_jdk_internal_vm_ContinuationScope {
}
