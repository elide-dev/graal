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
package com.oracle.svm.util.dynamicaccess;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeJNIAccessSupport;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;

import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Resolved counterparts of the individual registrations in the SDK reflection registry.
 * Both entry points must share the registry, its access conditions and its sealing point.
 * A guest member may have no corresponding reflection object in the builder VM.
 */
public interface JVMCIRegistrationSupport {
    static JVMCIRegistrationSupport forJNI() {
        return (JVMCIRegistrationSupport) ImageSingletons.lookup(RuntimeJNIAccessSupport.class);
    }

    static Reflection forReflection() {
        return (Reflection) ImageSingletons.lookup(RuntimeReflectionSupport.class);
    }

    /** JNI needs negative lookups for members that do not exist at build time. */
    interface JNI extends JVMCIRegistrationSupport {
        void registerNegativeFieldLookup(ResolvedJavaType type, String fieldName);

        void registerNegativeMethodLookup(ResolvedJavaType type, String name, ResolvedJavaType[] parameterTypes);
    }

    /** Additional operations for core reflection. */
    interface Reflection extends JVMCIRegistrationSupport {
        void registerClassLookupException(AccessCondition condition, String typeName, Throwable exception);

        void registerUnsafeAllocation(AccessCondition condition, boolean preserved, ResolvedJavaType type);

        void registerFieldLookup(AccessCondition condition, boolean preserved, ResolvedJavaType type, String fieldName);

        void registerAllFields(AccessCondition condition, boolean preserved, ResolvedJavaType type, boolean declaredOnly);
    }

    void registerClassLookup(AccessCondition condition, boolean preserved, String typeName);

    void register(AccessCondition condition, boolean preserved, ResolvedJavaType type);

    void register(AccessCondition condition, boolean preserved, ResolvedJavaMethod method);

    void register(AccessCondition condition, boolean finalIsWritable, boolean preserved, ResolvedJavaField field);
}
