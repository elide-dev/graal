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

package probe.myna;

import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordFactory;

import com.oracle.svm.guest.staging.core.posix.headers.Dlfcn;
import com.oracle.svm.guest.staging.core.posix.headers.Dlfcn.GNUExtensions;

/** Exercise the distribution's POSIX loader with a second glibc namespace. */
public final class PosixLoaderTest {
    private static final String SYMBOL = "dc_echo";
    private static final String MISSING = "dc_no_such_symbol";

    public static void main(String[] args) throws Exception {
        if (ImageInfo.inImageRuntimeCode()) {
            checkLibrary(args[0], false);
            checkLibrary(args[0], true);
            System.out.println("Myna POSIX loader and glibc namespace checks passed");
        } else {
            // Keep builder and staging services out of the JVM compiler's service loader.
            try (var bindings = new URLClassLoader(new URL[]{Path.of(args[1]).toUri().toURL(), Path.of(args[2]).toUri().toURL()})) {
                String headers = "com.oracle.svm.guest.staging.core.posix.headers.";
                checkTransitions(bindings.loadClass(headers + "PosixLoader"), Set.of("dlopen", "dlclose", "dlerror", "dlsym", "dladdr"));
                checkTransitions(bindings.loadClass(headers + "GlibcLoader"), Set.of("dlmopen", "dlinfo"));
                checkTransitions(bindings.loadClass("com.oracle.svm.core.posix.cosmo.headers.CosmoLoader"),
                                Set.of("svm_cosmo_dlopen", "cosmo_dlclose", "cosmo_dlerror", "cosmo_dlsym", "cosmo_dltramp"));
            }
            try (Arena arena = Arena.ofConfined()) {
                SymbolLookup symbols = SymbolLookup.libraryLookup(Path.of(args[0]), arena);
                if (symbols.find(SYMBOL).isEmpty() || symbols.find(MISSING).isPresent()) {
                    throw new AssertionError("Unexpected symbols in test library");
                }
            }
        }
    }

    /** Loader calls can block or call back into Java. Check the installed classes on the JVM. */
    private static void checkTransitions(Class<?> bindings, Set<String> symbols) {
        Set<String> missing = new HashSet<>(symbols);
        for (var method : bindings.getDeclaredMethods()) {
            CFunction function = method.getAnnotation(CFunction.class);
            if (function != null && (!missing.remove(function.value()) || function.transition() != CFunction.Transition.TO_NATIVE)) {
                throw new AssertionError("Unexpected loader binding or transition for " + method);
            }
        }
        if (!missing.isEmpty()) {
            throw new AssertionError("Missing loader bindings " + missing);
        }
    }

    private static void checkLibrary(String path, boolean newNamespace) {
        try (var file = CTypeConversion.toCString(path); var name = CTypeConversion.toCString(SYMBOL); var missing = CTypeConversion.toCString(MISSING)) {
            int mode = Dlfcn.RTLD_NOW() | Dlfcn.RTLD_LOCAL();
            PointerBase handle = newNamespace ? GNUExtensions.dlmopen(WordFactory.signed(GNUExtensions.LM_ID_NEWLM()), file.get(), mode) : Dlfcn.dlopen(file.get(), mode);
            if (handle.isNull()) {
                throw new UnsatisfiedLinkError(CTypeConversion.toJavaString(Dlfcn.dlerror()));
            }
            try {
                var namespace = StackValue.get(GNUExtensions.Lmid_tPointer.class);
                if (GNUExtensions.dlinfo(handle, GNUExtensions.RTLD_DI_LMID(), namespace) != 0 || (namespace.read().rawValue() == GNUExtensions.LM_ID_BASE()) == newNamespace) {
                    throw new AssertionError("Wrong link-map namespace");
                }
                PointerBase address = Dlfcn.dlsym(handle, name.get());
                var info = StackValue.get(Dlfcn.Dl_info.class);
                if (address.isNull() || Dlfcn.dladdr(address, info) == 0 || !path.equals(CTypeConversion.toJavaString(info.dli_fname())) || !SYMBOL.equals(CTypeConversion.toJavaString(info.dli_sname()))) {
                    throw new AssertionError("Wrong library or symbol returned by dladdr");
                }

                Dlfcn.dlerror();
                if (Dlfcn.dlsym(handle, missing.get()).isNonNull()) {
                    throw new AssertionError("Unexpected symbol");
                }
                CCharPointer error = Dlfcn.dlerror();
                if (error.isNull() || !CTypeConversion.toJavaString(error).contains(MISSING) || Dlfcn.dlerror().isNonNull()) {
                    throw new AssertionError("Missing or uncleared loader error");
                }
            } finally {
                if (Dlfcn.dlclose(handle) != 0) {
                    throw new UnsatisfiedLinkError(CTypeConversion.toJavaString(Dlfcn.dlerror()));
                }
            }
        }
    }
}
