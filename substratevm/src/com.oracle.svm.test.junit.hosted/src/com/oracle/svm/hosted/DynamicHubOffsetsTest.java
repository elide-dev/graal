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

import java.lang.reflect.Modifier;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;

public class DynamicHubOffsetsTest {
    @Test
    public void mirrorsEveryTargetOffset() throws ReflectiveOperationException {
        var offsets = new DynamicHubOffsets();
        int nextOffset = 8;
        // Discover the fields independently so new hub offsets must be handled by the setter.
        for (var field : DynamicHubOffsets.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != int.class) {
                continue;
            }
            String name = field.getName();
            Assert.assertTrue(name, name.endsWith("Offset"));
            String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            offsets.setHubOffset(name.substring(0, name.length() - "Offset".length()), nextOffset);
            Assert.assertEquals(name, nextOffset, DynamicHubOffsets.class.getMethod(getter).invoke(offsets));
            nextOffset += 8;
        }
        Assert.assertTrue(nextOffset > 8);
        offsets.setCompanionOffsets(nextOffset, nextOffset + 8);
        Assert.assertEquals(nextOffset, offsets.getCompanionAdditionalFlagsOffset());
        Assert.assertEquals(nextOffset + 8, offsets.getCompanionExtensionOffset());
    }
}
