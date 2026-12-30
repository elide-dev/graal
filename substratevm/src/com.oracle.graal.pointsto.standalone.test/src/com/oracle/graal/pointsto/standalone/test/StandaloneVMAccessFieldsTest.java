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

package com.oracle.graal.pointsto.standalone.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.oracle.graal.pointsto.standalone.test.classes.StandaloneVMAccessFieldsCase;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;

public class StandaloneVMAccessFieldsTest extends StandaloneAnalysisTest {
    @Test
    public void testNullFieldWrites() {
        createAnalysis(StandaloneVMAccessFieldsCase.class);
        GuestAccess guest = GuestAccess.get();
        var type = guest.lookupAppClassLoaderType(StandaloneVMAccessFieldsCase.class.getName());
        JavaConstant receiver = JVMCIReflectionUtil.newInstance(type);

        var data = JVMCIReflectionUtil.getUniqueDeclaredField(type, "data");
        var originalData = JVMCIReflectionUtil.readInstanceField(receiver, type, "data");
        assertFalse(originalData.isNull());
        guest.writeField(data, receiver, JavaConstant.NULL_POINTER);
        assertTrue(JVMCIReflectionUtil.readInstanceField(receiver, type, "data").isNull());
        guest.writeField(data, receiver, originalData);
        assertEquals(originalData, JVMCIReflectionUtil.readInstanceField(receiver, type, "data"));

        var shared = JVMCIReflectionUtil.getUniqueDeclaredField(type, "shared");
        var originalShared = JVMCIReflectionUtil.readStaticField(type, "shared");
        assertFalse(originalShared.isNull());
        guest.writeField(shared, null, JavaConstant.NULL_POINTER);
        try {
            assertTrue(JVMCIReflectionUtil.readStaticField(type, "shared").isNull());
        } finally {
            guest.writeField(shared, null, originalShared);
        }
        assertEquals(originalShared, JVMCIReflectionUtil.readStaticField(type, "shared"));

        var count = JVMCIReflectionUtil.getUniqueDeclaredField(type, "count");
        assertThrows(IllegalArgumentException.class, () -> guest.writeField(count, receiver, JavaConstant.NULL_POINTER));
        assertEquals(123, JVMCIReflectionUtil.readInstanceField(receiver, type, "count").asInt());
    }
}
