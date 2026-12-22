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
package com.oracle.svm.test.junit.hosted;

import static com.oracle.svm.interpreter.ristretto.profile.RistrettoCompileStateMachine.shouldSubmitOSR;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RistrettoOSRSubmissionTest {
    @Test
    public void pendingInvocationDoesNotBlockOSRUnlessRunningOnSoleCompiler() {
        assertFalse(shouldSubmitOSR(false, 100, 100, 1, false));
        assertTrue(shouldSubmitOSR(false, 101, 100, 1, false));
        assertFalse(shouldSubmitOSR(true, 101, 100, 1, false));
        assertTrue(shouldSubmitOSR(true, 101, 100, 2, false));
    }

    @Test
    public void hotActivationCanRequestOSRAfterInvocationFinishes() {
        long backedges = Integer.MAX_VALUE + 1L;
        assertFalse(shouldSubmitOSR(true, backedges, 100, 1, false));
        assertTrue(shouldSubmitOSR(false, backedges + 1, 100, 1, false));
    }

    @Test
    public void keepZeroThresholdAndBlockingModesImmediate() {
        assertTrue(shouldSubmitOSR(true, 1, 0, 1, false));
        assertTrue(shouldSubmitOSR(true, 101, 100, 1, true));
    }
}
