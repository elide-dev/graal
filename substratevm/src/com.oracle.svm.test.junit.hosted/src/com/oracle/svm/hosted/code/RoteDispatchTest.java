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
package com.oracle.svm.hosted.code;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;

import org.junit.Assert;
import org.junit.Test;

import jdk.vm.ci.meta.JavaMethodProfile;
import jdk.vm.ci.meta.JavaTypeProfile;
import jdk.vm.ci.meta.TriState;

public class RoteDispatchTest {
    @Test
    public void onlyOrdinaryJavaCallRegistersAreAccepted() {
        byte[] amd = {0, (byte) 0xff, (byte) 0xd0, (byte) 0xff, (byte) 0xd1, (byte) 0xff, 0x10};
        Assert.assertTrue(RoteCompilationResult.validDispatchInstruction("AMD64", 1, 2, amd, amd.length));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AMD64", 3, 2, amd, amd.length));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AMD64", 5, 2, amd, amd.length));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AMD64", 1, 2, amd, 2));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AMD64", Integer.MAX_VALUE, 2, amd, amd.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction("AMD64", 1, 2, amd, amd.length));

        byte[] arm = {(byte) 0xc0, 3, 0x3f, (byte) 0xd6, (byte) 0xc0, 3, 0x1f, (byte) 0xd6};
        Assert.assertTrue(RoteCompilationResult.validDispatchInstruction("AArch64", 0, 4, arm, arm.length));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AArch64", 4, 4, arm, arm.length));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("AArch64", 0, 4, arm, 3));
        Assert.assertFalse(RoteCompilationResult.validDispatchInstruction("unknown", 0, 4, arm, arm.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction("AArch64", 0, 4, arm, arm.length));
    }

    @Test
    public void indirectCallsCannotOverlapPatches() throws IOException {
        var used = new BitSet();
        RoteCompilationResult.claimPatch(used, 5, 2);
        Assert.assertThrows(IOException.class, () -> RoteCompilationResult.claimPatch(used, 1, 5));
        Assert.assertThrows(IOException.class, () -> RoteCompilationResult.claimPatch(used, 6, 4));
        RoteCompilationResult.claimPatch(used, 0, 5);
        RoteCompilationResult.claimPatch(used, 7, 2);
    }

    private static byte[] profiles(TriState nullSeen, double remaining) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            Assert.assertTrue(RoteDispatch.writeProfile(out, new JavaTypeProfile(nullSeen, 1.0, new JavaTypeProfile.ProfiledType[0])));
            Assert.assertTrue(RoteDispatch.writeProfile(out, new JavaMethodProfile(remaining, new JavaMethodProfile.ProfiledMethod[0])));
        }
        return bytes.toByteArray();
    }

    @Test
    public void profileNullabilityAndResidualProbabilityAreBound() throws IOException {
        byte[] baseline = profiles(TriState.UNKNOWN, 1.0);
        Assert.assertArrayEquals(baseline, profiles(TriState.UNKNOWN, 1.0));
        Assert.assertFalse(Arrays.equals(baseline, profiles(TriState.FALSE, 1.0)));
        Assert.assertFalse(Arrays.equals(baseline, profiles(TriState.UNKNOWN, 0.0)));
        try (var out = new DataOutputStream(new ByteArrayOutputStream())) {
            Assert.assertFalse(RoteDispatch.writeProfile(out, new JavaTypeProfile(null, 1.0, new JavaTypeProfile.ProfiledType[0])));
        }
    }
}
