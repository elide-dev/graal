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
package com.oracle.svm.test.junit.shared.localization;

import java.util.Locale;

import org.junit.Assert;
import org.junit.Test;

public class ConditionalSpecialCasingTest {
    @Test
    public void localeOverridesDefaultMapping() {
        Assert.assertEquals("i\u0307", "\u0130".toLowerCase(Locale.ROOT));
        for (String language : new String[]{"tr", "az"}) {
            Locale locale = Locale.forLanguageTag(language);
            Assert.assertEquals("i", "\u0130".toLowerCase(locale));
            Assert.assertEquals("\u0131", "I".toLowerCase(locale));
            Assert.assertEquals("i", "I\u0307".toLowerCase(locale));
            Assert.assertEquals("\u0130", "i".toUpperCase(locale));
        }
    }

    @Test
    public void conditionsRespectSurroundingCharacters() {
        Locale lithuanian = Locale.forLanguageTag("lt");
        Assert.assertEquals("i\u0307\u0301", "I\u0301".toLowerCase(lithuanian));
        Assert.assertEquals("I", "i\u0307".toUpperCase(lithuanian));
        Assert.assertEquals("a\u03c2", "A\u03a3".toLowerCase(Locale.ROOT));
        Assert.assertEquals("a\u03c3a", "A\u03a3A".toLowerCase(Locale.ROOT));
    }
}
