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
package com.oracle.svm.configure.config;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import com.oracle.svm.configure.UnresolvedAccessCondition;

import jdk.graal.compiler.util.json.JsonWriter;

/**
 * Shared JSON format for configured stubs and missing-registration diagnostics. Runtime link
 * requests can print a registration without loading the hosted configuration parser.
 */
public final class ForeignConfigurationWriter {
    private ForeignConfigurationWriter() {
    }

    static void printDescriptor(JsonWriter writer, String returnType, List<String> parameterTypes) throws IOException {
        writer.appendKeyValue("returnType", returnType).appendSeparator()
                        .quote("parameterTypes").appendFieldSeparator().print(parameterTypes);
    }

    public static void printStub(JsonWriter writer, UnresolvedAccessCondition condition, String returnType, List<String> parameterTypes, Map<String, Object> linkerOptions) throws IOException {
        writer.appendObjectStart();
        AccessConditionPrintable.printConditionAttribute(condition, writer, true);
        printDescriptor(writer, returnType, parameterTypes);
        if (!linkerOptions.isEmpty()) {
            writer.appendSeparator().quote("options").appendFieldSeparator().print(linkerOptions);
        }
        writer.appendObjectEnd();
    }
}
