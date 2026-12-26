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
package com.oracle.svm.truffle.nfi.posix;

import java.util.function.BooleanSupplier;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.posix.cosmo.CosmoLibCSupplier;
import com.oracle.svm.core.posix.cosmo.CosmoUtils;
import com.oracle.svm.core.posix.cosmo.headers.Dlfcn;
import com.oracle.svm.guest.staging.core.posix.headers.PosixLibC;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.RuntimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.truffle.nfi.Target_com_oracle_truffle_nfi_backend_libffi_NFIUnsatisfiedLinkError;
import com.oracle.svm.truffle.nfi.TruffleNFIFeature;
import com.oracle.svm.truffle.nfi.TruffleNFISupport;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.exception.AbstractTruffleException;

public final class CosmoTruffleNFIFeature implements InternalFeature {

    public static class IsEnabled implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return ImageSingletons.contains(TruffleNFIFeature.class) && CosmoLibCSupplier.isSelected();
        }
    }

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return ImageSingletons.contains(TruffleNFIFeature.class) && CosmoLibCSupplier.isSelected();
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        CosmoTruffleNFISupport.initialize();
    }
}

@SingletonTraits(access = RuntimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
final class CosmoTruffleNFISupport extends TruffleNFISupport {

    static void initialize() {
        ImageSingletons.add(TruffleNFISupport.class, new CosmoTruffleNFISupport());
    }

    private CosmoTruffleNFISupport() {
        super("__errno_location");
    }

    @Override
    protected CCharPointer strdupImpl(CCharPointer src) {
        return PosixLibC.strdup(src);
    }

    @Override
    protected long loadLibraryImpl(long nativeContext, String name, int flags) {
        PointerBase handle = CosmoUtils.dlopen(name, flags);
        if (handle.equal(Word.zero())) {
            CompilerDirectives.transferToInterpreter();
            String error = CosmoUtils.dlerror();
            throw SubstrateUtil.cast(new Target_com_oracle_truffle_nfi_backend_libffi_NFIUnsatisfiedLinkError(error), AbstractTruffleException.class);
        }
        return handle.rawValue();
    }

    @Override
    protected void freeLibraryImpl(long library) {
        CosmoUtils.dlclose(Word.pointer(library));
    }

    @Override
    protected long lookupImpl(long nativeContext, long library, String name) {
        /*
         * NFI's default library denotes the host loader's global scope. It is distinct from the
         * image's statically linked JNI libraries. NFI symbols can represent data as well as
         * functions. Keep the original pointer on AMD64 SysV where cosmo_dltramp is the identity.
         */
        PointerBase handle = library == 0 ? Dlfcn.RTLD_DEFAULT() : Word.pointer(library);
        PointerBase address = CosmoUtils.dlsym(handle, name);
        if (address.isNull()) {
            CompilerDirectives.transferToInterpreter();
            // A null symbol address need not set a loader error. Do not poll cosmo_dlerror here.
            String error = "Symbol not found: " + name;
            throw SubstrateUtil.cast(new Target_com_oracle_truffle_nfi_backend_libffi_NFIUnsatisfiedLinkError(error), AbstractTruffleException.class);
        }
        return address.rawValue();
    }
}
