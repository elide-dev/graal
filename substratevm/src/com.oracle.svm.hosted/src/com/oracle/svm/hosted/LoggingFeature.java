/*
 * Copyright (c) 2019, 2019, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.HostModuleUtil;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionType;
import jdk.graal.compiler.vmaccess.ResolvedJavaModule;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Initializes JDK logging support for Native Image and reconstructs the weak
 * {@code sun.util.logging.PlatformLogger.loggers} cache from reachable build-time logger objects.
 * This keeps the runtime cache consistent by rebuilding it from reachable loggers instead of
 * tracking hosted cache mutations directly.
 */
@AutomaticallyRegisteredFeature
public class LoggingFeature implements InternalFeature {

    private static Optional<ResolvedJavaModule> requiredModule() {
        return JVMCIReflectionUtil.bootModuleLayer().findModule("java.logging");
    }

    static class Options {
        @Option(help = "Enable the feature that provides support for logging.")//
        public static final HostedOptionKey<Boolean> EnableLoggingFeature = new HostedOptionKey<>(false);

        @Option(help = "When enabled, logging feature details are printed.", type = OptionType.Debug) //
        public static final HostedOptionKey<Boolean> TraceLoggingFeature = new HostedOptionKey<>(false);
    }

    /**
     * Returns {@code true} if this feature is enabled. We need this helper as querying
     * {@link #requiredModule()} when constructing a default value for {@code EnableLoggingFeature}
     * causes recursive initialization of the {@link jdk.vm.ci.runtime.JVMCIRuntime}.
     */
    private static boolean isLoggingEnabled(boolean hasJavaLoggingModule) {
        if (!Options.EnableLoggingFeature.hasBeenSet()) {
            return hasJavaLoggingModule;
        }
        return Options.EnableLoggingFeature.getValue();
    }

    private ResolvedJavaModule javaLoggingModule;
    private boolean loggingEnabled;

    private final boolean trace = LoggingFeature.Options.TraceLoggingFeature.getValue();

    private ResolvedJavaField childrenField;
    private ResolvedJavaField loggersField;
    private final Map<String, JavaConstant> reachablePlatformLoggers = new ConcurrentHashMap<>();

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        javaLoggingModule = requiredModule().orElse(null);
        loggingEnabled = isLoggingEnabled(javaLoggingModule != null);
        if (loggingEnabled && javaLoggingModule == null) {
            throw UserError.abort("Option %s requires JDK module java.logging to be available",
                            SubstrateOptionsParser.commandArgument(Options.EnableLoggingFeature, "+"));
        }
        return javaLoggingModule != null;
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        HostModuleUtil.addReads(LoggingFeature.class, javaLoggingModule);
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        DuringSetupAccessImpl accessImpl = (DuringSetupAccessImpl) access;
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType platformLoggerClass = guest.lookupType("sun.util.logging.PlatformLogger");
        loggersField = JVMCIReflectionUtil.getUniqueDeclaredField(platformLoggerClass, "loggers");

        if (loggingEnabled) {
            /*
             * Ensure that the log manager is initialized and the initial configuration is read.
             */
            guest.invokeStatic(guest.lookupMethod(guest.lookupType("java.util.logging.LogManager"), "getLogManager"));

            childrenField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType("java.util.logging.Logger"), "kids");
            ResolvedJavaMethod platformLoggerGetNameMethod = guest.lookupMethod(platformLoggerClass, "getName");
            /*
             * PlatformLogger.loggers is a weak cache. Loggers that are only reachable through that
             * cache may disappear and be recreated by name, so only otherwise reachable logger
             * objects need to be reconstructed into the image heap cache.
             */
            accessImpl.registerObjectReachabilityHandler(logger -> collectReachablePlatformLogger(platformLoggerGetNameMethod, logger), platformLoggerClass);
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        BeforeAnalysisAccessImpl impl = (BeforeAnalysisAccessImpl) access;
        GuestAccess guest = GuestAccess.get();
        if (loggingEnabled) {
            impl.registerFieldValueTransformer(childrenField, new LoggerChildrenTransformer());
            impl.registerFieldValueTransformer(loggersField, new PlatformLoggerCacheTransformer());
            impl.registerReachabilityHandler(_ -> {
                registerForReflection(guest.lookupType("java.util.logging.ConsoleHandler"));
                registerForReflection(guest.lookupType("java.util.logging.SimpleFormatter"));
            }, guest.lookupType("java.util.logging.Logger"));
        } else {
            impl.registerFieldValueTransformer(loggersField, (_, _) -> JVMCIReflectionUtil.newInstance(guest.lookupType(HashMap.class)));
        }
    }

    private void registerForReflection(ResolvedJavaType type) {
        trace("Registering " + type.toClassName() + " for reflection.");
        JVMCIRuntimeReflection.register(type);
        JVMCIRuntimeReflection.register(JVMCIReflectionUtil.getDeclaredConstructor(type));
    }

    private void trace(String msg) {
        if (trace) {
            System.out.println("LoggingFeature: " + msg);
        }
    }

    // Keep the original guest weak references, including cleared references. Only the order
    // of the list changes. Do not materialize the Logger objects in the builder.
    private static final class LoggerChildrenTransformer implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            GuestAccess guest = GuestAccess.get();
            var list = guest.lookupType(ArrayList.class);
            if (originalValue.isNull() || !list.isInstance(originalValue)) {
                return originalValue;
            }
            var children = new ArrayList<JavaConstant>();
            GuestCollectionHelper.forEachCollectionElement(originalValue, children::add);
            if (children.size() < 2) {
                return originalValue;
            }
            children.sort(Comparator.comparing(LoggerChildrenTransformer::childName, Comparator.nullsLast(String::compareTo)));
            JavaConstant result = JVMCIReflectionUtil.newInstance(list);
            var add = guest.lookupMethod(list, "add", Object.class);
            for (var child : children) {
                guest.invoke(add, result, child);
            }
            return result;
        }

        private static String childName(JavaConstant ref) {
            GuestAccess guest = GuestAccess.get();
            var type = guest.getProviders().getMetaAccess().lookupJavaType(ref);
            var name = JVMCIReflectionUtil.readInstanceField(ref, type, "name");
            return name.isNull() ? null : guest.asHostString(name);
        }
    }

    private final class PlatformLoggerCacheTransformer implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            GuestAccess guest = GuestAccess.get();
            ResolvedJavaType map = guest.lookupType(HashMap.class);
            JavaConstant rebuiltLoggers = JVMCIReflectionUtil.newInstance(map);
            var get = guest.lookupMethod(map, "get", Object.class);
            var put = guest.lookupMethod(map, "put", Object.class, Object.class);
            var getReferent = guest.lookupMethod(guest.lookupType(Reference.class), "get");
            var newRef = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(WeakReference.class), guest.lookupType(Object.class));
            reachablePlatformLoggers.forEach((loggerName, logger) -> {
                JavaConstant name = guest.asGuestString(loggerName);
                JavaConstant originalRef = guest.invoke(get, originalValue, name);
                /*
                 * Rebuild only entries that were already present in the original weak cache. This
                 * preserves the existing PlatformLogger factory semantics and avoids inserting
                 * merely reachable loggers that were created outside PlatformLogger.getLogger().
                 */
                if (originalRef.isNonNull() && guest.invoke(getReferent, originalRef).equals(logger)) {
                    guest.invoke(put, rebuiltLoggers, name, guest.invoke(newRef, null, logger));
                }
            });
            return rebuiltLoggers;
        }
    }

    private void collectReachablePlatformLogger(ResolvedJavaMethod getName, JavaConstant logger) {
        GuestAccess guest = GuestAccess.get();
        String loggerName = guest.asHostString(guest.invoke(getName, logger));
        JavaConstant previous = reachablePlatformLoggers.putIfAbsent(loggerName, logger);
        VMError.guarantee(previous == null || previous.equals(logger), "Unexpected duplicate PlatformLogger for name %s", loggerName);
    }
}
