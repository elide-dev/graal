/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.api.bytecode;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.dsl.GenerateAOT;
import com.oracle.truffle.api.frame.FrameSlotKind;

/**
 * Optional facts for preparing a {@link GenerateAOT} bytecode root. Implement {@link Provider}
 * on the root to supply them. The language owns the proof of each fact. With no guard, it
 * must hold for all executions. A guard must be invalidated before changing the binding it
 * describes. An invalid guard discards the plan. A storage type transition uses the ordinary
 * interpreter widening path. No fact changes the language's type or exception semantics.
 * <p>
 * Use descriptors from this callback only. They identify logical locals and operations in this
 * root, independently of the interpreter layout. An unavailable representation falls back to
 * boxed execution. Incompatible requests fail preparation before the new node is published.
 *
 * @since 25.7
 */
public final class BytecodeAOT {
    /**
     * Optional language hook for an unexecuted root.
     *
     * @since 25.7
     */
    public interface Provider {
        /**
         * Supplies facts without executing guest code. Do not retain the argument or its descriptors.
         *
         * @since 25.7
         */
        void prepareBytecode(BytecodeAOT facts);
    }

    private final List<LocalVariable> locals;
    private final List<Instruction> instructions;
    private final Set<LocalVariable> descriptors = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Instruction> sites = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    final Map<Integer, FrameSlotKind> storage = new HashMap<>();
    final Map<Instruction, Map<Integer, FrameSlotKind>> operands = new HashMap<>();
    final Map<Instruction, Double> branches = new HashMap<>();
    final Set<Assumption> guards = new LinkedHashSet<>();

    BytecodeAOT(BytecodeNode node) {
        locals = List.copyOf(node.getLocals());
        instructions = List.copyOf(node.getInstructionsAsList());
        descriptors.addAll(locals);
        sites.addAll(instructions);
    }

    /**
     * Returns the local descriptors. Disjoint live ranges of one logical local share one type.
     *
     * @since 25.7
     */
    public List<LocalVariable> locals() {
        return locals;
    }

    /**
     * Returns the instructions in bytecode order.
     *
     * @since 25.7
     */
    public List<Instruction> instructions() {
        return instructions;
    }

    /**
     * Requests a representation for every load and store of a local, including loop backedges.
     * Supply no assumptions for a proven representation.
     *
     * @since 25.7
     */
    public void local(LocalVariable local, FrameSlotKind kind, Assumption... assumptions) {
        if (!descriptors.contains(local)) {
            throw new IllegalArgumentException("Foreign local");
        }
        request(storage, local.getLocalIndex(), kind, assumptions);
    }

    /**
     * Requests the representation of a zero-based dynamic input of an operation. Producer
     * and consumer must both support it. Supply no assumptions for a proven representation.
     *
     * @since 25.7
     */
    public void operand(Instruction instruction, int index, FrameSlotKind kind, Assumption... assumptions) {
        checkSite(instruction);
        if (index < 0) {
            throw new IllegalArgumentException("Negative operand index");
        }
        request(operands.computeIfAbsent(instruction, k -> new HashMap<>()), index, kind, assumptions);
    }

    /**
     * Declares the only reachable condition value at a conditional branch. Supply no assumptions
     * for a proof. A violated prediction transfers to the interpreter.
     *
     * @since 25.7
     */
    public void condition(Instruction branch, boolean value, Assumption... assumptions) {
        branch(branch, value ? 1 : 0);
        guard(assumptions);
    }

    /**
     * Hints at the probability of a true condition, strictly between zero and one. Both edges
     * remain reachable.
     *
     * @since 25.7
     */
    public void probability(Instruction branch, double probability) {
        if (!(probability > 0 && probability < 1)) {
            throw new IllegalArgumentException("Expected a probability strictly between zero and one");
        }
        branch(branch, probability);
    }

    private void branch(Instruction branch, double probability) {
        checkSite(branch);
        if (branch.getArguments().stream().noneMatch(a -> a.getKind() == Instruction.Argument.Kind.BRANCH_PROFILE)) {
            throw new IllegalArgumentException("Expected a conditional branch");
        }
        Double previous = branches.putIfAbsent(branch, probability);
        if (previous != null && previous != probability) {
            throw new IllegalArgumentException("Conflicting branch facts");
        }
    }

    private void checkSite(Instruction instruction) {
        if (!sites.contains(instruction)) {
            throw new IllegalArgumentException("Foreign instruction");
        }
    }

    private void request(Map<Integer, FrameSlotKind> types, int index, FrameSlotKind kind, Assumption[] assumptions) {
        if (Objects.requireNonNull(kind) == FrameSlotKind.Illegal || kind == FrameSlotKind.Static) {
            throw new IllegalArgumentException("Expected a storage type");
        }
        FrameSlotKind previous = types.putIfAbsent(index, kind);
        if (previous != null && previous != kind) {
            throw new IllegalArgumentException("Conflicting representations");
        }
        guard(assumptions);
    }

    private void guard(Assumption[] assumptions) {
        for (Assumption assumption : assumptions) {
            guards.add(Objects.requireNonNull(assumption));
        }
    }
}
