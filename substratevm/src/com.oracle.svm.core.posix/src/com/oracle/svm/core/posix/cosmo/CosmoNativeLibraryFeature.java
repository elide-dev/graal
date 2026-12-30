/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2026, 2026, Elide Technologies, Inc. All rights reserved.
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
package com.oracle.svm.core.posix.cosmo;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.impl.InternalPlatform;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.jdk.JNIPlatformNativeLibrarySupport;
import com.oracle.svm.core.jdk.Jvm;
import com.oracle.svm.core.jdk.PlatformNativeLibrarySupport;
import com.oracle.svm.core.posix.cosmo.headers.Dlfcn;
import com.oracle.svm.guest.staging.core.posix.headers.Resource;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;
import com.oracle.svm.guest.staging.core.headers.LibC;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;

@AutomaticallyRegisteredFeature
class CosmoNativeLibraryFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return CosmoLibCSupplier.isSelected();
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        CosmoNativeLibrarySupport.initialize();
    }

    @Override
    public void duringSetup(JVMCIFeatureAccess.DuringSetupAccess access) {
        /*
         * Native Image captures the guest's selector provider in the image heap. Cosmopolitan's
         * libnio implements poll, but its epoll entry points return ENOSYS. Replace only the JDK
         * default singleton so a provider chosen by property or service keeps its identity, even
         * when the user explicitly selects the same class as the JDK default.
         */
        GuestAccess guest = GuestAccess.get();
        var defaults = guest.lookupType("sun.nio.ch.DefaultSelectorProvider");
        JavaConstant defaultProvider = guest.invokeStatic(guest.lookupMethod(defaults, "get"));
        if (guest.getProviders().getMetaAccess().lookupJavaType(defaultProvider).toJavaName().equals("sun.nio.ch.EPollSelectorProvider")) {
            JavaConstant portable = JVMCIReflectionUtil.newInstance(guest.lookupType("sun.nio.ch.PollSelectorProvider"));
            access.registerJVMCIObjectReplacer(object -> defaultProvider.equals(object) ? portable : object);
        }
    }
}

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
final class CosmoNativeLibrarySupport extends JNIPlatformNativeLibrarySupport {

    @Platforms(Platform.HOSTED_ONLY.class)
    private CosmoNativeLibrarySupport() {
    }

    static void initialize() {
        ImageSingletons.add(PlatformNativeLibrarySupport.class, new CosmoNativeLibrarySupport());
        GuestImageSingletonSupport.installRuntimeInstance(CosmoNativeLibrarySupport.class, PlatformNativeLibrarySupport.class);
    }

    @Override
    public boolean initializeLibrariesDuringIsolateInit() {
        if (Isolates.isCurrentFirst()) { // raise process fd limit to hard max if possible
            Resource.rlimit rlp = UnsafeStackValue.get(Resource.rlimit.class);
            if (Resource.getrlimit(Resource.RLIMIT_NOFILE(), rlp) == 0) {
                UnsignedWord newValue = rlp.rlim_max();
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
                // The JNI linkage plan registers static libraries. Load net lazily as on POSIX.
                loadLibjava();
                // A standalone APE cannot depend on a separate jspawnhelper executable.
                if (System.getProperty("jdk.lang.Process.launchMechanism") == null) {
                    System.setProperty("jdk.lang.Process.launchMechanism", "FORK");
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
    public CosmoNativeLibrary createLibrary(String canonical, boolean builtIn) {
        return new CosmoNativeLibrary(canonical, builtIn);
    }

    @Override
    public PointerBase findBuiltinSymbol(String name) {
        /*
         * Static JNI entry points are resolved by the image's linkage plan. Cosmopolitan's
         * RTLD_DEFAULT searches the host loader, which cannot see the image's symbols. Probing
         * it for a built-in library would also start the foreign loader during isolate startup.
         */
        return Word.nullPointer();
    }

    class CosmoNativeLibrary implements NativeLibrary {

        private final String canonicalIdentifier;
        private final boolean builtin;
        private PointerBase dlhandle = Word.nullPointer();
        private boolean loaded = false;

        CosmoNativeLibrary(String canonicalIdentifier, boolean builtin) {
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
            if (CosmoUtils.dlclose(dlhandle)) {
                dlhandle = Word.nullPointer();
                loaded = false;
                return true;
            } else {
                return false;
            }
        }

        private boolean doLoad() {
            // Make the Native Image replacement JVM library available for linking.
            Jvm.initialize();

            if (builtin) {
                return true;
            }
            assert dlhandle.isNull();
            dlhandle = CosmoUtils.dlopen(canonicalIdentifier, Dlfcn.RTLD_LAZY());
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
            PointerBase address = CosmoUtils.dlsym(dlhandle, name);
            if (address.isNonNull() && (name.startsWith("Java_") || name.equals("JNI_OnLoad"))) {
                // Adapt known JNI functions to the host ABI. Data symbols must retain their address.
                return Dlfcn.dltramp(address);
            }
            return address;
        }
    }
}
