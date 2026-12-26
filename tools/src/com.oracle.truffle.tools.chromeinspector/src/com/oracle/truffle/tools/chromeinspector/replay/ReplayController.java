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
package com.oracle.truffle.tools.chromeinspector.replay;

import com.oracle.truffle.api.debug.SuspendedEvent;

/** Per-engine recorder integration for custom Chrome DevTools Protocol clients. */
@FunctionalInterface
public interface ReplayController {
    /** Attach to the configured inspector before entering the guest. */
    @FunctionalInterface
    interface Launcher {
        void attach(ReplayController controller);
    }

    enum Command {
        STEP_BACK,
        REVERSE_CONTINUE
    }

    /**
     * Called on the suspended thread. Prepare a restart and return true, or return false to
     * leave the current suspension available to the client.
     */
    boolean prepareSeek(Command command, SuspendedEvent event);

    /** Return false at intermediate stops while replaying to the requested target. */
    default boolean shouldStop(SuspendedEvent event) {
        return true;
    }
}
