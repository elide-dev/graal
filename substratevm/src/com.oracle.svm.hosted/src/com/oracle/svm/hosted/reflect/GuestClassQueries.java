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
package com.oracle.svm.hosted.reflect;

import java.io.Serial;
import java.util.Arrays;

import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.TypeResult;

import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Metadata queries that depend on the JDK's reflection semantics, including member filtering,
 * covariant returns and the resolution of signature types. Execute the query in the VM owning
 * the class and expose only resolved elements to the configuration parsers.
 */
public final class GuestClassQueries {
    private GuestClassQueries() {
    }

    /** Retain the guest exception for encoding while using the normal linkage-error policy. */
    public static final class GuestLinkageError extends LinkageError {
        @Serial private static final long serialVersionUID = 1L;
        private final transient JavaConstant exception;

        private GuestLinkageError(JavaConstant exception, InvocationException cause) {
            super(cause.getMessage(), cause);
            this.exception = exception;
        }

        static LinkageError fromInvocation(InvocationException e) {
            if (e.getCause() instanceof LinkageError error) {
                return error;
            }
            JavaConstant exception = e.getExceptionObject();
            if (exception != null && GuestAccess.get().lookupType(LinkageError.class).isInstance(exception)) {
                return new GuestLinkageError(exception, e);
            }
            throw e;
        }

        public JavaConstant getException() {
            return exception;
        }
    }

    public static TypeResult<ResolvedJavaType> typeForName(String name) {
        try {
            ResolvedJavaType type = GuestAccess.get().lookupAppClassLoaderTypeForMetadata(name);
            return type == null ? TypeResult.forException(name, new ClassNotFoundException(name)) : TypeResult.forType(name, type);
        } catch (InvocationException e) {
            return TypeResult.forException(name, GuestLinkageError.fromInvocation(e));
        } catch (LinkageError e) {
            return TypeResult.forException(name, e);
        }
    }

    public static JavaConstant mirrors(ResolvedJavaType... types) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant[] mirrors = Arrays.stream(types).map(type -> JVMCIReflectionUtil.asReflectionConstant(guest, type)).toArray(JavaConstant[]::new);
        return guest.asArrayConstant(guest.elements.java_lang_Class, mirrors);
    }

    static JavaConstant query(ResolvedJavaType type, String name) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant mirror = JVMCIReflectionUtil.asReflectionConstant(guest, type);
        if (mirror == null || mirror.isNull()) {
            return JavaConstant.NULL_POINTER;
        }
        try {
            return guest.invoke(guest.lookupMethod(guest.elements.java_lang_Class, name), mirror);
        } catch (InvocationException e) {
            throw GuestLinkageError.fromInvocation(e);
        }
    }

    public static ResolvedJavaType[] classes(ResolvedJavaType type, boolean declaredOnly) {
        return GuestAccess.get().asResolvedJavaTypes(query(type, declaredOnly ? "getDeclaredClasses" : "getClasses"));
    }

    public static ResolvedJavaField[] fields(ResolvedJavaType type, boolean declaredOnly) {
        return GuestAccess.get().asResolvedJavaFields(query(type, declaredOnly ? "getDeclaredFields" : "getFields"));
    }

    public static ResolvedJavaMethod[] methods(ResolvedJavaType type, boolean declaredOnly) {
        return GuestAccess.get().asResolvedJavaMethods(query(type, declaredOnly ? "getDeclaredMethods" : "getMethods"));
    }

    public static ResolvedJavaMethod[] constructors(ResolvedJavaType type, boolean declaredOnly) {
        return GuestAccess.get().asResolvedJavaMethods(query(type, declaredOnly ? "getDeclaredConstructors" : "getConstructors"));
    }

    public static ResolvedJavaField declaredField(ResolvedJavaType type, String name) {
        GuestAccess guest = GuestAccess.get();
        var lookup = guest.lookupMethod(guest.elements.java_lang_Class, "getDeclaredField", String.class);
        try {
            return guest.asResolvedJavaField(guest.invoke(lookup, JVMCIReflectionUtil.asReflectionConstant(guest, type), guest.asGuestString(name)));
        } catch (InvocationException e) {
            if (guest.lookupType(NoSuchFieldException.class).isInstance(e.getExceptionObject())) {
                return null;
            }
            throw GuestLinkageError.fromInvocation(e);
        }
    }

    public static ResolvedJavaMethod declaredConstructor(ResolvedJavaType type, ResolvedJavaType... parameters) {
        GuestAccess guest = GuestAccess.get();
        var lookup = guest.lookupMethod(guest.elements.java_lang_Class, "getDeclaredConstructor", Class[].class);
        return lookupExecutable(type, lookup, mirrors(parameters));
    }

    public static ResolvedJavaMethod declaredMethod(ResolvedJavaType type, String name, ResolvedJavaType... parameters) {
        return lookupMethod(type, true, name, parameters);
    }

    public static ResolvedJavaMethod lookupMethod(ResolvedJavaType type, boolean declaredOnly, String name, ResolvedJavaType... parameters) {
        GuestAccess guest = GuestAccess.get();
        var lookup = guest.lookupMethod(guest.elements.java_lang_Class, declaredOnly ? "getDeclaredMethod" : "getMethod", String.class, Class[].class);
        return lookupExecutable(type, lookup, guest.asGuestString(name), mirrors(parameters));
    }

    private static ResolvedJavaMethod lookupExecutable(ResolvedJavaType type, ResolvedJavaMethod lookup, JavaConstant... args) {
        GuestAccess guest = GuestAccess.get();
        try {
            return guest.asResolvedJavaMethod(guest.invoke(lookup, JVMCIReflectionUtil.asReflectionConstant(guest, type), args));
        } catch (InvocationException e) {
            if (guest.lookupType(NoSuchMethodException.class).isInstance(e.getExceptionObject())) {
                return null;
            }
            throw GuestLinkageError.fromInvocation(e);
        }
    }
}
