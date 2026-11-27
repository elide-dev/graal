/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright Amazon.com Inc. or its affiliates. All Rights Reserved.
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
package com.oracle.svm.test.gc;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.NativeImageBuildArgs;

/**
 * Regression test for an image build failure in the Shenandoah load-reference barrier, which
 * rewrote the memory edge of an access that a compressed reference replaced. It only shows with
 * {@code -Ob}, where synchronized JDK methods (e.g. of {@link Collections#synchronizedMap}) fail to
 * compile.
 * Plain {@code mx native-unittest} skips tests annotated with {@code NativeImageBuildArgs}. To
 * execute them run one of {@code mx native-unittest [com.oracle.svm.test.gc | --all | --custom-only]}.
 */
@NativeImageBuildArgs("-Ob")
public class LoadBarrierCompilationTest {
    @Test
    public void quickBuildCompilesJDKMethods() {
        Map<String, String> map = Collections.synchronizedMap(new HashMap<>());
        map.put("name", "value");
        Assert.assertEquals("{name=value}", map.toString());
    }
}
