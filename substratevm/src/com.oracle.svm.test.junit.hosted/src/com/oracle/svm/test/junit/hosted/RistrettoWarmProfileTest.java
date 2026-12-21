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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.interpreter.metadata.BytecodeStream;
import com.oracle.svm.interpreter.metadata.Bytecodes;
import com.oracle.svm.interpreter.ristretto.RistrettoWarmProfile;
import com.oracle.svm.interpreter.ristretto.RistrettoWarmProfile.TestingBackdoor;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoProfilingInfo;

import jdk.graal.compiler.core.test.GraalCompilerTest;
import jdk.graal.compiler.nodes.spi.StableProfileProvider;
import jdk.vm.ci.meta.DeoptimizationReason;
import jdk.vm.ci.meta.JavaTypeProfile;
import jdk.vm.ci.meta.ProfilingInfo;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.TriState;

/** Exercises the runtime scalar codec against bytecodes obtained from the hosted JVM. */
public class RistrettoWarmProfileTest extends GraalCompilerTest {
    private static final int ENTRY = -1;
    private static final double[] PROBABILITIES = {0.25, 0.125, 0.125, 0.5};

    public static int branch(Object argument) {
        return argument == null ? 1 : 2;
    }

    public static int dense(int key) {
        return switch (key) {
            case 1 -> 3;
            case 2 -> 4;
            case 3 -> 5;
            default -> 6;
        };
    }

    public static int sparse(int key) {
        return switch (key) {
            case 1 -> 3;
            case 200 -> 4;
            case 30000 -> 5;
            default -> 6;
        };
    }

    public static int invoke(Object arg) {
        return arg.hashCode();
    }

    private static final ProfilingInfo OBSERVATIONS = new RistrettoProfilingInfo(null) {
        @Override
        public JavaTypeProfile getTypeProfile(int bci) {
            throw new AssertionError("Capturing scalar observations must not query receivers");
        }

        @Override
        public TriState getNullSeen(int bci) {
            return TriState.FALSE;
        }

        @Override
        public boolean isMature() {
            return true;
        }

        @Override
        public double getBranchTakenProbability(int bci) {
            return 0.125;
        }

        @Override
        public double[] getSwitchProbabilities(int bci) {
            return PROBABILITIES;
        }

        @Override
        public int getDeoptimizationCount(DeoptimizationReason reason) {
            return reason.ordinal() + 1;
        }
    };

    private static int findSite(ResolvedJavaMethod method) {
        byte[] code = method.getCode();
        for (int bci = 0; bci < code.length; bci = BytecodeStream.nextBCI(code, bci)) {
            int op = BytecodeStream.currentBC(code, bci);
            if (Bytecodes.isTypeProfiled(op) || Bytecodes.isProfiledIfBranch(op) || op == Bytecodes.TABLESWITCH || op == Bytecodes.LOOKUPSWITCH) {
                return bci;
            }
        }
        throw new AssertionError("No profile site");
    }

    private static RistrettoWarmProfile roundTrip(ResolvedJavaMethod method) {
        byte[] payload = TestingBackdoor.capture(method, ENTRY, OBSERVATIONS);
        RistrettoWarmProfile profile = TestingBackdoor.prepare(payload, method, ENTRY);
        Arrays.fill(payload, (byte) 0);
        return profile;
    }

    @Test
    public void rootViewsAndFreshCallees() {
        ResolvedJavaMethod root = getResolvedJavaMethod("branch");
        ResolvedJavaMethod callee = getResolvedJavaMethod("invoke");
        RistrettoWarmProfile snapshot = roundTrip(root);
        Assert.assertEquals(root.getCodeSize(), snapshot.getCodeSize());
        assertTrue(snapshot.isMature());
        for (DeoptimizationReason reason : DeoptimizationReason.values()) {
            Assert.assertEquals(reason.ordinal() + 1, snapshot.getDeoptimizationCount(reason));
        }
        StableProfileProvider first = TestingBackdoor.provider(snapshot);
        StableProfileProvider retry = TestingBackdoor.provider(snapshot);
        int bci = findSite(root);
        Assert.assertEquals(0.125, first.getProfilingInfo(null, root, true, false).getBranchTakenProbability(bci), 0);
        Assert.assertEquals(0.125, first.getProfilingInfo(null, root).getBranchTakenProbability(bci), 0);
        Assert.assertEquals(0.125, retry.getProfilingInfo(null, root, false, true).getBranchTakenProbability(bci), 0);
        assertNotSame(first.getProfilingInfo(null, callee), retry.getProfilingInfo(null, callee));
        Assert.assertEquals(callee.getProfilingInfo(true, true).getCodeSize(), first.getProfilingInfo(null, callee).getCodeSize());
        RistrettoWarmProfile invoke = roundTrip(callee);
        Assert.assertEquals(TriState.FALSE, invoke.getNullSeen(findSite(callee)));
        assertNull(invoke.getTypeProfile(findSite(callee)));
        assertNull(invoke.getMethodProfile(findSite(callee)));
        Assert.assertEquals(-1, invoke.getBranchTakenProbability(0), 0);
        assertNull(invoke.getSwitchProbabilities(0));
    }

    @Test
    public void switchProbabilitiesAndValidation() {
        for (String name : new String[]{"dense", "sparse"}) {
            ResolvedJavaMethod method = getResolvedJavaMethod(name);
            RistrettoWarmProfile snapshot = roundTrip(method);
            int bci = findSite(method);
            double[] first = snapshot.getSwitchProbabilities(bci);
            assertArrayEquals(PROBABILITIES, first, 0);
            first[0] = -1;
            assertArrayEquals(PROBABILITIES, snapshot.getSwitchProbabilities(bci), 0);
            byte[] encoded = TestingBackdoor.capture(method, ENTRY, OBSERVATIONS);
            ByteBuffer.wrap(encoded).putDouble(encoded.length - Double.BYTES, 0.625);
            assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(encoded, method, ENTRY));
        }
    }

    @Test
    public void rejectsMalformedOrMismatchedPayloads() {
        ResolvedJavaMethod root = getResolvedJavaMethod("branch");
        ResolvedJavaMethod other = getResolvedJavaMethod("invoke");
        byte[] payload = TestingBackdoor.capture(root, ENTRY, OBSERVATIONS);
        assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(payload, other, ENTRY));
        assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(payload, root, 0));
        assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(new byte[(1 << 20) + 1], root, ENTRY));
        assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(Arrays.copyOf(payload, payload.length + 1), root, ENTRY));
        for (int len = 0; len < payload.length; len++) {
            byte[] truncated = Arrays.copyOf(payload, len);
            assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(truncated, root, ENTRY));
        }
        for (double p : new double[]{Double.NaN, Double.POSITIVE_INFINITY, 1.125, -0.5}) {
            ByteBuffer.wrap(payload).putDouble(payload.length - Double.BYTES, p);
            assertThrows(IllegalArgumentException.class, () -> TestingBackdoor.prepare(payload, root, ENTRY));
        }
    }
}
