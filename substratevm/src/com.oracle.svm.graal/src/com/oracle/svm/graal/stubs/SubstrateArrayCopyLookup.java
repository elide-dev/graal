/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.graal.stubs;

import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.HAS_SIDE_EFFECT;

import java.util.ArrayList;
import java.util.EnumMap;

import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.guest.staging.graal.stubs.ArrayCopyRuntimeCalls;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.replacements.arraycopy.ArrayCopyLookup;
import jdk.vm.ci.meta.JavaKind;

final class SubstrateArrayCopyLookup implements ArrayCopyLookup {

    static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS;
    // ARRAYCOPY_DESCRIPTORS is indexed by "disjoint" and "killInit" flags.
    @SuppressWarnings("unchecked") static final EnumMap<JavaKind, SubstrateForeignCallDescriptor>[][] ARRAYCOPY_DESCRIPTORS = (EnumMap<JavaKind, SubstrateForeignCallDescriptor>[][]) new EnumMap<?, ?>[2][2];

    static {
        ArrayList<SubstrateForeignCallDescriptor> descriptors = new ArrayList<>();
        for (int killInit = 0; killInit < 2; killInit++) {
            EnumMap<JavaKind, SubstrateForeignCallDescriptor> disjointMap = new EnumMap<>(JavaKind.class);
            EnumMap<JavaKind, SubstrateForeignCallDescriptor> conjointMap = new EnumMap<>(JavaKind.class);
            for (JavaKind kind : JavaKind.values()) {
                if (kind.isPrimitive() && kind != JavaKind.Void) {
                    SubstrateForeignCallDescriptor conjointCall = findDescriptor(kind.getJavaName() + "ConjointArraycopy", kind, killInit != 0);
                    SubstrateForeignCallDescriptor disjointCall = findDescriptor(kind.getJavaName() + "DisjointArraycopy", kind, killInit != 0);
                    conjointMap.put(kind, conjointCall);
                    disjointMap.put(kind, disjointCall);
                }
            }
            descriptors.addAll(conjointMap.values());
            descriptors.addAll(disjointMap.values());
            ARRAYCOPY_DESCRIPTORS[0][killInit] = conjointMap;
            ARRAYCOPY_DESCRIPTORS[1][killInit] = disjointMap;
        }
        FOREIGN_CALLS = descriptors.toArray(new SubstrateForeignCallDescriptor[descriptors.size()]);
    }

    private static SubstrateForeignCallDescriptor findDescriptor(String name, JavaKind elementKind, boolean killInit) {
        LocationIdentity killedLocation = killInit ? LocationIdentity.INIT_LOCATION : NamedLocationIdentity.getArrayLocation(elementKind);
        return SnippetRuntime.findForeignCall(name + (killInit ? "KillInit" : ""), ArrayCopyRuntimeCalls.class, name, HAS_SIDE_EFFECT, killedLocation);
    }

    @Override
    public ForeignCallDescriptor lookupArraycopyDescriptor(JavaKind kind, boolean aligned, boolean disjoint, boolean uninit, LocationIdentity killedLocation) {
        boolean killInit = killedLocation.isInit();
        if (!kind.isPrimitive() || kind == JavaKind.Void || uninit || (!killInit && !killedLocation.equals(NamedLocationIdentity.getArrayLocation(kind)))) {
            throw VMError.unsupportedFeature("Fast ArrayCopy on " + kind + ", uninit " + uninit + ", killing " + killedLocation + " not supported yet.");
        }
        return ARRAYCOPY_DESCRIPTORS[disjoint ? 1 : 0][killInit ? 1 : 0].get(kind);
    }
}
