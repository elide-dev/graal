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
package com.oracle.svm.hosted.heap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.guest.staging.core.hub.ClassNamePool;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.hosted.FeatureImpl.BeforeCompilationAccessImpl;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.options.Option;

/**
 * Stores class names in the {@link ClassNamePool} instead of one {@link String} per class. A
 * profile lists the names that stay strings because the application uses them.
 */
@AutomaticallyRegisteredFeature
public class LazyClassNamesFeature implements InternalFeature {
    public static class Options {
        @Option(help = "Store class names in a compact pool and create their strings on first use.")//
        public static final HostedOptionKey<Boolean> LazyClassNames = new HostedOptionKey<>(false);

        @Option(help = "A file with one class name per line. These names stay strings in the image heap when LazyClassNames is enabled. " +
                        "An image writes such a file on exit when it runs with -D" + ClassNamePool.PROFILE_PROPERTY + "=<path>.")//
        public static final HostedOptionKey<String> ClassNameProfile = new HostedOptionKey<>("");
    }

    private final Set<String> eagerNames = new HashSet<>();

    private boolean isPooled(String name) {
        return Options.LazyClassNames.getValue() && !eagerNames.contains(name);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(ClassNamePool.class, new ClassNamePool());
        if (!Options.LazyClassNames.getValue()) {
            return;
        }
        String profile = Options.ClassNameProfile.getValue();
        if (!profile.isEmpty()) {
            try {
                eagerNames.addAll(Files.readAllLines(Path.of(profile)));
            } catch (IOException e) {
                throw VMError.shouldNotReachHere("Cannot read the class name profile " + profile, e);
            }
        }
        ClassNamePool.hostedPooled = this::isPooled;
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (!Options.LazyClassNames.getValue()) {
            return;
        }
        RuntimeSupport.getRuntimeSupport().addTearDownHook(new ClassNamePool.ProfileHook());
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        if (!Options.LazyClassNames.getValue()) {
            return;
        }
        BeforeCompilationAccessImpl access = (BeforeCompilationAccessImpl) a;
        List<DynamicHub> hubs = new ArrayList<>();
        int maxTypeID = -1;
        for (HostedType type : access.getUniverse().getTypes()) {
            DynamicHub hub = type.getHub();
            if (isPooled(hub.getName())) {
                hubs.add(hub);
                maxTypeID = Math.max(maxTypeID, hub.getTypeID());
            }
        }
        hubs.sort((x, y) -> x.getName().compareTo(y.getName()));
        String[] names = new String[hubs.size()];
        int[] idByTypeID = new int[maxTypeID + 1];
        for (int id = 0; id < names.length; id++) {
            DynamicHub hub = hubs.get(id);
            names[id] = hub.getName();
            VMError.guarantee(idByTypeID[hub.getTypeID()] == 0, "Two classes have the same type id");
            idByTypeID[hub.getTypeID()] = id + 1;
        }
        ClassNamePool.singleton().setHosted(ClassNamePool.encode(names), idByTypeID);
    }
}
