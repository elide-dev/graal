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

import static org.junit.Assert.assertSame;

import java.lang.reflect.Field;

import org.junit.Test;

import com.oracle.svm.guest.staging.SubstrateGuestOptions;

/**
 * {@code ShenandoahOptions.getOptionFields} passes {@code UnlockDiagnosticVMOptions} to the native
 * collector by looking the field up by its name, not by the option key's name, which is only set
 * once the key's descriptors are loaded (elide-dev/graal#257). Fails if the field is renamed.
 */
public class ShenandoahOptionFieldsTest {
    @Test
    public void unlockDiagnosticVMOptionsFieldName() throws ReflectiveOperationException {
        Field field = SubstrateGuestOptions.class.getDeclaredField("UnlockDiagnosticVMOptions");
        field.setAccessible(true);
        assertSame(SubstrateGuestOptions.UnlockDiagnosticVMOptions, field.get(null));
    }
}
