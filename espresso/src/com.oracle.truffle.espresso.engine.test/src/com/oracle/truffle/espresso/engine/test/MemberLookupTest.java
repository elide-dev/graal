/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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
package com.oracle.truffle.espresso.engine.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.junit.Test;

public class MemberLookupTest {
    @Test
    public void externalInterfaceHierarchy() {
        try (Context context = Context.newBuilder("java").allowExperimentalOptions(true).allowIO(IOAccess.ALL).allowCreateThread(true) //
                        .option("java.JavaHome", System.getProperty("java.home")) //
                        .option("java.ExposeJVMCIHelper", "true").build()) {
            Value bindings = context.getBindings("java");
            Value helper = bindings.getMember("<JVMCI_HELPER>");
            Value object = bindings.getMember("java.lang.Object");
            assertTrue(helper.invokeMember("getTransitiveInterfaces", object).isNull());
            Value source = bindings.getMember("java.util.ArrayList");
            Value interfaces = helper.invokeMember("getTransitiveInterfaces", source);
            Set<Value> hierarchy = new HashSet<>();
            for (long i = 0; i < interfaces.getArraySize(); i++) {
                assertTrue(hierarchy.add(interfaces.getArrayElement(i)));
            }
            // Include indirect, directly implemented and unrelated interfaces.
            for (String name : new String[]{"java.lang.Iterable", "java.util.Collection", "java.util.List", "java.util.RandomAccess", "java.util.Set"}) {
                Value target = bindings.getMember(name);
                assertEquals(helper.invokeMember("isAssignableFrom", target, source).asBoolean(), hierarchy.contains(target));
            }
        }
    }

    @Test
    public void memberLookupAfterMiss() {
        try (Context context = Context.newBuilder("java").allowExperimentalOptions(true).allowIO(IOAccess.ALL).allowCreateThread(true) //
                        .option("java.JavaHome", System.getProperty("java.home")) //
                        .build()) {
            Value bindings = context.getBindings("java");
            Value integer = bindings.getMember("java.lang.Integer");
            Value builder = bindings.getMember("java.lang.StringBuilder").newInstance();
            Value array = bindings.getMember("java.util.ArrayList").newInstance().invokeMember("toArray");

            // Exercise both the initial specialization and the installed fallback.
            for (int i = 0; i < 2; i++) {
                assertNull(integer.getMember("missing"));
                assertNull(builder.getMember("missing"));
                assertNull(array.getMember("missing"));

                Value mirror = integer.getMember("class");
                assertEquals("java.lang.Integer", mirror.invokeMember("getName").asString());
                assertEquals(Integer.MAX_VALUE, mirror.getMember("static").getMember("MAX_VALUE").asInt());
                assertEquals(41, integer.invokeMember("parseInt", "41").asInt());
                assertThrows(IllegalArgumentException.class, () -> builder.invokeMember("length", 1));
                assertEquals(0, builder.invokeMember("length").asInt());
                assertTrue(array.invokeMember("equals", array).asBoolean());
            }
        }
    }
}
