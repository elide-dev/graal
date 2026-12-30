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

import org.graalvm.nativeimage.IsolateThread;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Inject;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.SharedIntrinsics;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.SubstrateUtil;

/** Access to the virtual thread mounted on a carrier, shared by thread management and snippets. */
public final class CarrierThreadAccess {
    private CarrierThreadAccess() {
    }

    /** The platform {@link java.lang.Thread} for the {@link IsolateThread}. */
    public static final FastThreadLocalObject<Thread> currentThread = FastThreadLocalFactory.createObject(Thread.class, "PlatformThreads.currentThread").setMaxOffset(FastThreadLocal.BYTE_OFFSET);

    /* VMThreadFeature supplies the same key used when attaching a platform thread. */
    private static native FastThreadLocalObject<Thread> snippetCarrierThreadKey();

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Thread getCarrierThreadOrNull() {
        return (SharedIntrinsics.inIntrinsic() ? snippetCarrierThreadKey() : currentThread).get();
    }

    public static Thread getCurrentCarrierThread() {
        Thread thread = getCarrierThreadOrNull();
        assert thread != null : "Thread has not been set yet";
        return thread;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Thread getCurrentThreadOrNull() {
        Thread carrier = getCarrierThreadOrNull();
        if (carrier == null) {
            return null;
        }

        Thread mounted = getMountedVirtualThread(carrier);
        return mounted != null ? mounted : carrier;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Thread getCurrentThread() {
        Thread thread = getCurrentThreadOrNull();
        if (SharedIntrinsics.inIntrinsic()) {
            SharedIntrinsics.dynamicAssert(thread != null, "Thread has not been set yet");
        } else {
            assert thread != null : "Thread has not been set yet";
        }
        return thread;
    }

    public static boolean hasMountedVirtualThread(Thread carrier) {
        /* The carrier may not have been assigned yet during thread startup. */
        return carrier != null && getMountedVirtualThread(carrier) != null;
    }

    @AlwaysInline("Read the mounted thread without introducing a call in Thread.currentThread().")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Thread getMountedVirtualThread(Thread carrier) {
        return SubstrateUtil.cast(carrier, Target_java_lang_Thread.class).vthread;
    }

    @Uninterruptible(reason = "The mounted virtual thread and its cached ID must be updated together.", callerMustBe = true)
    public static void setMountedVirtualThread(Thread carrier, Thread mounted) {
        SubstrateUtil.cast(carrier, Target_java_lang_Thread.class).vthread = mounted;
    }
}

@TargetClass(Thread.class)
final class Target_java_lang_Thread {
    @Alias long tid;
    @Alias volatile boolean interrupted;
    @Alias Target_jdk_internal_vm_Continuation cont;

    /** On HotSpot, a field in C++ class {@code JavaThread}. Loads and stores are unordered. */
    @Inject //
    @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) //
    Thread vthread = null;
}
