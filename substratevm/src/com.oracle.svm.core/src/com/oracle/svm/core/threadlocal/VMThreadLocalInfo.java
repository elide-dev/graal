/*
 * Copyright (c) 2015, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.threadlocal;

import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import java.util.function.IntSupplier;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.WordBase;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBoolean;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalByte;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBytes;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalChar;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalInt;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalLong;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalShort;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.guest.staging.core.threadlocal.VMThreadLocalTable;

import jdk.vm.ci.meta.JavaKind;

/**
 * Stores additional information about a {@link FastThreadLocal} that is not part of the public API,
 * but needed for compilation.
 */
public class VMThreadLocalInfo extends VMThreadLocalTable.Entry {

    @SuppressWarnings("unchecked")    //
    public static final Class<? extends FastThreadLocal>[] THREAD_LOCAL_CLASSES = (Class<? extends FastThreadLocal>[]) new Class<?>[]{FastThreadLocalBoolean.class, FastThreadLocalByte.class,
                    FastThreadLocalShort.class, FastThreadLocalChar.class, FastThreadLocalInt.class, FastThreadLocalLong.class, FastThreadLocalWord.class, FastThreadLocalObject.class};

    @Platforms(Platform.HOSTED_ONLY.class)
    public static Class<?> getValueClass(Class<? extends FastThreadLocal> threadLocalClass) {
        if (threadLocalClass == FastThreadLocalBoolean.class) {
            return boolean.class;
        } else if (threadLocalClass == FastThreadLocalByte.class) {
            return byte.class;
        } else if (threadLocalClass == FastThreadLocalShort.class) {
            return short.class;
        } else if (threadLocalClass == FastThreadLocalChar.class) {
            return char.class;
        } else if (threadLocalClass == FastThreadLocalInt.class) {
            return int.class;
        } else if (threadLocalClass == FastThreadLocalLong.class) {
            return long.class;
        } else if (threadLocalClass == FastThreadLocalWord.class) {
            return WordBase.class;
        } else if (threadLocalClass == FastThreadLocalObject.class) {
            return Object.class;
        } else {
            throw shouldNotReachHereUnexpectedInput(threadLocalClass); // ExcludeFromJacocoGeneratedReport
        }
    }

    public final IntSupplier sizeSupplier;
    public final boolean isObject;
    public final JavaKind storageKind;
    public final Class<?> valueClass;
    public final int maxOffset;
    public final boolean allowFloatingReads;

    @Platforms(Platform.HOSTED_ONLY.class)
    public VMThreadLocalInfo(FastThreadLocal threadLocal) {
        this(threadLocal, threadLocal.getMaxOffset(), threadLocal.getAllowFloatingReads(),
                        threadLocal instanceof FastThreadLocalBytes<?> bytes ? bytes.getSizeSupplier() : null,
                        threadLocal instanceof FastThreadLocalObject<?> object ? object.getValueClass() : null);
    }

    /** A shared snippet key retains its location identity even when its layout comes from a guest. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public VMThreadLocalInfo(FastThreadLocal threadLocal, int maxOffset, boolean allowFloatingReads, IntSupplier sizeSupplier, Class<?> valueClass) {
        super(threadLocal);
        this.maxOffset = maxOffset;
        this.allowFloatingReads = allowFloatingReads;
        this.sizeSupplier = sizeSupplier;
        this.valueClass = valueClass;
        isObject = threadLocalClass == FastThreadLocalObject.class;
        storageKind = getStorageKind(threadLocalClass);
    }

    /** A guest-only key has no builder Class for its value. The load plugin resolves its stamp. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public VMThreadLocalInfo(Class<? extends FastThreadLocal> threadLocalClass, String name, int maxOffset, boolean allowFloatingReads, IntSupplier sizeSupplier) {
        super(threadLocalClass, name);
        this.maxOffset = maxOffset;
        this.allowFloatingReads = allowFloatingReads;
        this.sizeSupplier = sizeSupplier;
        valueClass = null;
        isObject = threadLocalClass == FastThreadLocalObject.class;
        storageKind = getStorageKind(threadLocalClass);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static JavaKind getStorageKind(Class<? extends FastThreadLocal> threadLocalClass) {
        if (threadLocalClass == FastThreadLocalBoolean.class) {
            return JavaKind.Boolean;
        } else if (threadLocalClass == FastThreadLocalByte.class) {
            return JavaKind.Byte;
        } else if (threadLocalClass == FastThreadLocalShort.class) {
            return JavaKind.Short;
        } else if (threadLocalClass == FastThreadLocalChar.class) {
            return JavaKind.Char;
        } else if (threadLocalClass == FastThreadLocalInt.class) {
            return JavaKind.Int;
        } else if (threadLocalClass == FastThreadLocalLong.class) {
            return JavaKind.Long;
        } else if (threadLocalClass == FastThreadLocalWord.class) {
            return SubstrateTarget.getWordKind();
        } else if (threadLocalClass == FastThreadLocalObject.class) {
            return JavaKind.Object;
        } else if (threadLocalClass == FastThreadLocalBytes.class) {
            return null;
        } else {
            throw shouldNotReachHereUnexpectedInput(threadLocalClass); // ExcludeFromJacocoGeneratedReport
        }
    }

    @Override
    public String toString() {
        return name + "@" + offset;
    }
}
