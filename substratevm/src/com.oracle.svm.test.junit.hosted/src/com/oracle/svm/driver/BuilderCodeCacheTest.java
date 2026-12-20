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
package com.oracle.svm.driver;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

public class BuilderCodeCacheTest {
    @Test
    public void reserveOnceWithoutChangingTheHeap() {
        var args = new ArrayList<>(List.of("-Xmx8g", "-XX:+UseParallelGC"));
        NativeImage.configureBuilderCodeCache(args, Map.of("LANG", "C"));
        NativeImage.configureBuilderCodeCache(args, Map.of());
        assertEquals(List.of("-Xmx8g", "-XX:+UseParallelGC", "-XX:ReservedCodeCacheSize=1g"), args);
    }

    @Test
    public void respectUserSettings() {
        for (String option : List.of("-XX:ReservedCodeCacheSize=384m", "-XX:InitialCodeCacheSize=8m", "-XX:NonNMethodCodeHeapSize=16m",
                        "-XX:ProfiledCodeHeapSize=64m", "-XX:NonProfiledCodeHeapSize=128m", "-XX:+SegmentedCodeCache", "-XX:-SegmentedCodeCache",
                        "-XX:VMOptionsFile=file", "-XX:Flags=file", "-XX:CompilationMode=quick-only", "-XX:CompileThresholdScaling=0",
                        "-Xint", "-XX:-UseCompiler", "-XX:-TieredCompilation", "-XX:TieredStopAtLevel=1")) {
            var args = new ArrayList<>(List.of("-Xmx2g", option));
            NativeImage.configureBuilderCodeCache(args, Map.of());
            assertEquals(List.of("-Xmx2g", option), args);
        }
    }

    @Test
    public void respectForwardedVmOptions() {
        for (String variable : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            var args = new ArrayList<>(List.of("-Xmx2g"));
            NativeImage.configureBuilderCodeCache(args, Map.of(variable, "-XX:ReservedCodeCacheSize=384m"));
            assertEquals(List.of("-Xmx2g"), args);
        }
    }
}
