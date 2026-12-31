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

package headers;

import java.io.PrintWriter;
import java.util.List;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.ObjectHandle;
import org.graalvm.nativeimage.ObjectHandles;
import org.graalvm.nativeimage.c.CHeader;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CConst;
import org.graalvm.nativeimage.c.type.CTypedef;
import org.graalvm.nativeimage.c.type.CUnsigned;

/** Compiled without source or line information to exercise ordering of overloaded entry points. */
public final class GuestExports {
    public static final class Library implements CHeader.Header {
        @Override
        public String name() {
            return "libguest";
        }
    }

    public static final class Types implements CHeader.Header {
        @Override
        public String name() {
            return "guest_types";
        }

        @Override
        public List<Class<? extends CHeader.Header>> dependsOn() {
            return List.of(Library.class);
        }

        @Override
        public void writePreamble(PrintWriter writer) {
            if (!System.getProperty("java.vm.name").contains("Espresso")) {
                throw new AssertionError("C header executed outside the application VM");
            }
            if (!ImageInfo.isSharedLibrary() || ImageInfo.isExecutable()) {
                throw new AssertionError("Expected library build in the application VM");
            }
            writer.println("typedef uint32_t guest_token;");
        }
    }

    public static final class Functions implements CHeader.Header {
        @Override
        public String name() {
            return "guest_api";
        }

        @Override
        public List<Class<? extends CHeader.Header>> dependsOn() {
            return List.of(Types.class);
        }
    }

    @CEntryPoint(name = "guest_open")
    public static ObjectHandle value(IsolateThread thread, int value) {
        return ObjectHandles.getGlobal().create(value);
    }

    @CEntryPoint(name = "guest_close")
    public static int value(IsolateThread thread, ObjectHandle handle) {
        ObjectHandles handles = ObjectHandles.getGlobal();
        int result = (Integer) handles.get(handle);
        handles.destroy(handle);
        return result;
    }

    @CHeader(Types.class)
    public static final class Entries {
        public static final class Nested {
            @CEntryPoint(name = "guest_token_of")
            public static @CTypedef(name = "guest_token") int token(IsolateThread thread, @CUnsigned int value) {
                return value;
            }
        }

        @CHeader(Functions.class)
        @CEntryPoint(name = "guest_add")
        public static @CUnsigned int add(IsolateThread thread, @CConst CCharPointer text, @CTypedef(name = "guest_token") int token) {
            return ImageInfo.isSharedLibrary() && !ImageInfo.isExecutable() ? text.read() + token : 0;
        }
    }
}
