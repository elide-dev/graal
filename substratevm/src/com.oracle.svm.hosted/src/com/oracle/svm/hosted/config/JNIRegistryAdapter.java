/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.config;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.vm.ci.meta.ResolvedJavaType;

public class JNIRegistryAdapter extends RegistryAdapter {
    public JNIRegistryAdapter(JVMCIRegistrationSupport.JNI registry, ImageClassLoader classLoader) {
        super(registry, classLoader);
    }

    @Override
    public void registerPublicClasses(AccessCondition condition, ResolvedJavaType type) {
        for (ResolvedJavaType inner : GuestClassQueries.classes(type, false)) {
            registry.register(condition, false, inner);
        }
    }

    @Override
    public void registerDeclaredClasses(AccessCondition condition, ResolvedJavaType type) {
        for (ResolvedJavaType inner : GuestClassQueries.classes(type, true)) {
            registry.register(condition, false, inner);
        }
    }

    @Override
    public void registerRecordComponents(AccessCondition condition, ResolvedJavaType type) {
        VMError.shouldNotReachHere("Record components cannot be accessed through JNI registrations");
    }

    @Override
    public void registerPermittedSubclasses(AccessCondition condition, ResolvedJavaType type) {
        VMError.shouldNotReachHere("Permitted subclasses cannot be accessed through JNI registrations");
    }

    @Override
    public void registerNestMembers(AccessCondition condition, ResolvedJavaType type) {
        VMError.shouldNotReachHere("Nest members cannot be accessed through JNI registrations");
    }

    @Override
    public void registerSigners(AccessCondition condition, ResolvedJavaType type) {
        VMError.shouldNotReachHere("Signers cannot be accessed through JNI registrations");
    }

    @Override
    public void registerAsSerializable(AccessCondition condition, ResolvedJavaType clazz) {
        VMError.shouldNotReachHere("serializable cannot be set on JNI registrations");
    }
}
