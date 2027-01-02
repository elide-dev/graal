/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Field;
import java.util.stream.IntStream;

import org.junit.Test;

import com.oracle.svm.shared.util.ReflectionUtil;

public class HostedStringDeduplicationTest {
    @Test
    public void shareCanonicalStorageInEitherOrder() throws IllegalAccessException {
        Field value = ReflectionUtil.lookupField(String.class, "value");
        for (String literal : new String[]{"metadata-field", "metadata-\u03bb"}) {
            for (boolean literalFirst : new boolean[]{true, false}) {
                HostedStringDeduplication table = new HostedStringDeduplication();
                String separate = new String(literal.toCharArray());
                assertNotSame(value.get(literal), value.get(separate));
                String result = table.deduplicate(literalFirst ? literal : separate, true);
                assertEquals(literal, result);
                assertNotSame(literal, result);
                assertSame(value.get(literal), value.get(result));
                assertSame(result, table.deduplicate(separate, false));
                assertSame(result, table.deduplicate(literal, true));
                assertSame(literal, table.deduplicate(literal, false));
            }
        }
    }

    @Test
    public void concurrentCopiesStayNonInterned() {
        HostedStringDeduplication table = new HostedStringDeduplication();
        assertNull(table.deduplicate(null, true));
        String text = "runtime-field-" + System.nanoTime();
        String[] copies = IntStream.range(0, 128).parallel().mapToObj(i -> table.deduplicate(new String(text.toCharArray()), true)).toArray(String[]::new);
        assertFalse(HostedStringDeduplication.isInternedString(text));
        assertFalse(HostedStringDeduplication.isInternedString(copies[0]));
        for (String copy : copies) {
            assertSame(copies[0], copy);
        }
    }
}
