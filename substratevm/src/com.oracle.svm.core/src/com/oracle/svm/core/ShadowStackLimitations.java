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
package com.oracle.svm.core;

/**
 * Features that are not yet supported together with hardware shadow stacks, that is
 * {@code -H:CFI=HW} on AMD64 (see {@link SubstrateControlFlowIntegrity#useShadowStack()}).
 *
 * This class is the single place that lists them. Each of these features transfers control in a
 * way that the shadow stack does not allow without additional support, and is rejected at build
 * time (or, for continuations, disabled) until that support exists. They are temporary limitations
 * of the first version (elide-dev/graal#337), not design decisions: to lift one, implement the
 * support, flip its constant, and remove the corresponding check in
 * {@code com.oracle.svm.hosted.image.ShadowStackFeature}.
 */
public final class ShadowStackLimitations {

    /**
     * Deoptimization (runtime compilation, Truffle, deoptimization tests). Supported: with
     * {@code -H:CFI=HW}, deoptimization marks a slot in the frame instead of writing its return
     * address ({@code Deoptimizer.patchesReturnAddresses()}), and materialized frames return through
     * a trampoline that pushes one shadow stack entry per frame ({@code DeoptReturnStack}).
     */
    public static final boolean DEOPTIMIZATION_SUPPORTED = true;

    /**
     * Continuations (virtual threads on their own stacks). Supported: each continuation runs on its
     * own small shadow stack (a slot of a shared shadow stack mapping), whose entries stay in place
     * while it is frozen and are switched back in when it is thawed. Deep continuations are pinned
     * to their carrier, native calls and VM operations run on the shadow stack of the thread (see
     * {@code com.oracle.svm.core.thread.ContinuationShadowStack}).
     */
    public static final boolean CONTINUATIONS_SUPPORTED = true;

    /**
     * Runtime class loading, the Crema interpreter and Ristretto. Supported: the interpreter stubs
     * (enter, leave, upcall and downcall stubs, bytecode handler dispatch) keep calls and returns
     * paired. Deoptimization of Ristretto code to the interpreter ends in a stub that jumps to the
     * interpreter entry point with the stack pointer of the caller of the deoptimized frame; it pops
     * the shadow stack entries of the deoptimization stubs first, like the deoptimization exit stub.
     */
    public static final boolean RUNTIME_CLASS_LOADING_SUPPORTED = true;

    /** Layered images. Every layer object must be checked; not done or tested yet. */
    public static final boolean LAYERED_IMAGES_SUPPORTED = false;

    /**
     * Calls through the PLT/GOT ({@code -H:+EnablePLTGOT}). Supported: the PLT stubs and the
     * resolver exit only jump (the resolver leaves its frame and tail-jumps to the resolved
     * method), so calls and returns stay paired.
     */
    public static final boolean PLT_GOT_SUPPORTED = true;

    private ShadowStackLimitations() {
    }
}
