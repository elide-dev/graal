/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.svm.core.posix.debug;

import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.Immutable;
import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.RelevantForCompilationIsolates;

import java.nio.charset.StandardCharsets;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.OS;
import com.oracle.svm.core.code.InstalledCodeObserver;
import com.oracle.svm.core.code.InstalledCodeObserverSupport;
import com.oracle.svm.core.debug.SubstrateDebugInfoInstaller;
import com.oracle.svm.core.debug.SubstrateDebugInfoProvider;
import com.oracle.svm.core.debug.SubstrateDebugInfoWriter;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.os.RawFileOperationSupport;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.LogUtils;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.serviceprovider.GlobalAtomicLong;

/** Append one Linux perf map entry per run-time compilation. */
public final class PerfMapWriter implements SubstrateDebugInfoWriter {

    public static class Options {
        @Option(help = "Write run-time compilation symbols to /tmp/perf-<pid>.map. Requires the 'perfmap' runtime debug info format.")//
        public static final RuntimeOptionKey<Boolean> PerfMap = new RuntimeOptionKey<>(false, null, Options::validatePerfMap, Immutable, RelevantForCompilationIsolates);

        private static void validatePerfMap(RuntimeOptionKey<Boolean> optionKey) {
            if (optionKey.getValue() && (!OS.LINUX.isCurrent() || !SubstrateDebugInfoInstaller.Options.hasRuntimeDebugInfoFormatSupport(SubstrateDebugInfoInstaller.DEBUG_INFO_PERFMAP_NAME))) {
                throw RuntimeOptionValidation.invalidOptionValue(optionKey, true, "Build on Linux with '-H:+RuntimeDebugInfo -H:RuntimeDebugInfoFormat=perfmap'");
            }
        }
    }

    /*
     * Compiler isolates share the first isolate's descriptor. Borrow it for a whole record so
     * partial writes cannot interleave and teardown cannot close a descriptor in use.
     */
    private static final long CLOSED = 0;
    private static final long WRITING = -1;
    private static final GlobalAtomicLong descriptor = new GlobalAtomicLong("PERF_MAP_FD", CLOSED);

    static void registerHooks() {
        RuntimeSupport.getRuntimeSupport().addStartupHook(PerfMapWriter::startup);
        RuntimeSupport.getRuntimeSupport().addTearDownHook(PerfMapWriter::teardown);
    }

    private static void startup(boolean isFirstIsolate) {
        if (isFirstIsolate && Options.PerfMap.getValue()) {
            String path = "/tmp/perf-" + ProcessProperties.getProcessID() + ".map";
            RawFileOperationSupport files = RawFileOperationSupport.nativeByteOrder();
            RawFileOperationSupport.RawFileDescriptor fd = files.create(path, RawFileOperationSupport.FileCreationMode.CREATE, RawFileOperationSupport.FileAccessMode.WRITE);
            if (files.isValid(fd)) {
                descriptor.set(fd.rawValue());
            } else {
                LogUtils.warning("Could not create perf map " + path + ". Existing files are never overwritten.");
            }
        }
    }

    private static long acquireDescriptor() {
        for (;;) {
            long fd = descriptor.get();
            if (fd == CLOSED || (fd != WRITING && descriptor.compareAndSet(fd, WRITING))) {
                return fd;
            }
            Thread.onSpinWait();
        }
    }

    private static void teardown(boolean isFirstIsolate) {
        if (isFirstIsolate) {
            long fd = acquireDescriptor();
            if (fd != CLOSED) {
                descriptor.set(CLOSED);
                RawFileOperationSupport.nativeByteOrder().close(Word.signed(fd));
            }
        }
    }

    @Override
    public boolean isEnabled() {
        return Options.PerfMap.getValue() && descriptor.get() != CLOSED;
    }

    @Override
    public InstalledCodeObserver.InstalledCodeObserverHandle writeDebugInfo(DebugContext debug, SubstrateDebugInfoProvider provider) {
        String symbol = provider.getCodeLoadSymbolName().replace('\n', ' ').replace('\r', ' ').replace('\0', ' ');
        String line = Long.toHexString(provider.getCodeAddress()) + " " + Integer.toHexString(provider.getCompilation().getTargetCodeSize()) + " " + symbol + "\n";
        byte[] record = line.getBytes(StandardCharsets.UTF_8);
        long fd = acquireDescriptor();
        if (fd != CLOSED) {
            boolean success = false;
            try {
                success = RawFileOperationSupport.nativeByteOrder().write(Word.signed(fd), record);
            } finally {
                descriptor.set(success ? fd : CLOSED);
                if (!success) {
                    RawFileOperationSupport.nativeByteOrder().close(Word.signed(fd));
                    LogUtils.warning("Failed to write the perf map. Disabling further writes.");
                }
            }
        }
        return Word.nullPointer();
    }
}

@AutomaticallyRegisteredFeature
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
class PerfMapFeature implements InternalFeature {

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return SubstrateDebugInfoInstaller.Options.hasRuntimeDebugInfoFormatSupport(SubstrateDebugInfoInstaller.DEBUG_INFO_PERFMAP_NAME);
    }

    @Override
    public void registerCodeObserver(RuntimeConfiguration runtimeConfig) {
        ImageSingletons.lookup(InstalledCodeObserverSupport.class).addObserverFactory(new SubstrateDebugInfoInstaller.Factory(runtimeConfig, new PerfMapWriter()));
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        PerfMapWriter.registerHooks();
    }
}
