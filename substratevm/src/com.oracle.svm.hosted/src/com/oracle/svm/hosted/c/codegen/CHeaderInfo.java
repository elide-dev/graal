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
package com.oracle.svm.hosted.c.codegen;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Executable;
import java.util.List;

import org.graalvm.nativeimage.c.CHeader;
import org.graalvm.nativeimage.c.CHeader.Header;
import org.graalvm.nativeimage.c.type.CConst;
import org.graalvm.nativeimage.c.type.CTypedef;
import org.graalvm.nativeimage.c.type.CUnsigned;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.c.function.GraalIsolateHeader;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.CHeaderGuestValue;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Text needed to emit a C header. The VM owning the entry point runs the application's
 * {@link CHeader.Header} callbacks and reads its type-use annotations.
 */
public record CHeaderInfo(String name, List<String> dependencies, String preamble) {
    /** The method takes precedence over its declaring and enclosing classes. */
    public static ResolvedJavaType headerType(AnalysisMethod method) {
        CHeaderGuestValue header = CHeaderGuestValue.get(method);
        if (header != null) {
            return header.value();
        }
        for (AnalysisType type = method.getDeclaringClass(); type != null; type = type.getEnclosingType()) {
            header = CHeaderGuestValue.get(type);
            if (header != null) {
                return header.value();
            }
        }
        return GuestAccess.get().lookupType(Header.class);
    }

    public static CHeaderInfo read(ResolvedJavaType type, String imageName) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType header = guest.lookupType(Header.class);
        if (header.equals(type)) {
            return new CHeaderInfo(imageName, List.of(nameOf(instantiate(guest.lookupType(GraalIsolateHeader.class)))), "");
        }
        JavaConstant receiver = instantiate(type);
        String name = nameOf(receiver);
        JavaConstant dependencies = guest.invoke(guest.lookupMethod(header, "dependsOn"), receiver);
        JavaConstant classes = guest.invoke(guest.elements.java_util_Collection_toArray, dependencies);
        List<String> names = guest.asGuestArrayElements(classes, guest.elements.java_lang_Object)
                        .map(guest.getProviders().getConstantReflection()::asJavaType)
                        .map(CHeaderInfo::instantiate).map(CHeaderInfo::nameOf).toList();

        JavaConstant buffer = JVMCIReflectionUtil.newInstance(guest.lookupType(StringWriter.class));
        ResolvedJavaType printer = guest.lookupType(PrintWriter.class);
        JavaConstant writer = guest.invoke(JVMCIReflectionUtil.getDeclaredConstructor(printer, guest.lookupType(Writer.class)), null, buffer);
        guest.invoke(guest.lookupMethod(header, "writePreamble", PrintWriter.class), receiver, writer);
        guest.invoke(guest.lookupMethod(printer, "flush"), writer);
        String text = guest.asHostString(guest.invoke(guest.lookupMethod(guest.lookupType(StringWriter.class), "toString"), buffer));
        return new CHeaderInfo(name, names, text);
    }

    private static @GuestType(Header.class) JavaConstant instantiate(ResolvedJavaType type) {
        try {
            return JVMCIReflectionUtil.newInstance(type);
        } catch (NoSuchMethodError | InvocationException | IllegalArgumentException ex) {
            throw UserError.abort(ex, "CHeader %s cannot be instantiated. Please make sure that it has a nullary constructor and is not abstract.", type.toJavaName());
        }
    }

    private static String nameOf(@GuestType(Header.class) JavaConstant header) {
        GuestAccess guest = GuestAccess.get();
        return guest.asHostString(guest.invoke(guest.lookupMethod(guest.lookupType(Header.class), "name"), header));
    }

    /** JVMCI exposes declaration annotations but not type-use annotations (GR-9241). */
    public record Signature(TypeUse result, List<TypeUse> parameters) {
        public static Signature read(ResolvedJavaMethod method) {
            GuestAccess guest = GuestAccess.get();
            JavaConstant mirror = JVMCIReflectionUtil.asReflectionConstant(guest, method);
            VMError.guarantee(mirror != null && !mirror.isNull(), "Missing reflection mirror for C entry point %s", method);
            ResolvedJavaType executable = guest.lookupType(Executable.class);
            JavaConstant result = guest.invoke(guest.lookupMethod(executable, "getAnnotatedReturnType"), mirror);
            JavaConstant parameters = guest.invoke(guest.lookupMethod(executable, "getAnnotatedParameterTypes"), mirror);
            return new Signature(TypeUse.read(result, false), guest.asGuestArrayElements(parameters, guest.lookupType(AnnotatedType.class)).map(t -> TypeUse.read(t, true)).toList());
        }
    }

    /** Only parameters can have a const qualifier. */
    public record TypeUse(String typedef, boolean isConst, boolean unsigned) {
        private static TypeUse read(@GuestType(AnnotatedType.class) JavaConstant type, boolean parameter) {
            GuestAccess guest = GuestAccess.get();
            JavaConstant typedef = annotation(type, CTypedef.class);
            String name = typedef.isNull() ? null : guest.asHostString(guest.invoke(guest.lookupMethod(guest.lookupType(CTypedef.class), "name"), typedef));
            boolean isConst = parameter && !annotation(type, CConst.class).isNull();
            boolean unsigned = !annotation(type, CUnsigned.class).isNull() || !annotation(type, com.oracle.svm.core.c.CUnsigned.class).isNull();
            return new TypeUse(name, isConst, unsigned);
        }

        private static JavaConstant annotation(JavaConstant type, Class<? extends Annotation> annotation) {
            GuestAccess guest = GuestAccess.get();
            ResolvedJavaMethod lookup = guest.lookupMethod(guest.lookupType(AnnotatedElement.class), "getAnnotation", Class.class);
            return guest.invoke(lookup, type, JVMCIReflectionUtil.asReflectionConstant(guest, guest.lookupType(annotation)));
        }
    }
}
