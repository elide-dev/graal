/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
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
package jdk.graal.compiler.core.common.test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import jdk.graal.compiler.core.common.util.FrequencyEncoder;

public class FrequencyEncoderTest {
    @Test
    public void explicitOrderIgnoresCountsAndKeepsNullFirst() {
        String[] values = {"beta", "alpha", "zulu", null, "zulu", ""};
        for (boolean reverse : new boolean[]{false, true}) {
            FrequencyEncoder<String> encoder = FrequencyEncoder.createEqualityEncoder();
            for (int i = 0; i < values.length; i++) {
                encoder.addObject(values[reverse ? values.length - 1 - i : i]);
            }
            if (reverse) {
                encoder.addObject("beta");
                encoder.addObject("beta");
            }
            String[] sorted = encoder.encodeAll(new String[encoder.getLength()], String::compareTo);
            assertArrayEquals(new String[]{null, "", "alpha", "beta", "zulu"}, sorted);
            for (int i = 0; i < sorted.length; i++) {
                assertEquals(i, encoder.getIndex(sorted[i]));
            }
        }
    }

    @Test
    public void defaultRanksByFrequencyThenInsertionOrder() {
        FrequencyEncoder<String> encoder = FrequencyEncoder.createEqualityEncoder();
        encoder.addObject("beta");
        encoder.addObject("alpha");
        encoder.addObject("zulu");
        encoder.addObject("zulu");
        assertArrayEquals(new String[]{"zulu", "beta", "alpha"}, encoder.encodeAll(new String[3]));
    }
}
