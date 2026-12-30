/*
 * Copyright (c) 2012, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.snippets;

import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.HAS_SIDE_EFFECT;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;

import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.guest.staging.snippets.ImplicitExceptionRuntimeCalls;
import com.oracle.svm.guest.staging.snippets.StackValueRuntimeCalls;

/** Compiler descriptors for the guest's implicit exception factories and throw helpers. */
public final class ImplicitExceptions {
    private ImplicitExceptions() {
    }

    public static final SubstrateForeignCallDescriptor CREATE_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createNullPointerException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createOutOfBoundsException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_INTRINSIC_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "createIntrinsicOutOfBoundsException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createClassCastException", HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createArrayStoreException", HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "createIncompatibleClassChangeError",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ILLEGAL_ARGUMENT_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createIllegalArgumentException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_NEGATIVE_ARRAY_SIZE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createNegativeArraySizeException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_DIVISION_BY_ZERO_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createDivisionByZeroException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_INTEGER_OVERFLOW_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createIntegerOverflowException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_LONG_OVERFLOW_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createLongOverflowException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ASSERTION_ERROR_NULLARY = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createAssertionErrorNullary",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ASSERTION_ERROR_OBJECT = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createAssertionErrorObject",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ILLEGAL_MONITOR_STATE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "createIllegalMonitorStateException",
                    HAS_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor THROW_NEW_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewNullPointerException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_INTRINSIC_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewIntrinsicOutOfBoundsException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_OUT_OF_BOUNDS_EXCEPTION_WITH_ARGS = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewOutOfBoundsExceptionWithArgs",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewClassCastException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_CLASS_CAST_EXCEPTION_WITH_ARGS = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewClassCastExceptionWithArgs",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewArrayStoreException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ARRAY_STORE_EXCEPTION_WITH_ARGS = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewArrayStoreExceptionWithArgs",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewIncompatibleClassChangeError",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ILLEGAL_ARGUMENT_EXCEPTION_WITH_ARGS = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewIllegalArgumentExceptionWithArgs", NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_NEGATIVE_ARRAY_SIZE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewNegativeArraySizeException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ARITHMETIC_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewArithmeticException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_DIVISION_BY_ZERO_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewDivisionByZeroException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_INTEGER_OVERFLOW_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewIntegerOverflowException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_LONG_OVERFLOW_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewLongOverflowException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ASSERTION_ERROR_NULLARY = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewAssertionErrorNullary",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ASSERTION_ERROR_OBJECT = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwNewAssertionErrorObject",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ILLEGAL_MONITOR_STATE_EXCEPTION_WITH_ARGS = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwNewIllegalMonitorStateExceptionWithArgs", NO_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor CREATE_OPT_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createOptNullPointerException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_OPT_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createOptOutOfBoundsException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_OPT_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createOptClassCastException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_OPT_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "createOptArrayStoreException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_OPT_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "createOptIncompatibleClassChangeError",
                    HAS_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor THROW_OPT_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwOptNullPointerException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_OPT_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwOptOutOfBoundsException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_OPT_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwOptClassCastException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_OPT_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwOptArrayStoreException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_OPT_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwOptIncompatibleClassChangeError",
                    NO_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor GET_CACHED_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedNullPointerException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedOutOfBoundsException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedClassCastException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedArrayStoreException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "getCachedIncompatibleClassChangeError",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_ILLEGAL_ARGUMENT_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedIllegalArgumentException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "getCachedNegativeArraySizeException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_ARITHMETIC_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedArithmeticException",
                    HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_ASSERTION_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "getCachedAssertionError", HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor GET_CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "getCachedIllegalMonitorStateException",
                    HAS_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor THROW_CACHED_NULL_POINTER_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedNullPointerException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_OUT_OF_BOUNDS_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedOutOfBoundsException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_CLASS_CAST_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedClassCastException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ARRAY_STORE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedArrayStoreException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwCachedIncompatibleClassChangeError", NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ILLEGAL_ARGUMENT_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwCachedIllegalArgumentException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwCachedNegativeArraySizeException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ARITHMETIC_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedArithmeticException",
                    NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ASSERTION_ERROR = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class, "throwCachedAssertionError", NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION = SnippetRuntime.findForeignCall(ImplicitExceptionRuntimeCalls.class,
                    "throwCachedIllegalMonitorStateException",
                    NO_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor GET_CACHED_ILLEGAL_THREAD_STATE_EXCEPTION = SnippetRuntime.findForeignCall(StackValueRuntimeCalls.class,
                    "getCachedException", HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor CREATE_ILLEGAL_THREAD_STATE_EXCEPTION = SnippetRuntime.findForeignCall(StackValueRuntimeCalls.class,
                    "createException", HAS_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_CACHED_ILLEGAL_THREAD_STATE_EXCEPTION = SnippetRuntime.findForeignCall(StackValueRuntimeCalls.class,
                    "throwCachedException", NO_SIDE_EFFECT);
    public static final SubstrateForeignCallDescriptor THROW_NEW_ILLEGAL_THREAD_STATE_EXCEPTION = SnippetRuntime.findForeignCall(StackValueRuntimeCalls.class,
                    "throwNewException", NO_SIDE_EFFECT);

    public static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS = new SubstrateForeignCallDescriptor[]{
                    GET_CACHED_ILLEGAL_THREAD_STATE_EXCEPTION, CREATE_ILLEGAL_THREAD_STATE_EXCEPTION,
                    THROW_CACHED_ILLEGAL_THREAD_STATE_EXCEPTION, THROW_NEW_ILLEGAL_THREAD_STATE_EXCEPTION,
                    CREATE_NULL_POINTER_EXCEPTION, CREATE_OUT_OF_BOUNDS_EXCEPTION, CREATE_INTRINSIC_OUT_OF_BOUNDS_EXCEPTION, CREATE_CLASS_CAST_EXCEPTION, CREATE_ARRAY_STORE_EXCEPTION,
                    CREATE_INCOMPATIBLE_CLASS_CHANGE_ERROR,
                    CREATE_ILLEGAL_ARGUMENT_EXCEPTION, CREATE_NEGATIVE_ARRAY_SIZE_EXCEPTION,
                    CREATE_DIVISION_BY_ZERO_EXCEPTION, CREATE_INTEGER_OVERFLOW_EXCEPTION, CREATE_LONG_OVERFLOW_EXCEPTION, CREATE_ASSERTION_ERROR_NULLARY, CREATE_ASSERTION_ERROR_OBJECT,
                    CREATE_ILLEGAL_MONITOR_STATE_EXCEPTION,
                    THROW_NEW_NULL_POINTER_EXCEPTION, THROW_NEW_INTRINSIC_OUT_OF_BOUNDS_EXCEPTION, THROW_NEW_CLASS_CAST_EXCEPTION, THROW_NEW_ARRAY_STORE_EXCEPTION,
                    THROW_NEW_INCOMPATIBLE_CLASS_CHANGE_ERROR, THROW_NEW_ARITHMETIC_EXCEPTION,
                    THROW_NEW_OUT_OF_BOUNDS_EXCEPTION_WITH_ARGS, THROW_NEW_CLASS_CAST_EXCEPTION_WITH_ARGS, THROW_NEW_ARRAY_STORE_EXCEPTION_WITH_ARGS, THROW_NEW_ILLEGAL_ARGUMENT_EXCEPTION_WITH_ARGS,
                    THROW_NEW_NEGATIVE_ARRAY_SIZE_EXCEPTION, THROW_NEW_DIVISION_BY_ZERO_EXCEPTION, THROW_NEW_INTEGER_OVERFLOW_EXCEPTION, THROW_NEW_LONG_OVERFLOW_EXCEPTION,
                    THROW_NEW_ASSERTION_ERROR_NULLARY, THROW_NEW_ASSERTION_ERROR_OBJECT, THROW_NEW_ILLEGAL_MONITOR_STATE_EXCEPTION_WITH_ARGS,
                    GET_CACHED_NULL_POINTER_EXCEPTION, GET_CACHED_OUT_OF_BOUNDS_EXCEPTION, GET_CACHED_CLASS_CAST_EXCEPTION, GET_CACHED_ARRAY_STORE_EXCEPTION,
                    GET_CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR, GET_CACHED_ILLEGAL_ARGUMENT_EXCEPTION,
                    GET_CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION, GET_CACHED_ARITHMETIC_EXCEPTION, GET_CACHED_ASSERTION_ERROR, GET_CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION,
                    THROW_CACHED_NULL_POINTER_EXCEPTION, THROW_CACHED_OUT_OF_BOUNDS_EXCEPTION, THROW_CACHED_CLASS_CAST_EXCEPTION, THROW_CACHED_ARRAY_STORE_EXCEPTION,
                    THROW_CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR,
                    THROW_CACHED_ILLEGAL_ARGUMENT_EXCEPTION, THROW_CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION, THROW_CACHED_ARITHMETIC_EXCEPTION, THROW_CACHED_ASSERTION_ERROR,
                    THROW_CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION,
                    CREATE_OPT_NULL_POINTER_EXCEPTION, CREATE_OPT_OUT_OF_BOUNDS_EXCEPTION, CREATE_OPT_CLASS_CAST_EXCEPTION, CREATE_OPT_ARRAY_STORE_EXCEPTION,
                    CREATE_OPT_INCOMPATIBLE_CLASS_CHANGE_ERROR,
                    THROW_OPT_NULL_POINTER_EXCEPTION, THROW_OPT_OUT_OF_BOUNDS_EXCEPTION, THROW_OPT_CLASS_CAST_EXCEPTION, THROW_OPT_ARRAY_STORE_EXCEPTION, THROW_OPT_INCOMPATIBLE_CLASS_CHANGE_ERROR
    };
}
