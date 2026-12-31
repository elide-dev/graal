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
package com.oracle.svm.test.junit.nativeimage;

import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.constant.ConstantDescs.INIT_NAME;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.InvocationTargetException;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;

@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+RuntimeClassLoading",
})
public class RuntimeClassLoadingStackTraceTest {

    private static final class Loader extends ClassLoader {
        Loader() {
            super("trace-loader", RuntimeClassLoadingStackTraceTest.class.getClassLoader());
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    @Test
    public void testInterpretedTraceNamesMatchLiterals() throws ReflectiveOperationException {
        String className = "com.oracle.svm.test.generated.TraceNames";
        String methodName = "checkAnno";
        ClassDesc exception = ClassDesc.of("java.lang.RuntimeException");
        // Use the literal loaded by the interpreted ldc as the exception message, just as
        // javac's OverEager processor compares its method name against its own literal.
        byte[] bytes = ClassFile.of().build(ClassDesc.of(className), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody(methodName, MethodTypeDesc.of(CD_void), ACC_PUBLIC | ACC_STATIC, code -> code
                            .new_(exception).dup().ldc(methodName)
                            .invokespecial(exception, INIT_NAME, MethodTypeDesc.of(CD_void, CD_String))
                            .athrow());
        });
        Class<?> loaded = new Loader().define(bytes);
        var method = loaded.getMethod(methodName);
        InvocationTargetException thrown = Assert.assertThrows(InvocationTargetException.class, () -> method.invoke(null));
        Throwable cause = thrown.getCause();
        Assert.assertEquals(RuntimeException.class, cause.getClass());
        StackTraceElement top = cause.getStackTrace()[0];
        Assert.assertSame(methodName, cause.getMessage());
        Assert.assertSame(cause.getMessage(), top.getMethodName());
        Assert.assertSame(className, top.getClassName());
        Assert.assertEquals("trace-loader", top.getClassLoaderName());
    }
}
