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
package com.oracle.svm.core.monitor;

import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.EXTREMELY_SLOW_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.FAST_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;

import org.graalvm.word.impl.BarrieredAccess;

import com.oracle.svm.guest.staging.core.monitor.JavaMonitor;
import com.oracle.svm.guest.staging.core.thread.VMOperationExecution;
import com.oracle.svm.shared.AlwaysInline;

import jdk.graal.compiler.api.directives.GraalDirectives;
import jdk.graal.compiler.nodes.PiNode;
import jdk.graal.compiler.nodes.SnippetAnchorNode;
import jdk.graal.compiler.replacements.ReplacementsUtil;

/** Shared between the monitor snippets and the retry in the runtime slow path. */
final class MonitorFastPath {
    private MonitorFastPath() {
    }

    @AlwaysInline("monitor fast path")
    static boolean tryInflatedMonitorEnter(Object obj, int monitorOffset) {
        if (probability(FAST_PATH_PROBABILITY, monitorOffset != 0)) {
            Object existingMonitor = BarrieredAccess.readObject(obj, monitorOffset);
            return tryFastMonitorEnter(existingMonitor);
        }
        return false;
    }

    @AlwaysInline("monitor fast path")
    private static boolean tryFastMonitorEnter(Object existingMonitor) {
        if (probability(FAST_PATH_PROBABILITY, existingMonitor != null)) {
            if (probability(EXTREMELY_SLOW_PATH_PROBABILITY, VMOperationExecution.isInProgress())) {
                return false; // fail on slow-path
            }

            if (GraalDirectives.inIntrinsic()) {
                ReplacementsUtil.dynamicAssert(existingMonitor instanceof JavaMonitor, "expecting inflated monitor");
            } else {
                assert existingMonitor instanceof JavaMonitor;
            }

            JavaMonitor inflatedMonitor = (JavaMonitor) PiNode.piCast(existingMonitor, JavaMonitor.class, false, true, SnippetAnchorNode.anchor());
            return inflatedMonitor.tryFastMonitorEnter();
        }
        return false;
    }

    @AlwaysInline("monitor fast path")
    static int tryFastBalancedMonitorExit(Object existingMonitor) {
        /*
         * Because Graal enforces structured locking, and we do not support deflation, if we reach
         * here, we must always have an inflated monitor.
         */
        ReplacementsUtil.dynamicAssert(existingMonitor instanceof JavaMonitor, "expecting inflated monitor");

        JavaMonitor inflatedMonitor = (JavaMonitor) PiNode.piCast(existingMonitor, JavaMonitor.class, false, true, SnippetAnchorNode.anchor());
        return inflatedMonitor.tryFastBalancedMonitorExit();
    }
}
