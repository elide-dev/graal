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
package com.oracle.svm.hosted.methodhandles;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.core.test.GraalCompilerTest;
import jdk.vm.ci.meta.ResolvedJavaType;

public class HiddenHelperRenamingSubstitutionProcessorTest extends GraalCompilerTest {
    @Test
    public void helpersWithoutLinkedSitesUseStructureAndPreserveDuplicates() throws IllegalAccessException {
        ResolvedJavaType first = hiddenHelper("one");
        ResolvedJavaType duplicate = hiddenHelper("one");
        ResolvedJavaType second = hiddenHelper("two");
        var processor = new HiddenHelperRenamingSubstitutionProcessor();
        var otherBuild = new HiddenHelperRenamingSubstitutionProcessor();
        ResolvedJavaType renamed = processor.lookup(first);
        Assert.assertNotEquals(first.getName(), renamed.getName());
        Assert.assertSame(renamed, processor.lookup(first));
        Assert.assertSame(renamed, processor.lookup(renamed));
        Assert.assertNotEquals(renamed.getName(), processor.lookup(second).getName());
        Assert.assertEquals(renamed.getName(), otherBuild.lookup(duplicate).getName());
        Assert.assertNotEquals(renamed.getName(), processor.lookup(duplicate).getName());
    }

    private ResolvedJavaType hiddenHelper(String label) throws IllegalAccessException {
        // No such owner exists. The two classes differ only in the constant loaded by ldc.
        ClassDesc desc = ClassDesc.of("com.oracle.svm.hosted.methodhandles.MissingOwner$$TypeSwitch");
        byte[] bytes = ClassFile.of().build(desc, builder -> builder.withMethodBody("typeSwitch", MethodTypeDesc.of(ConstantDescs.CD_String),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.ldc(label).areturn()));
        Class<?> helper = MethodHandles.lookup().defineHiddenClass(bytes, false).lookupClass();
        return getMetaAccess().lookupJavaType(helper);
    }
}
