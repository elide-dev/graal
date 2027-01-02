/*
 * Copyright (c) 2018, 2018, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.c;

import java.util.EnumSet;
import java.util.Optional;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.PointerBase;

/**
 * Stores static information about a CGlobal. Build-specific information is stored in
 * {@code CGlobalDataInfo}. This separation of data is used to facilitate storing
 * {@link CGlobalDataImpl} within static fields.
 */
public final class CGlobalDataImpl<T extends PointerBase> extends CGlobalData<T> {

    /**
     * The name of the symbol to create for this data (or null to create no symbol), or if the other
     * fields are null, the name of the symbol to be referenced by this instance.
     */
    @Platforms(Platform.HOSTED_ONLY.class) //
    public final String symbolName;

    /**
     * When a CGlobal does not have a {@link #symbolName}, when building layered images,
     * {@link #computeCodeLocation} is used as a unique key.
     */
    @Platforms(Platform.HOSTED_ONLY.class) //
    public final StackWalker.StackFrame codeLocation;

    @Platforms(Platform.HOSTED_ONLY.class) //
    public final Supplier<byte[]> bytesSupplier;
    @Platforms(Platform.HOSTED_ONLY.class) //
    public final IntSupplier sizeSupplier;

    /**
     * Whether to defer the execution of {@link #bytesSupplier} right before writing. The size
     * returned by {@link #sizeSupplier} must be coherent with the data returned by
     * {@link #bytesSupplier}.
     */
    @Platforms(Platform.HOSTED_ONLY.class) //
    public final boolean deferred;

    public final boolean nonConstant;

    @Platforms(Platform.HOSTED_ONLY.class) //
    private final String registrationKey;

    private final int stableHash;

    @Platforms(Platform.HOSTED_ONLY.class) //
    public final boolean appLayerForwardReference;

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, Supplier<byte[]> bytesSupplier) {
        this(symbolName, bytesSupplier, null, false, false, false); // pre-existing data
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, Supplier<byte[]> bytesSupplier, IntSupplier sizeSupplier) {
        this(symbolName, bytesSupplier, sizeSupplier, false, true, false);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, Supplier<byte[]> bytesSupplier, boolean nonConstant, String label) {
        this(symbolName, bytesSupplier, null, nonConstant, false, false, label);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, IntSupplier sizeSupplier) {
        this(symbolName, null, sizeSupplier, false, false, false); // zero-initialized data
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName) {
        this(symbolName, null, null, false, false, false); // reference to symbol
    }

    /**
     * nonConstant parameter marks whether object have to be used as a compile-time constant. If
     * nonConstant is 'false', the symbolName should be known at compile time.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, boolean nonConstant) {
        this(symbolName, null, null, nonConstant, false, false);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    CGlobalDataImpl(String symbolName, boolean nonConstant, boolean appLayerForwardReference) {
        this(symbolName, null, null, nonConstant, false, appLayerForwardReference);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public boolean isSymbolReference() {
        return bytesSupplier == null && sizeSupplier == null;
    }

    /**
     * Create the builder's layout description for an isolated guest global. The suppliers read
     * the guest-owned value at layout or write time, just as they do in a shared VM.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static CGlobalDataImpl<?> forImageLayout(String symbolName, Supplier<byte[]> bytes, IntSupplier size, boolean nonConstant, boolean deferred, boolean forwardReference) {
        return new CGlobalDataImpl<>(symbolName, bytes, size, nonConstant, deferred, forwardReference);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private CGlobalDataImpl(String symbolName, Supplier<byte[]> bytesSupplier, IntSupplier sizeSupplier, boolean nonConstant, boolean deferred, boolean appLayerForwardReference) {
        this(symbolName, bytesSupplier, sizeSupplier, nonConstant, deferred, appLayerForwardReference, null);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private CGlobalDataImpl(String symbolName, Supplier<byte[]> bytesSupplier, IntSupplier sizeSupplier, boolean nonConstant, boolean deferred, boolean appLayerForwardReference, String label) {
        assert deferred && bytesSupplier != null && sizeSupplier != null ||
                        !deferred && !(bytesSupplier != null && sizeSupplier != null);
        this.symbolName = symbolName;
        this.bytesSupplier = bytesSupplier;
        this.sizeSupplier = sizeSupplier;
        this.nonConstant = nonConstant;
        this.deferred = deferred;
        this.appLayerForwardReference = appLayerForwardReference;
        /*
         * Note the uniqueness of code locations is checked in
         * CGlobalDataFeature#createCGlobalDataInfo.
         */
        this.codeLocation = this.symbolName == null ? computeCodeLocation() : null;
        this.registrationKey = label == null ? defaultKey() : defaultKey() + ":" + label;
        this.stableHash = registrationKey.hashCode();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public String registrationKey() {
        return registrationKey;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private String defaultKey() {
        if (symbolName != null) {
            return symbolName;
        }
        // Native builders without JFR omit stack-frame descriptors. Use the source line to
        // distinguish overloads there. The key only seeds the hash, never object equality.
        String signature = ImageInfo.inImageRuntimeCode() ? ":" + codeLocation.getLineNumber() : codeLocation.getDescriptor();
        return codeLocation.getClassName() + "." + codeLocation.getMethodName() + signature + "@" + codeLocation.getByteCodeIndex();
    }

    /* Keep reference equality even when multiple globals have the same registration key. */
    @Override
    public int hashCode() {
        return stableHash;
    }

    /**
     * A CGlobal's code location is defined to be the caller of the {@link CGlobalDataFactory} used
     * to create the instance.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static StackWalker.StackFrame computeCodeLocation() {
        var walker = StackWalker.getInstance(EnumSet.of(StackWalker.Option.RETAIN_CLASS_REFERENCE));
        return walker.walk((stackStream) -> {
            Optional<StackWalker.StackFrame> result = stackStream.filter(stackFrame -> {
                var declaringClass = stackFrame.getDeclaringClass();
                return declaringClass != CGlobalDataImpl.class && declaringClass != CGlobalDataFactory.class;
            }).findFirst();
            return result.get();
        });
    }
}
