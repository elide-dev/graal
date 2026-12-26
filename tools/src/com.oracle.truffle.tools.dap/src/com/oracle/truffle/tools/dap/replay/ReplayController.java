/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.tools.dap.replay;

import com.oracle.truffle.api.debug.SuspendedEvent;

/** Per-session integration point for a guest execution recorder. */
@FunctionalInterface
public interface ReplayController {
    /** Engine service for starting a development session with a replay backend. */
    @FunctionalInterface
    interface Launcher {
        void start(String address, ReplayController controller);
    }

    enum Command {
        STEP_BACK,
        REVERSE_CONTINUE
    }

    /**
     * Called on the suspended guest thread. On success, prepare the event to leave this stop and
     * arrange for replay to suspend at the target after the callback returns. Return false if
     * there is no earlier target, leaving the current suspension intact.
     */
    boolean prepareSeek(Command command, int threadId, SuspendedEvent event);

    /** Return false to skip a suspension encountered while replaying to the target. */
    default boolean shouldStop(SuspendedEvent event) {
        return true;
    }

    /**
     * Opt in only if the callbacks below isolate debugger code from the program's timeline and
     * input recording. Existing controllers retain read-only inspection.
     */
    default boolean supportsEvaluation() {
        return false;
    }

    /** Begin a nested debugger evaluation on the guest thread. Take its host inputs live. */
    default void beginEvaluation() {
    }

    /** Finish the innermost successful {@link #beginEvaluation()}, including on guest failure. */
    default void endEvaluation() {
    }

    /**
     * Return true only when the guest language guarantees this expression cannot mutate state.
     * Unknown expressions conservatively invalidate reverse navigation.
     */
    default boolean isSideEffectFree(String expression) {
        return false;
    }

    /**
     * Filter replay stops after DAP has checked function names, conditions and per-run hit counts.
     * Controllers using ReplayExecution should pass both arguments through to its matching method.
     */
    default boolean shouldStop(SuspendedEvent event, boolean breakpointHit) {
        return (breakpointHit || !event.isBreakpointHit() || event.isStep()) && shouldStop(event);
    }
}
