/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.graal.hosted.runtimecompilation;

import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.util.GuestAccess;

/**
 * A deterministic namespace for hosted objects. The creator supplies an immutable semantic key
 * or a reproducible task-local ordinal before publishing the object. Scheduling, allocation
 * addresses and the order in which other tasks request hashes do not participate.
 *
 * Hashes are hints, never object identifiers. JVMCI preserves an existing hash if another caller
 * already observed the object. Do not modify an existing hash or rebuild collections on a miss.
 */
record HostedIdentityDomain(int seed) {
    HostedIdentityDomain(String name) {
        this(name.hashCode());
    }

    HostedIdentityDomain child(String name) {
        return new HostedIdentityDomain(hashFor(name.hashCode()));
    }

    int hashFor(int key) {
        return IdentityHashCodeSupport.identityHashCodeFromValueHash(31 * seed + key);
    }

    boolean install(Object object, int key) {
        int requested = hashFor(key);
        GuestAccess access = GuestAccess.get();
        var constant = access.getSnippetReflection().forObject(object);
        return access.getProviders().getConstantReflection().makeIdentityHashCode(constant, requested) == requested;
    }
}
