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
package com.oracle.svm.hosted;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.staging.core.c.enums.CEnumArrayLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumMapLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumNoLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumRuntimeData;

public class CEnumRuntimeDataTest {
    private enum Value {
        FIRST,
        SECOND,
        ALIAS
    }

    @Test
    public void denseValuesIncludeOnlySelectedReverseMappings() {
        CEnumRuntimeData data = CEnumRuntimeData.create(new long[]{-3, 1, 1}, 1, false, new Value[]{Value.SECOND, Value.FIRST});
        Assert.assertTrue(data instanceof CEnumArrayLookup);
        Assert.assertSame(Value.FIRST, data.longToEnum(0xfd));
        Assert.assertSame(Value.SECOND, data.longToEnum(1));
        Assert.assertEquals(1, data.enumToInt(Value.ALIAS));
        Assert.assertEquals(0xfd, data.enumToChar(Value.FIRST));
        Assert.assertNull(data.longToEnum(-4));
        Assert.assertNull(data.longToEnum(0));
        Assert.assertNull(data.longToEnum(2));
    }

    @Test
    public void sparseRangeDoesNotOverflow() {
        CEnumRuntimeData data = CEnumRuntimeData.create(new long[]{Long.MAX_VALUE, Long.MIN_VALUE, 0}, Long.BYTES, false, Value.values());
        Assert.assertTrue(data instanceof CEnumMapLookup);
        Assert.assertSame(Value.FIRST, data.longToEnum(Long.MAX_VALUE));
        Assert.assertSame(Value.SECOND, data.longToEnum(Long.MIN_VALUE));
        Assert.assertSame(Value.ALIAS, data.longToEnum(0));
        Assert.assertNull(data.longToEnum(-1));
    }

    @Test
    public void unsignedValuesAreTruncatedAndZeroExtended() {
        CEnumRuntimeData data = CEnumRuntimeData.create(new long[]{255, 10, 20}, 1, true, Value.values());
        Assert.assertSame(Value.FIRST, data.longToEnum(-1));
        Assert.assertSame(Value.SECOND, data.longToEnum(266));
        Assert.assertEquals(255, data.enumToUnsignedWord(Value.FIRST).rawValue());
        CEnumRuntimeData forwardOnly = CEnumRuntimeData.create(new long[]{-1, 10, 20}, 1, false, new Value[0]);
        Assert.assertTrue(forwardOnly instanceof CEnumNoLookup);
        Assert.assertEquals(-1, forwardOnly.enumToLong(Value.FIRST));
        Assert.assertEquals(255, forwardOnly.enumToUnsignedWord(Value.FIRST).rawValue());
    }
}
