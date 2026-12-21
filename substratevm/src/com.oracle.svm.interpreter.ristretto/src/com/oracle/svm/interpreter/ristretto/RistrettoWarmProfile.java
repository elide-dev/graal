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
package com.oracle.svm.interpreter.ristretto;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.interpreter.metadata.BytecodeStream;
import com.oracle.svm.interpreter.metadata.Bytecodes;
import com.oracle.svm.interpreter.metadata.LookupSwitch;
import com.oracle.svm.interpreter.metadata.TableSwitch;
import com.oracle.svm.interpreter.ristretto.meta.RistrettoMethod;

import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.nodes.spi.StableProfileProvider;
import jdk.vm.ci.meta.DeoptimizationReason;
import jdk.vm.ci.meta.JavaMethodProfile;
import jdk.vm.ci.meta.JavaTypeProfile;
import jdk.vm.ci.meta.ProfilingInfo;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.TriState;

/**
 * A root's scalar interpreter observations, bound to its current loader during preparation.
 * Only the enclosing store handles class-file identity and SDK compatibility. This payload
 * contains no linkage records or receiver types and cannot resolve a class or publish a link.
 * <p>
 * The verified bytecodes supply the order of the observations and all array lengths. No
 * compilation thread needs to read the file or access a live root profile.
 */
public final class RistrettoWarmProfile implements ProfilingInfo {
    static final int MAX_PAYLOAD_BYTES = 1 << 20;
    private static final int MAGIC_VERSION = 0x52575001;
    private static final int MAX_CODE_SIZE = 65535;
    private static final DeoptimizationReason[] REASONS = DeoptimizationReason.values();
    private static final TriState[] NULL_STATES = TriState.values();

    private final ResolvedJavaMethod method;
    private final int entryBCI;
    private final int codeSize;
    private final boolean mature;
    private final int[] deoptimizations = new int[REASONS.length];
    private final EconomicMap<Integer, Double> branches = EconomicMap.create();
    private final EconomicMap<Integer, double[]> switches = EconomicMap.create();
    private final EconomicMap<Integer, TriState> nulls = EconomicMap.create();

    /** Reads a stable view once on the submitting thread, leaving no deferred profile queries. */
    public static byte[] capture(RistrettoMethod root, int entryBCI) {
        requireLoadingThread();
        ProfilingInfo info = new StableProfileProvider().getProfilingInfo(null, root, true, true);
        return encode(root.getInterpreterMethod(), entryBCI, info);
    }

    /** Reconstructs a self-contained snapshot, rejecting malformed or stale inputs before queuing. */
    public static RistrettoWarmProfile prepare(byte[] payload, RistrettoMethod root, int entryBCI) {
        requireLoadingThread();
        return decode(payload, root.getInterpreterMethod(), entryBCI);
    }

    private static void requireLoadingThread() {
        if (Thread.currentThread() instanceof RuntimeClassLoading.NoClassLoadingThread) {
            throw new IllegalArgumentException("Warm profile preparation requires a class-loading thread");
        }
    }

    void checkRoot(RistrettoMethod root, int bci) {
        if (!method.equals(root.getInterpreterMethod()) || entryBCI != bci) {
            throw new IllegalArgumentException("Warm profile belongs to another method, loader or entry BCI");
        }
    }

    /** Give each retry its own lazy cache for callees. All root views share one interpreter profile. */
    StableProfileProvider newProvider(ResolvedJavaMethod root) {
        return new StableProfileProvider() {
            @Override
            public ProfilingInfo deriveForContext(NodeSourcePosition context, ResolvedJavaMethod callee, boolean normal, boolean osr) {
                return root.equals(callee) ? RistrettoWarmProfile.this : super.deriveForContext(context, callee, normal, osr);
            }
        };
    }

    private static byte[] encode(ResolvedJavaMethod method, int entryBCI, ProfilingInfo info) {
        byte[] code = bytecodes(method, entryBCI);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC_VERSION);
            out.writeUTF(method.getDeclaringClass().toClassName());
            out.writeUTF(method.getName());
            out.writeUTF(method.getSignature().toMethodDescriptor());
            out.writeInt(entryBCI);
            out.writeShort(code.length);
            out.writeInt(Arrays.hashCode(code));
            out.writeBoolean(info.isMature());
            for (DeoptimizationReason reason : REASONS) {
                int count = info.getDeoptimizationCount(reason);
                if (count < 0) {
                    throw new IllegalArgumentException("Invalid deoptimization count");
                }
                out.writeInt(count);
            }
            for (int bci = 0; bci < code.length; bci = BytecodeStream.nextBCI(code, bci)) {
                int opcode = BytecodeStream.currentBC(code, bci);
                if (Bytecodes.isProfiledIfBranch(opcode)) {
                    out.writeDouble(branchProbability(info.getBranchTakenProbability(bci)));
                } else if (Bytecodes.isTypeProfiled(opcode)) {
                    out.writeByte(info.getNullSeen(bci).ordinal());
                } else if (isSwitch(opcode)) {
                    double[] probabilities = info.getSwitchProbabilities(bci);
                    out.writeBoolean(probabilities != null);
                    if (probabilities != null) {
                        checkSwitch(probabilities, switchSize(code, bci, opcode));
                        for (double probability : probabilities) {
                            out.writeDouble(probability);
                        }
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Cannot encode warm profile", ex);
        }
        if (bytes.size() > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Warm profile is too large");
        }
        return bytes.toByteArray();
    }

    private static RistrettoWarmProfile decode(byte[] payload, ResolvedJavaMethod method, int entryBCI) {
        if (payload == null || payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid warm profile size");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            return new RistrettoWarmProfile(in, method, entryBCI);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Malformed warm profile", ex);
        }
    }

    private RistrettoWarmProfile(DataInputStream in, ResolvedJavaMethod method, int entryBCI) throws IOException {
        this.method = method;
        this.entryBCI = entryBCI;
        byte[] code = bytecodes(method, entryBCI);
        this.codeSize = code.length;
        if (in.readInt() != MAGIC_VERSION || !in.readUTF().equals(method.getDeclaringClass().toClassName()) || !in.readUTF().equals(method.getName()) ||
                        !in.readUTF().equals(method.getSignature().toMethodDescriptor()) || in.readInt() != entryBCI || in.readUnsignedShort() != codeSize || in.readInt() != Arrays.hashCode(code)) {
            throw new IllegalArgumentException("Incompatible warm profile");
        }
        mature = readFlag(in);
        for (int i = 0; i < deoptimizations.length; i++) {
            int count = in.readInt();
            if (count < 0) {
                throw new IllegalArgumentException("Invalid deoptimization count");
            }
            deoptimizations[i] = count;
        }
        for (int bci = 0; bci < codeSize; bci = BytecodeStream.nextBCI(code, bci)) {
            int opcode = BytecodeStream.currentBC(code, bci);
            if (Bytecodes.isProfiledIfBranch(opcode)) {
                double probability = branchProbability(in.readDouble());
                if (probability != -1) {
                    branches.put(bci, probability);
                }
            } else if (Bytecodes.isTypeProfiled(opcode)) {
                int state = in.readUnsignedByte();
                if (state >= NULL_STATES.length) {
                    throw new IllegalArgumentException("Invalid null profile");
                }
                if (NULL_STATES[state] != TriState.UNKNOWN) {
                    nulls.put(bci, NULL_STATES[state]);
                }
            } else if (isSwitch(opcode) && readFlag(in)) {
                double[] probabilities = new double[switchSize(code, bci, opcode)];
                for (int i = 0; i < probabilities.length; i++) {
                    probabilities[i] = in.readDouble();
                }
                checkSwitch(probabilities, probabilities.length);
                switches.put(bci, probabilities);
            }
        }
        if (in.read() != -1) {
            throw new IllegalArgumentException("Trailing warm profile data");
        }
    }

    private static byte[] bytecodes(ResolvedJavaMethod method, int entryBCI) {
        byte[] source = method.getCode();
        if (source == null || source.length == 0 || source.length > MAX_CODE_SIZE) {
            throw new IllegalArgumentException("Warm profiles require a bytecode method");
        }
        byte[] code = source;
        boolean validEntry = entryBCI == RistrettoUtils.INVOCATION_ENTRY_BCI;
        for (int bci = 0; bci < code.length; bci = BytecodeStream.nextBCI(code, bci)) {
            validEntry |= bci == entryBCI;
            if (BytecodeStream.currentBC(code, bci) == Bytecodes.INVOKEDYNAMIC) {
                // Crema stores a loader-local call-site index in these two operand bytes.
                if (code == source) {
                    code = source.clone();
                }
                code[bci + 3] = 0;
                code[bci + 4] = 0;
            }
        }
        if (!validEntry) {
            throw new IllegalArgumentException("Invalid warm profile entry BCI");
        }
        return code;
    }

    private static boolean readFlag(DataInputStream in) throws IOException {
        int flag = in.readUnsignedByte();
        if (flag > 1) {
            throw new IllegalArgumentException("Invalid warm profile flag");
        }
        return flag != 0;
    }

    private static boolean isSwitch(int opcode) {
        return opcode == Bytecodes.TABLESWITCH || opcode == Bytecodes.LOOKUPSWITCH;
    }

    private static int switchSize(byte[] code, int bci, int opcode) {
        int cases = opcode == Bytecodes.TABLESWITCH ? TableSwitch.numberOfCases(code, bci) : LookupSwitch.numberOfCases(code, bci);
        return cases + 1;
    }

    private static double branchProbability(double probability) {
        if (probability != -1 && !(probability >= 0 && probability <= 1)) {
            throw new IllegalArgumentException("Invalid branch probability");
        }
        return probability;
    }

    private static void checkSwitch(double[] probabilities, int expected) {
        if (probabilities.length != expected) {
            throw new IllegalArgumentException("Wrong switch profile length");
        }
        double sum = 0;
        for (double p : probabilities) {
            if (!(p >= 0 && p <= 1)) {
                throw new IllegalArgumentException("Invalid switch probability");
            }
            sum += p;
        }
        if (Math.abs(sum - 1) > 1e-9) {
            throw new IllegalArgumentException("Switch probabilities must sum to one");
        }
    }

    @Override
    public int getCodeSize() {
        return codeSize;
    }

    @Override
    public boolean isMature() {
        return mature;
    }

    @Override
    public void setMature() {
        throw new UnsupportedOperationException();
    }

    @Override
    public double getBranchTakenProbability(int bci) {
        return branches.get(bci, -1.0);
    }

    @Override
    public double[] getSwitchProbabilities(int bci) {
        double[] probabilities = switches.get(bci);
        return probabilities == null ? null : probabilities.clone();
    }

    @Override
    public TriState getNullSeen(int bci) {
        return nulls.get(bci, TriState.UNKNOWN);
    }

    @Override
    public int getDeoptimizationCount(DeoptimizationReason reason) {
        return deoptimizations[reason.ordinal()];
    }

    // The interpreter exposes no per-site execution counts, exception observations or IR sizes.
    @Override
    public int getExecutionCount(int bci) {
        return -1;
    }

    @Override
    public TriState getExceptionSeen(int bci) {
        return TriState.UNKNOWN;
    }

    @Override
    public boolean setCompilerIRSize(Class<?> irType, int nodeCount) {
        return false;
    }

    @Override
    public int getCompilerIRSize(Class<?> irType) {
        return -1;
    }

    @Override
    public JavaTypeProfile getTypeProfile(int bci) {
        return null;
    }

    @Override
    public JavaMethodProfile getMethodProfile(int bci) {
        return null;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static final class TestingBackdoor {
        public static StableProfileProvider provider(RistrettoWarmProfile profile) {
            return profile.newProvider(profile.method);
        }

        public static byte[] capture(ResolvedJavaMethod method, int entryBCI, ProfilingInfo info) {
            return encode(method, entryBCI, info);
        }

        public static RistrettoWarmProfile prepare(byte[] payload, ResolvedJavaMethod method, int entryBCI) {
            return decode(payload, method, entryBCI);
        }
    }
}
