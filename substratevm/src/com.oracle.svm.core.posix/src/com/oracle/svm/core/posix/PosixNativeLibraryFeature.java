/*
 * Copyright (c) 2017, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.posix;

import com.oracle.svm.core.posix.cosmo.CosmoLibCSupplier;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.nativeimage.c.type.CTypeConversion.CCharPointerHolder;
import org.graalvm.nativeimage.impl.InternalPlatform;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.guest.staging.core.posix.PosixUtils;
import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.posix.cosmo.NotCosmoLibCSupplier;
import com.oracle.svm.guest.staging.core.headers.LibC;
import com.oracle.svm.core.jdk.JNIPlatformNativeLibrarySupport;
import com.oracle.svm.core.jdk.Jvm;
import com.oracle.svm.core.jdk.PlatformNativeLibrarySupport;
import com.oracle.svm.guest.staging.core.posix.headers.Dlfcn;
import com.oracle.svm.guest.staging.core.posix.headers.Resource;
import com.oracle.svm.guest.staging.core.posix.headers.Time;
import com.oracle.svm.guest.staging.core.posix.headers.darwin.DarwinSyslimits;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

@AutomaticallyRegisteredFeature
class PosixNativeLibraryFeature implements InternalFeature {
    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (CosmoLibCSupplier.isSelected()) {
            return;
        }
        PosixNativeLibrarySupport.initialize();
    }
}

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
final class PosixNativeLibrarySupport extends JNIPlatformNativeLibrarySupport {
    public static final String PLM_PROPERTY_NAME = "jdk.lang.Process.launchMechanism";

    @Platforms(Platform.HOSTED_ONLY.class)
    private PosixNativeLibrarySupport() {
    }

    static void initialize() {
        ImageSingletons.add(PlatformNativeLibrarySupport.class, new PosixNativeLibrarySupport());
        GuestImageSingletonSupport.installRuntimeInstance(PosixNativeLibrarySupport.class, PlatformNativeLibrarySupport.class);
    }

    @Override
    public boolean initializeLibrariesDuringIsolateInit() {
        if (Isolates.isCurrentFirst()) { // raise process fd limit to hard max if possible
            Resource.rlimit rlp = UnsafeStackValue.get(Resource.rlimit.class);
            if (Resource.getrlimit(Resource.RLIMIT_NOFILE(), rlp) == 0) {
                UnsignedWord newValue = rlp.rlim_max();
                if (Platform.includedIn(Platform.DARWIN.class)) {
                    // On Darwin, getrlimit may return RLIM_INFINITY for rlim_max, but then OPEN_MAX
                    // must be used for setrlimit or it will fail with errno EINVAL.
                    newValue = Word.unsigned(DarwinSyslimits.OPEN_MAX());
                }
                rlp.set_rlim_cur(newValue);
                if (Resource.setrlimit(Resource.RLIMIT_NOFILE(), rlp) != 0) {
                    Log.log().string("setrlimit to increase file descriptor limit failed, errno ").signed(LibC.errno()).newline();
                }
            } else {
                Log.log().string("getrlimit failed, errno ").signed(LibC.errno()).newline();
            }
        }

        if (Platform.includedIn(InternalPlatform.PLATFORM_JNI.class)) {
            try {
                loadLibjava();
                /*
                 * The "net" library is not loaded here. Its JNI_OnLoad probes IPv4, IPv6 and
                 * SO_REUSEPORT support with sockets and /proc/net/if_inet6 (about 60 us), which
                 * most programs never need. The run-time initialized classes that use it (e.g.,
                 * InetAddress, NetworkInterface, sun.nio.ch.IOUtil) load it in their static
                 * initializers, like on HotSpot. Its JNI_OnLoad only sets process-wide flags, so it
                 * is safe to run once in each isolate that loads the library.
                 */

                String launchMechanism = System.getProperty(PLM_PROPERTY_NAME);

                if (launchMechanism == null) {
                    /*
                     * The JDK uses posix_spawn on the Mac to launch executables. This requires a
                     * separate process "jspawnhelper" which we don't want to have to rely on. Force
                     * the use of FORK on Linux and Mac.
                     */
                    System.setProperty(PLM_PROPERTY_NAME, "FORK");
                }

                /*
                 * Work around a bug in fork() on Darwin by eagerly calling localtime_r to make sure
                 * libnotify is initialized before any fork can happen. See GR-48525.
                 *
                 * Original workaround from here:
                 * https://github.com/dart-lang/sdk/commit/9b1412031b66f86d2739595d115107def42b736d
                 */
                if (Platform.includedIn(Platform.DARWIN.class)) {
                    Time.timeval tv = UnsafeStackValue.get(Time.timeval.class);
                    Time.NoTransitions.gettimeofday(tv, Word.nullPointer());
                    Time.tm tm = UnsafeStackValue.get(Time.tm.class);
                    Time.NoTransitions.localtime_r(tv.addressOftv_sec(), tm);
                }

            } catch (UnsatisfiedLinkError e) {
                Log.log().string("System.loadLibrary failed, " + e).newline();
                return false;
            }
        }
        return true;
    }

    @Override
    protected void loadLibjava() {
        super.loadLibjava();
        Target_java_io_UnixFileSystem_JNI.initIDs();
    }

    @Override
    public PosixNativeLibrary createLibrary(String canonical, boolean builtIn) {
        return new PosixNativeLibrary(canonical, builtIn);
    }

    @Override
    public PointerBase findBuiltinSymbol(String name) {
        try (CCharPointerHolder symbol = CTypeConversion.toCString(name)) {
            return Dlfcn.dlsym(Dlfcn.RTLD_DEFAULT(), symbol.get());
        }
    }

    class PosixNativeLibrary implements NativeLibrary {

        private final String canonicalIdentifier;
        private final boolean builtin;
        private PointerBase dlhandle = Word.nullPointer();
        private boolean loaded = false;

        PosixNativeLibrary(String canonicalIdentifier, boolean builtin) {
            this.canonicalIdentifier = canonicalIdentifier;
            this.builtin = builtin;
        }

        @Override
        public String getCanonicalIdentifier() {
            return canonicalIdentifier;
        }

        @Override
        public boolean isBuiltin() {
            return builtin;
        }

        @Override
        public boolean load() {
            assert !loaded;
            loaded = doLoad();
            return loaded;
        }

        @Override
        public boolean unload() {
            assert loaded;
            if (builtin) {
                return false;
            }
            assert dlhandle.isNonNull();
            if (PosixUtils.dlclose(dlhandle)) {
                dlhandle = Word.nullPointer();
                return true;
            } else {
                return false;
            }
        }

        private boolean doLoad() {
            // Make sure the Native Image replacement JVM library is available for linking.
            // Need a better place to put this.
            if (Platform.includedIn(Platform.LINUX.class) ||
                            Platform.includedIn(Platform.DARWIN.class)) {
                Jvm.initialize();
            }

            if (builtin) {
                return true;
            }
            assert dlhandle.isNull();
            dlhandle = PosixUtils.dlopen(canonicalIdentifier, Dlfcn.RTLD_LAZY());
            return dlhandle.isNonNull();
        }

        @Override
        public boolean isLoaded() {
            return loaded;
        }

        @Override
        public PointerBase findSymbol(String name) {
            if (builtin) {
                return findBuiltinSymbol(name);
            }
            assert dlhandle.isNonNull();
            return PosixUtils.dlsym(dlhandle, name);
        }
    }
}

@TargetClass(className = "java.io.UnixFileSystem", onlyWith = NotCosmoLibCSupplier.class)
final class Target_java_io_UnixFileSystem_JNI {
    @Alias
    static native void initIDs();
}
