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
import static org.junit.Assert.assertNotNull;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;

import org.junit.Test;

import com.oracle.graal.pointsto.standalone.test.classes.AnalysisEntryPointsFileCase;
import com.oracle.graal.pointsto.standalone.test.classes.SmallReachabilityCase;

import jdk.vm.ci.meta.MetaAccessProvider;

public class StandaloneMethodParametersTest extends StandaloneAnalysisTest {

    @Test
    public void testMethodParameters() throws NoSuchMethodException {
        // javac omits MethodParameters for lambda bodies even when invoked with -parameters.
        var lambda = Arrays.stream(SmallReachabilityCase.class.getDeclaredMethods())
                        .filter(method -> method.isSynthetic() && method.getParameterCount() == 2)
                        .filter(method -> Arrays.stream(method.getParameters()).noneMatch(Parameter::isNamePresent))
                        .findFirst().orElseThrow(() -> new AssertionError("Expected a lambda body without parameter names"));

        var metaAccess = createAnalysis(SmallReachabilityCase.class).getMetaAccess();
        assertParameters(metaAccess, lambda);
        assertParameters(metaAccess, AnalysisEntryPointsFileCase.class.getDeclaredMethod("bar", String.class, int.class));
        assertParameters(metaAccess, AnalysisEntryPointsFileCase.class.getDeclaredMethod("foo1"));
    }

    private static void assertParameters(MetaAccessProvider metaAccess, Method method) {
        var expected = method.getParameters();
        var actual = metaAccess.lookupJavaMethod(method).getParameters();
        assertNotNull(actual);
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i].getType().descriptorString(), actual[i].getType().getName());
            assertEquals(expected[i].isNamePresent(), actual[i].isNamePresent());
            assertEquals(expected[i].getName(), actual[i].getName());
            assertEquals(expected[i].getModifiers(), actual[i].getModifiers());
        }
    }
}
