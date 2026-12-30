/*
 * Copyright (c) 2019, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.amd64;

import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.DEOPT_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;

import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.graal.jdk.SubstrateArraycopySnippets.SubstrateGenericArrayCopyCallNode;
import com.oracle.svm.guest.staging.config.SubstrateGuestTarget;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;

import jdk.graal.compiler.nodes.PiNode;
import jdk.graal.compiler.nodes.SnippetAnchorNode;
import jdk.graal.compiler.nodes.UnreachableNode;
import jdk.graal.compiler.nodes.java.ArrayLengthNode;
import jdk.graal.compiler.replacements.ReplacementsUtil;
import jdk.graal.compiler.replacements.arraycopy.ArrayCopySnippets;
import jdk.vm.ci.meta.JavaKind;

/** The guest loads these snippet implementations independently of the hosted lowering provider. */
final class SubstrateAMD64ArrayCopySnippets extends ArrayCopySnippets {
    @Override
    protected int heapWordSize() {
        return SubstrateGuestTarget.getWordSize();
    }

    @Override
    public boolean hubsEqual(Object nonNullSrc, Object nonNullDest) {
        DynamicHub fromHub = KnownIntrinsics.readHub(nonNullSrc);
        DynamicHub toHub = KnownIntrinsics.readHub(nonNullDest);
        return fromHub == toHub;
    }

    @Override
    public boolean layoutHelpersEqual(Object nonNullSrc, Object nonNullDest) {
        DynamicHub fromHub = KnownIntrinsics.readHub(nonNullSrc);
        DynamicHub toHub = KnownIntrinsics.readHub(nonNullDest);
        return fromHub.getLayoutEncoding() == toHub.getLayoutEncoding();
    }

    @Override
    protected boolean useOriginalArraycopy() {
        return false;
    }

    @Override
    protected void doCheckcastArraycopySnippet(Object src, int srcPos, Object dest, int destPos, int length, JavaKind elementKind, LocationIdentity arrayLocation, Counters counters) {
        ReplacementsUtil.staticAssert(false, "checkcast Object[] arraycopy not implemented");
    }

    @Override
    protected void doGenericArraycopySnippet(Object src, int srcPos, Object dest, int destPos, int length, JavaKind elementKind, LocationIdentity arrayLocation, Counters counters,
                    boolean exceptionSeen) {
        ReplacementsUtil.staticAssert(false, "generic Object[] arraycopy not implemented");
    }

    @Override
    protected void doFailingArraycopySnippet(Object src, int srcPos, Object dest, int destPos, int length, JavaKind elementKind, Counters counters) {
        // Call the generic array copy which will throw an exception.
        SubstrateGenericArrayCopyCallNode.genericArraycopy(src, srcPos, dest, destPos, length, elementKind);
    }

    @Override
    protected int[] checkTypesAndLimits(Object src, int srcPos, Object dest, int destPos, int length, JavaKind elementKind, ArrayCopyTypeCheck arrayTypeCheck, Counters counters,
                    boolean exceptionSeen) {
        do {
            // using do-while(false) construct to make it PEA friendly
            // check types
            if (arrayTypeCheck != ArrayCopyTypeCheck.NO_ARRAY_TYPE_CHECK) {
                ReplacementsUtil.staticAssert(false, "unknown array type check ", arrayTypeCheck);
            }

            // check limits
            if (probability(DEOPT_PROBABILITY, srcPos < 0)) {
                counters.checkAIOOBECounter.inc();
                break;
            }
            int newSrcPos = PiNode.piCastPositive(srcPos, SnippetAnchorNode.anchor());
            if (probability(DEOPT_PROBABILITY, destPos < 0)) {
                counters.checkAIOOBECounter.inc();
                break;
            }
            int newDestPos = PiNode.piCastPositive(destPos, SnippetAnchorNode.anchor());
            if (probability(DEOPT_PROBABILITY, length < 0)) {
                counters.checkAIOOBECounter.inc();
                break;
            }
            int newLength = PiNode.piCastPositive(length, SnippetAnchorNode.anchor());
            if (probability(DEOPT_PROBABILITY, newSrcPos > ArrayLengthNode.arrayLength(src) - newLength)) {
                counters.checkAIOOBECounter.inc();
                break;
            }
            if (probability(DEOPT_PROBABILITY, newDestPos > ArrayLengthNode.arrayLength(dest) - newLength)) {
                counters.checkAIOOBECounter.inc();
                break;
            }
            counters.checkSuccessCounter.inc();
            return createCheckLimitsResult(newSrcPos, newDestPos, newLength);
        } while (false);
        SubstrateGenericArrayCopyCallNode.genericArraycopy(src, srcPos, dest, destPos, length, elementKind);
        throw UnreachableNode.unreachable();
    }
}
