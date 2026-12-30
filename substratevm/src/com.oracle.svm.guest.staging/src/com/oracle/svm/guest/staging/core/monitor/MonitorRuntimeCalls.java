/*
 * Copyright (c) 2016, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.monitor;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.imagelayer.LayeredGuestFoldResolver;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.util.VMError;

/**
 * Runtime support for {@link JavaMonitor} and the foreign calls emitted by {@code MonitorSnippets}.
 * The slow paths handle exceptions at the foreign call boundary and preserve the yellow zone
 * around monitor operations.
 */
public final class MonitorRuntimeCalls {
    private MonitorRuntimeCalls() {
    }

    /* MonitorFeature supplies the compiler's branch probabilities for both snippets and runtime code. */
    static native boolean frequent(boolean condition);

    static native boolean notFrequent(boolean condition);

    static native boolean notLikely(boolean condition);

    static native boolean slowPath(boolean condition);

    static native boolean extremelySlowPath(boolean condition);

    /**
     * The existing {@code MultiThreadedMonitorSupport} singleton owns inflation and signaling.
     * Use that implementation directly when it moves to the guest. The event hooks can be removed
     * independently once the JFR runtime is available here.
     */
    public interface Support {
        @Uninterruptible(reason = "Avoid stack overflow error before yellow zone has been activated", callerMustBe = true)
        void enterFromBytecode(Object obj);

        /** Called with the yellow zone available and the status returned by the fast path. */
        void exitAfterFastPath(Object obj, int status);

        boolean hasJfrSupport();

        long elapsedTicks();

        long getVThreadEpochId(Thread thread);

        long noEpochId();

        void emitMonitorEnter(Object obj, long previousOwnerTid, String previousOwnerVThreadName, long previousOwnerVThreadEpochId, long startTicks);

        void emitMonitorWait(long startTicks, Object obj, long notifierTid, String notifierVThreadName, long notifierVThreadEpochId, long timeout, boolean timedOut);
    }

    @GuestFold(resolver = LayeredGuestFoldResolver.INITIAL_LAYER)
    static Support support() {
        return ImageSingletons.lookup(Support.class);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Avoid stack overflow error before yellow zone has been activated")
    private static void slowPathMonitorEnter(Object obj) {
        try {
            support().enterFromBytecode(obj);

        } catch (OutOfMemoryError ex) {
            /*
             * Exposing OutOfMemoryError to application. Note that since the foreign call from
             * snippets to this method does not have an exception edge, it is possible this throw
             * will miss the proper exception handler.
             */
            throw ex;
        } catch (Throwable ex) {
            /*
             * The foreign call from snippets to this method does not have an exception edge. So we
             * could miss an exception handler if we unwind an exception from this method.
             *
             * The only exception that the monitorenter bytecode is specified to throw is a
             * NullPointerException, and the null check already happens beforehand. So any exception
             * would be surprising to users anyway.
             *
             * Finally, it would not be clear whether the monitor is locked or unlocked in case of
             * an exception.
             */
            throw VMError.shouldNotReachHere("Unexpected exception in MonitorSupport.monitorEnter", ex);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Avoid stack overflow error before yellow zone has been activated", calleeMustBe = false)
    private static void slowPathMonitorExit(Object obj, int status) {
        StackOverflowCheck.singleton().makeYellowZoneAvailable();
        try {
            support().exitAfterFastPath(obj, status);

        } catch (OutOfMemoryError ex) {
            /*
             * Exposing OutOfMemoryError to application. Note that since the foreign call from
             * snippets to this method does not have an exception edge, it is possible this throw
             * will miss the proper exception handler.
             */
            throw ex;
        } catch (Throwable ex) {
            /*
             * The foreign call from snippets to this method does not have an exception edge. So we
             * could miss an exception handler if we unwind an exception from this method.
             *
             * Graal enforces structured locking and unlocking. This is a restriction compared to
             * the Java Virtual Machine Specification, but it ensures that we never need to throw an
             * IllegalMonitorStateException.
             */
            throw VMError.shouldNotReachHere("Unexpected exception in MonitorSupport.monitorExit", ex);

        } finally {
            StackOverflowCheck.singleton().protectYellowZone();
        }
    }
}
