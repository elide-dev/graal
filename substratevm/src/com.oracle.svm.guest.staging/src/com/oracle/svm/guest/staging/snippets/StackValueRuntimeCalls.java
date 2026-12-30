/*
 * Copyright (c) 2022, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.snippets;

import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.thread.CarrierThreadAccess;
import com.oracle.svm.guest.staging.util.PreallocatedExceptions;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Runtime targets of the virtual thread check in {@code StackValueSnippets}. The guest owns the
 * preallocated exception so the allocation-free path can throw it without accessing builder state.
 */
public final class StackValueRuntimeCalls {
    private static final String EXCEPTION_MESSAGE = "StackValue must not be used in a virtual thread unless the method is annotated @" +
                    Uninterruptible.class.getSimpleName() + '.';
    private static final IllegalThreadStateException CACHED_EXCEPTION = PreallocatedExceptions.createIllegalThreadStateException(EXCEPTION_MESSAGE + ' ' + PreallocatedExceptions.NO_STACK_MSG);

    private StackValueRuntimeCalls() {
    }

    public static boolean isVirtualThread() {
        /*
         * StackValue disallows both mounted and bound virtual threads. The carrier may still be
         * unassigned early in thread startup.
         */
        Thread current = CarrierThreadAccess.getCurrentThreadOrNull();
        return current != null && current.isVirtual();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalThreadStateException getCachedException() {
        return CACHED_EXCEPTION;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalThreadStateException createException() {
        if (Heap.getHeap().isAllocationDisallowed()) {
            return CACHED_EXCEPTION;
        }
        return new IllegalThreadStateException(EXCEPTION_MESSAGE);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedException() {
        throw CACHED_EXCEPTION;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewException() {
        throw createException();
    }
}
