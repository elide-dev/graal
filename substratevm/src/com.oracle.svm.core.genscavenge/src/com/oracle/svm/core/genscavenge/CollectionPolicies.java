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
package com.oracle.svm.core.genscavenge;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.type.CCharPointer;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.IsolateArgumentParser;
import com.oracle.svm.guest.staging.core.genscavenge.CollectionPolicyOptions;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Helper for creating and selecting serial GC {@link CollectionPolicy} instances.
 * Policies are created at image build-time so that runtime selection only changes which image-heap
 * instance is active.
 */
final class CollectionPolicies {
    private final CollectionPolicy[] policies;

    @Platforms(Platform.HOSTED_ONLY.class)
    CollectionPolicies() {
        policies = new CollectionPolicy[CollectionPolicyOptions.POLICY_COUNT];
        policies[CollectionPolicyOptions.ADAPTIVE2_POLICY] = new AdaptiveCollectionPolicy2();
        policies[CollectionPolicyOptions.ADAPTIVE_POLICY] = new AdaptiveCollectionPolicy();
        policies[CollectionPolicyOptions.LIBGRAAL_POLICY] = new LibGraalCollectionPolicy();
        policies[CollectionPolicyOptions.PROPORTIONATE_POLICY] = new ProportionateSpacesPolicy();
        policies[CollectionPolicyOptions.DYNAMIC_POLICY] = new DynamicCollectionPolicy();
        policies[CollectionPolicyOptions.BY_SPACE_AND_TIME_POLICY] = new BasicCollectionPolicies.BySpaceAndTime();
        policies[CollectionPolicyOptions.ONLY_COMPLETELY_POLICY] = new BasicCollectionPolicies.OnlyCompletely();
        policies[CollectionPolicyOptions.ONLY_INCREMENTALLY_POLICY] = new BasicCollectionPolicies.OnlyIncrementally();
        policies[CollectionPolicyOptions.NEVER_COLLECT_POLICY] = new BasicCollectionPolicies.NeverCollect();
    }

    @Uninterruptible(reason = "Called during startup.")
    CollectionPolicy getSelectedPolicy() {
        if (SubstrateOptions.useEpsilonGC()) {
            return policies[CollectionPolicyOptions.NEVER_COLLECT_POLICY];
        } else if (!SerialGCOptions.useRememberedSet()) {
            return policies[CollectionPolicyOptions.ONLY_COMPLETELY_POLICY];
        }

        int optionIndex = IsolateArgumentParser.getOptionIndex(SerialGCOptions.InitialCollectionPolicy);
        if (!IsolateArgumentParser.singleton().isNull(optionIndex)) {
            CCharPointer name = IsolateArgumentParser.singleton().getCCharPointerOptionValue(optionIndex);
            int policyIndex = CollectionPolicyOptions.getPolicyIndex(name);
            if (policyIndex >= 0) {
                return policies[policyIndex];
            }
        }

        /*
         * Return the default policy. If the name was unknown, option validation will report the
         * invalid option value once error reporting is available.
         */
        return policies[CollectionPolicyOptions.ADAPTIVE2_POLICY];
    }
}
