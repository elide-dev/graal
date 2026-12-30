/*
 * Copyright (c) 2015, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.threadlocal;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.LocationIdentity;

import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.guest.staging.core.heap.UnknownPrimitiveField;
import com.oracle.svm.shared.BuildPhaseProvider.ReadyForCompilation;
import com.oracle.svm.shared.BuilderInvoked;

/** Runtime thread-local descriptors in increasing offset order, shared by all image layers. */
public class VMThreadLocalTable {
    @UnknownObjectField(availability = ReadyForCompilation.class) //
    private Entry[] entries;

    @Platforms(Platform.HOSTED_ONLY.class)
    public VMThreadLocalTable() {
    }

    public static Entry[] entries() {
        return ImageSingletons.lookup(VMThreadLocalTable.class).entries;
    }

    @BuilderInvoked
    @Platforms(Platform.HOSTED_ONLY.class)
    public void setEntries(Entry[] entries) {
        this.entries = entries;
    }

    /** Both kinds of compiler identities denote slots in an off-heap IsolateThread. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static boolean isThreadLocalLocation(LocationIdentity location) {
        return location instanceof FastThreadLocal.FastThreadLocalLocationIdentity || location instanceof LocalIdentity;
    }

    public static int getOffset(FastThreadLocal threadLocal) {
        for (Entry entry : entries()) {
            if (threadLocal.getLocationIdentity().equals(entry.locationIdentity)) {
                return entry.offset;
            }
        }
        return -1;
    }

    /**
     * The compiler can extend this descriptor when it shares a VM with the guest. In an isolated
     * build, only these fields are published to the guest. The collector scans each descriptor
     * on discovery and fills in the layout once it has assigned every thread local an offset.
     */
    public static class Entry {
        public final Class<? extends FastThreadLocal> threadLocalClass;
        public final LocationIdentity locationIdentity;
        public final String name;
        @UnknownPrimitiveField(availability = ReadyForCompilation.class) public int offset = -1;
        @UnknownPrimitiveField(availability = ReadyForCompilation.class) public int sizeInBytes = -1;

        @Platforms(Platform.HOSTED_ONLY.class)
        public Entry(FastThreadLocal threadLocal) {
            this(threadLocal.getClass(), threadLocal.getName(), threadLocal.getLocationIdentity());
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        public Entry(Class<? extends FastThreadLocal> threadLocalClass, String name) {
            this(threadLocalClass, name, new LocalIdentity(name));
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        private Entry(Class<? extends FastThreadLocal> threadLocalClass, String name, LocationIdentity locationIdentity) {
            this.threadLocalClass = threadLocalClass;
            this.name = name;
            this.locationIdentity = locationIdentity;
        }

        @BuilderInvoked
        @Platforms(Platform.HOSTED_ONLY.class)
        public void setLayout(int offset, int sizeInBytes) {
            assert this.offset == -1 && this.sizeInBytes == -1;
            this.offset = offset;
            this.sizeInBytes = sizeInBytes;
        }
    }

    /** An identity for a local that has a FastThreadLocal key only in the other context. */
    private static final class LocalIdentity extends LocationIdentity {
        private final String name;

        LocalIdentity(String name) {
            this.name = name;
        }

        @Override
        public boolean isImmutable() {
            return false;
        }

        @Override
        public String toString() {
            return "FastThreadLocal:" + name;
        }
    }
}
