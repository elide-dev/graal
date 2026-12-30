/*
 * Copyright (c) 2016, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.util;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.guest.staging.core.util.Counter.CounterGroupList;
import com.oracle.svm.guest.staging.core.util.Counter.Group;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

@AutomaticallyRegisteredFeature
public class CounterFeature implements InternalFeature {

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(CounterGroupList.class, new CounterGroupList());
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var type = guest.lookupType(CounterGroupList.class);
            GuestImageSingletonSupport.add(type, JVMCIReflectionUtil.newInstance(type));
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        Group[] enabledGroups = ImageSingletons.lookup(CounterGroupList.class).getEnabledGroups();
        if (enabledGroups.length > 0) {
            CounterSupport support = new CounterSupport(enabledGroups);
            ImageSingletons.add(CounterSupport.class, support);
            RuntimeSupport.getRuntimeSupport().addTearDownHook(support.teardownHook());
        }
    }
}
