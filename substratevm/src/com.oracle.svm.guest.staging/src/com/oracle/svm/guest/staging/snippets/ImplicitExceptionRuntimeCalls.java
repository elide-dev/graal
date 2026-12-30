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
package com.oracle.svm.guest.staging.snippets;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import java.lang.reflect.GenericSignatureFormatError;

import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.guest.staging.core.code.FactoryMethodMarker;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalInt;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.guest.staging.util.PreallocatedExceptions;
import com.oracle.svm.shared.Uninterruptible;

/**
 * This class contains support methods to throw implicit exceptions according to the specification
 * of Java bytecode.
 *
 * All methods in this class are an implementation detail that should not be observable by users,
 * therefore these methods are filtered in exception stack traces.
 *
 * All methods that retrieve or throw a cached exception are marked as {@link Uninterruptible}
 * because they must not throw a StackOverflowError if they are invoked from interruptible code.
 */
@InternalVMMethod
@FactoryMethodMarker
public final class ImplicitExceptionRuntimeCalls {
    private ImplicitExceptionRuntimeCalls() {
    }

    public static final String NO_STACK_MSG = PreallocatedExceptions.NO_STACK_MSG;

    public static final NullPointerException CACHED_NULL_POINTER_EXCEPTION = PreallocatedExceptions.createNullPointerException(NO_STACK_MSG);
    public static final ArrayIndexOutOfBoundsException CACHED_OUT_OF_BOUNDS_EXCEPTION = PreallocatedExceptions.createArrayIndexOutOfBoundsException(NO_STACK_MSG);
    public static final ClassCastException CACHED_CLASS_CAST_EXCEPTION = PreallocatedExceptions.createClassCastException(NO_STACK_MSG);
    public static final ArrayStoreException CACHED_ARRAY_STORE_EXCEPTION = PreallocatedExceptions.createArrayStoreException(NO_STACK_MSG);
    public static final IncompatibleClassChangeError CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR = PreallocatedExceptions.createIncompatibleClassChangeError(NO_STACK_MSG);
    public static final IllegalArgumentException CACHED_ILLEGAL_ARGUMENT_EXCEPTION = PreallocatedExceptions.createIllegalArgumentException(NO_STACK_MSG);
    public static final NegativeArraySizeException CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION = PreallocatedExceptions.createNegativeArraySizeException(NO_STACK_MSG);
    public static final ArithmeticException CACHED_ARITHMETIC_EXCEPTION = PreallocatedExceptions.createArithmeticException(NO_STACK_MSG);
    public static final AssertionError CACHED_ASSERTION_ERROR = PreallocatedExceptions.createAssertionError(NO_STACK_MSG);
    public static final StackOverflowError CACHED_STACK_OVERFLOW_ERROR = PreallocatedExceptions.createStackOverflowError(NO_STACK_MSG);
    public static final IllegalMonitorStateException CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION = PreallocatedExceptions.createIllegalMonitorStateException(NO_STACK_MSG);

    private static final FastThreadLocalInt implicitExceptionsAreFatal = FastThreadLocalFactory.createInt("ImplicitExceptions.implicitExceptionsAreFatal");

    /**
     * Switch the current thread into a mode where implicit exceptions such as NullPointerException
     * are fatal errors. This is useful to diagnose errors in code where such exceptions are fatal
     * anyway, but allocation is not possible so no exception stack trace can be filled in - for
     * example the GC.
     */
    public static void activateImplicitExceptionsAreFatal() {
        implicitExceptionsAreFatal.set(implicitExceptionsAreFatal.get() + 1);
    }

    /**
     * The reverse operation of {@link #activateImplicitExceptionsAreFatal()}.
     */
    public static void deactivateImplicitExceptionsAreFatal() {
        implicitExceptionsAreFatal.set(implicitExceptionsAreFatal.get() - 1);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void vmErrorIfImplicitExceptionsAreFatal(boolean cachedException) {
        GuestStagingDependencyBridge.singleton().checkImplicitException(cachedException, implicitExceptionsAreFatal.get() > 0);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static NullPointerException createNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new NullPointerException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayIndexOutOfBoundsException createIntrinsicOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArrayIndexOutOfBoundsException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayIndexOutOfBoundsException createOutOfBoundsException(int index, int length) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArrayIndexOutOfBoundsException("Index " + index + " out of bounds for length " + length);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ClassCastException createClassCastException(Object object, Object expectedClass) {
        assert object != null : "null can be cast to any type, so it cannot show up as a source of a ClassCastException";
        vmErrorIfImplicitExceptionsAreFatal(false);
        String expectedClassName;
        if (expectedClass instanceof Class) {
            expectedClassName = ((Class<?>) expectedClass).getTypeName();
        } else {
            expectedClassName = String.valueOf(expectedClass);
        }
        return new ClassCastException(object.getClass().getTypeName() + " cannot be cast to " + expectedClassName);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayStoreException createArrayStoreException(Object value) {
        assert value != null : "null can be stored into any array, so it cannot show up as a source of an ArrayStoreException";
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArrayStoreException(value.getClass().getTypeName());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IncompatibleClassChangeError createIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new IncompatibleClassChangeError();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalArgumentException createIllegalArgumentException(String message) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new IllegalArgumentException(message);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static NegativeArraySizeException createNegativeArraySizeException(int length) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new NegativeArraySizeException(String.valueOf(length));
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArithmeticException createDivisionByZeroException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArithmeticException("/ by zero");
    }

    // Checkstyle: allow inconsistent exceptions and errors

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArithmeticException createIntegerOverflowException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArithmeticException("integer overflow");
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArithmeticException createLongOverflowException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArithmeticException("long overflow");
    }

    // Checkstyle: disallow inconsistent exceptions and errors

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static AssertionError createAssertionErrorNullary() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new AssertionError();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static AssertionError createAssertionErrorObject(Object detailMessage) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new AssertionError(detailMessage);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalMonitorStateException createIllegalMonitorStateException(String message) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new IllegalMonitorStateException(message);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new NullPointerException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewIntrinsicOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayIndexOutOfBoundsException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewOutOfBoundsExceptionWithArgs(int index, int length) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayIndexOutOfBoundsException("Index " + index + " out of bounds for length " + length);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewClassCastException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ClassCastException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewClassCastExceptionWithArgs(Object object, Object expectedClass) {
        assert object != null : "null can be cast to any type, so it cannot show up as a source of a ClassCastException";
        vmErrorIfImplicitExceptionsAreFatal(false);
        String expectedClassName;
        if (expectedClass instanceof Class) {
            expectedClassName = ((Class<?>) expectedClass).getTypeName();
        } else {
            expectedClassName = String.valueOf(expectedClass);
        }
        throw new ClassCastException(object.getClass().getTypeName() + " cannot be cast to " + expectedClassName);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewArrayStoreException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayStoreException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewArrayStoreExceptionWithArgs(Object value) {
        assert value != null : "null can be stored into any array, so it cannot show up as a source of an ArrayStoreException";
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayStoreException(value.getClass().getTypeName());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new IncompatibleClassChangeError();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewIllegalArgumentExceptionWithArgs(String message) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new IllegalArgumentException(message);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewNegativeArraySizeException(int length) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new NegativeArraySizeException(String.valueOf(length));
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewArithmeticException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArithmeticException();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewDivisionByZeroException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArithmeticException("/ by zero");
    }

    // Checkstyle: allow inconsistent exceptions and errors

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewIntegerOverflowException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArithmeticException("integer overflow");
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewLongOverflowException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArithmeticException("long overflow");
    }

    // Checkstyle: disallow inconsistent exceptions and errors

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewAssertionErrorNullary() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new AssertionError();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewAssertionErrorObject(Object detailMessage) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new AssertionError(detailMessage);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwNewIllegalMonitorStateExceptionWithArgs(String message) {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new IllegalMonitorStateException(message);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static NullPointerException createOptNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new NullPointerException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayIndexOutOfBoundsException createOptOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArrayIndexOutOfBoundsException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ClassCastException createOptClassCastException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ClassCastException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayStoreException createOptArrayStoreException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new ArrayStoreException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IncompatibleClassChangeError createOptIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        return new IncompatibleClassChangeError(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwOptNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new NullPointerException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwOptOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayIndexOutOfBoundsException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwOptClassCastException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ClassCastException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwOptArrayStoreException() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new ArrayStoreException(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwOptIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(false);
        throw new IncompatibleClassChangeError(GuestStagingDependencyBridge.singleton().impreciseStackTraceMessage());
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static NullPointerException getCachedNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_NULL_POINTER_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayIndexOutOfBoundsException getCachedOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_OUT_OF_BOUNDS_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ClassCastException getCachedClassCastException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_CLASS_CAST_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArrayStoreException getCachedArrayStoreException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_ARRAY_STORE_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IncompatibleClassChangeError getCachedIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalArgumentException getCachedIllegalArgumentException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_ILLEGAL_ARGUMENT_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static NegativeArraySizeException getCachedNegativeArraySizeException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static ArithmeticException getCachedArithmeticException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_ARITHMETIC_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static AssertionError getCachedAssertionError() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_ASSERTION_ERROR;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static IllegalMonitorStateException getCachedIllegalMonitorStateException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        return CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedNullPointerException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_NULL_POINTER_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedOutOfBoundsException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_OUT_OF_BOUNDS_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedClassCastException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_CLASS_CAST_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedArrayStoreException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_ARRAY_STORE_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedIncompatibleClassChangeError() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_INCOMPATIBLE_CLASS_CHANGE_ERROR;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedIllegalArgumentException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_ILLEGAL_ARGUMENT_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedNegativeArraySizeException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_NEGATIVE_ARRAY_SIZE_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedArithmeticException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_ARITHMETIC_EXCEPTION;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedAssertionError() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_ASSERTION_ERROR;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    private static void throwCachedIllegalMonitorStateException() {
        vmErrorIfImplicitExceptionsAreFatal(true);
        throw CACHED_ILLEGAL_MONITOR_STATE_EXCEPTION;
    }

    // ReflectiveOperationException subclasses

    public static void throwClassNotFoundException(String message) throws ClassNotFoundException {
        throw new ClassNotFoundException(message);
    }

    public static void throwNoSuchFieldException(String message) throws NoSuchFieldException {
        throw new NoSuchFieldException(message);
    }

    public static void throwNoSuchMethodException(String message) throws NoSuchMethodException {
        throw new NoSuchMethodException(message);
    }

    // LinkageError subclasses

    public static void throwLinkageError(String message) throws LinkageError {
        throw new LinkageError(message);
    }

    public static void throwClassCircularityError(String message) throws ClassCircularityError {
        throw new ClassCircularityError(message);
    }

    public static void throwIncompatibleClassChangeError(String message) throws IncompatibleClassChangeError {
        throw new IncompatibleClassChangeError(message);
    }

    public static void throwNoSuchFieldError(String message) throws NoSuchFieldError {
        throw new NoSuchFieldError(message);
    }

    public static void throwInstantiationError(String message) throws InstantiationError {
        throw new InstantiationError(message);
    }

    public static void throwNoSuchMethodError(String message) throws NoSuchMethodError {
        throw new NoSuchMethodError(message);
    }

    public static void throwIllegalAccessError(String message) throws IllegalAccessError {
        throw new IllegalAccessError(message);
    }

    public static void throwAbstractMethodError(String message) throws AbstractMethodError {
        throw new AbstractMethodError(message);
    }

    public static void throwBootstrapMethodError(String message) throws BootstrapMethodError {
        throw new BootstrapMethodError(message);
    }

    public static void throwClassFormatError(String message) throws ClassFormatError {
        throw new ClassFormatError(message);
    }

    public static void throwGenericSignatureFormatError(String message) throws GenericSignatureFormatError {
        throw new GenericSignatureFormatError(message);
    }

    public static void throwUnsupportedClassVersionError(String message) throws UnsupportedClassVersionError {
        throw new UnsupportedClassVersionError(message);
    }

    public static void throwUnsatisfiedLinkError(String message) throws UnsatisfiedLinkError {
        throw new UnsatisfiedLinkError(message);
    }

    public static void throwNoClassDefFoundError(String message) throws NoClassDefFoundError {
        throw new NoClassDefFoundError(message);
    }

    public static void throwExceptionInInitializerError(String message) throws ExceptionInInitializerError {
        throw new ExceptionInInitializerError(message);
    }

    public static void throwVerifyError(String message) throws VerifyError {
        throw new VerifyError(message);
    }

    public static void throwVerifyError() throws VerifyError {
        throw new VerifyError();
    }

}
