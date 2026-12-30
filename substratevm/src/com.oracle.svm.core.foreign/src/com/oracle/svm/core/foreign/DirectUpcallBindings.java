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
package com.oracle.svm.core.foreign;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.UnaryOperator;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * Build-time operations on method handles in the VM that owns the callback. The low-level stub
 * keeps the native signature. A bound instance method needs an extra receiver address in the
 * high-level stub only.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class DirectUpcallBindings {
    private DirectUpcallBindings() {
    }

    public static FunctionDescriptor withReceiverLayout(FunctionDescriptor descriptor) {
        return descriptor.insertArgumentLayouts(0, ValueLayout.JAVA_LONG);
    }

    public static MethodHandle withReceiver(MethodHandle target) throws ReflectiveOperationException {
        MethodHandle objectFromAddress = MethodHandles.lookup().findStatic(SubstrateForeignUtil.class, "objectFromAddress", MethodType.methodType(Object.class, long.class));
        MethodHandle cast = MethodHandles.explicitCastArguments(objectFromAddress, objectFromAddress.type().changeReturnType(target.type().parameterType(0)));
        return MethodHandles.filterArguments(target, 0, cast);
    }

    public static MethodHandle bind(UnaryOperator<MethodHandle> bindingsMaker, MethodHandle target) {
        MethodHandle bindings = bindingsMaker.apply(target);
        return MethodHandles.insertArguments(MethodHandles.exactInvoker(bindings.type()), 0, bindings);
    }
}
