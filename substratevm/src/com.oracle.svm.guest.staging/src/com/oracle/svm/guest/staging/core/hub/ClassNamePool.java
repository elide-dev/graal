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
package com.oracle.svm.guest.staging.core.hub;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;

import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.shared.BuildPhaseProvider.AfterCompilation;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.InitialLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

/**
 * Names of classes whose {@link DynamicHub} has no name {@link String} in the image heap. The names
 * are sorted and front coded: they are stored in buckets of {@link #BUCKET_SIZE} names, the first
 * name of a bucket in full and each following name as the length of the prefix that it shares with
 * its predecessor and the remaining bytes. Class names share long package and outer class prefixes,
 * so this takes a fraction of the space of one {@link String} per class.
 *
 * The pool starts with the number of names, the length of the longest name and the offset of each
 * bucket, all as 4-byte little-endian integers. Names are UTF-8 and lengths are unsigned LEB128.
 *
 * {@link DynamicHub#getName} creates the {@link String} of a pooled name on first use. Names that a
 * profile lists (see {@code -H:ClassNameProfile}) are not pooled.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = InitialLayerOnly.class)
public final class ClassNamePool {
    static final int BUCKET_SIZE = 16;
    private static final int HEADER_INTS = 2;

    /** Set to a file path to write the names that were created at run time on teardown. */
    public static final String PROFILE_PROPERTY = "svm.classNameProfile";

    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) byte[] pool;
    /** Indexed by type id: the index of the name in the pool plus one, or zero. */
    @UnknownObjectField(availability = AfterCompilation.class, canBeNull = true) int[] idByTypeID;
    /** One byte per pooled name: whether its string was created. Allocated on first use. */
    private byte[] created;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ClassNamePool() {
    }

    /** Decides at image build time which names are pooled. Null if no names are pooled. */
    @Platforms(Platform.HOSTED_ONLY.class) //
    public static java.util.function.Predicate<String> hostedPooled;

    @Platforms(Platform.HOSTED_ONLY.class)
    public static boolean isPooledHosted(String name) {
        return hostedPooled != null && hostedPooled.test(name);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static ClassNamePool singleton() {
        return ImageSingletons.lookup(ClassNamePool.class);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void setHosted(byte[] hostedPool, int[] hostedIdByTypeID) {
        this.pool = hostedPool;
        this.idByTypeID = hostedIdByTypeID;
    }

    /** Not inlined, which also keeps it out of runtime-compiled code. */
    @NeverInline("Slow path that allocates")
    static String materialize(DynamicHub hub) {
        ClassNamePool singleton = singleton();
        int[] ids = singleton.idByTypeID;
        int typeID = hub.getTypeID();
        int id = (ids != null && typeID >= 0 && typeID < ids.length) ? ids[typeID] - 1 : -1;
        if (id < 0) {
            throw VMError.shouldNotReachHere("Class without a name");
        }
        /* Class names must be interned strings according to the Java specification. */
        String name = decode(singleton.pool, id).intern();
        byte[] marks = singleton.created;
        if (marks == null) {
            marks = new byte[count(singleton.pool)];
            singleton.created = marks;
        }
        marks[id] = 1;
        return name;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static int readInt(byte[] pool, int offset) {
        return (pool[offset] & 0xff) | (pool[offset + 1] & 0xff) << 8 | (pool[offset + 2] & 0xff) << 16 | (pool[offset + 3] & 0xff) << 24;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    static int count(byte[] pool) {
        return readInt(pool, 0);
    }

    /** The size of the buffer that {@link #decodeTo} needs for logging. Longer names are cut. */
    public static final int LOG_BUFFER_SIZE = 512;

    /**
     * Writes the pooled name of {@code hub} to {@code dest} without allocating.
     *
     * @return the number of bytes written, at most {@code capacity}
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int decodeTo(DynamicHub hub, Pointer dest, int capacity) {
        ClassNamePool singleton = singleton();
        byte[] pool = singleton.pool;
        int[] ids = singleton.idByTypeID;
        int typeID = hub.getTypeID();
        int id = (ids != null && typeID >= 0 && typeID < ids.length) ? ids[typeID] - 1 : -1;
        if (id < 0) {
            return 0;
        }
        int bucketCount = (count(pool) + BUCKET_SIZE - 1) / BUCKET_SIZE;
        int pos = Integer.BYTES * (HEADER_INTS + bucketCount) + readInt(pool, Integer.BYTES * (HEADER_INTS + id / BUCKET_SIZE));
        int length = 0;
        for (int i = 0; i <= id % BUCKET_SIZE; i++) {
            int shared = 0;
            if (i > 0) {
                int shift = 0;
                byte b;
                do {
                    b = pool[pos++];
                    shared |= (b & 0x7f) << shift;
                    shift += 7;
                } while (b < 0);
            }
            int rest = 0;
            int shift = 0;
            byte b;
            do {
                b = pool[pos++];
                rest |= (b & 0x7f) << shift;
                shift += 7;
            } while (b < 0);
            for (int k = 0; k < rest && shared + k < capacity; k++) {
                dest.writeByte(shared + k, pool[pos + k]);
            }
            pos += rest;
            length = (shared + rest < capacity) ? shared + rest : capacity;
        }
        return length;
    }

    static String decode(byte[] pool, int id) {
        int count = count(pool);
        assert id >= 0 && id < count;
        byte[] buffer = new byte[readInt(pool, Integer.BYTES)];
        int bucketCount = (count + BUCKET_SIZE - 1) / BUCKET_SIZE;
        int dataStart = Integer.BYTES * (HEADER_INTS + bucketCount);
        int pos = dataStart + readInt(pool, Integer.BYTES * (HEADER_INTS + id / BUCKET_SIZE));
        int length = 0;
        for (int i = 0; i <= id % BUCKET_SIZE; i++) {
            int shared = 0;
            if (i > 0) {
                int shift = 0;
                byte b;
                do {
                    b = pool[pos++];
                    shared |= (b & 0x7f) << shift;
                    shift += 7;
                } while (b < 0);
            }
            int rest = 0;
            int shift = 0;
            byte b;
            do {
                b = pool[pos++];
                rest |= (b & 0x7f) << shift;
                shift += 7;
            } while (b < 0);
            System.arraycopy(pool, pos, buffer, shared, rest);
            pos += rest;
            length = shared + rest;
        }
        return new String(buffer, 0, length, StandardCharsets.UTF_8);
    }

    /** Writes the names that were created at run time, one per line. */
    public static void writeProfile(String path) throws IOException {
        ClassNamePool singleton = singleton();
        byte[] marks = singleton.created;
        try (FileOutputStream out = new FileOutputStream(path)) {
            if (marks != null) {
                for (int id = 0; id < marks.length; id++) {
                    if (marks[id] != 0) {
                        out.write(decode(singleton.pool, id).getBytes(StandardCharsets.UTF_8));
                        out.write('\n');
                    }
                }
            }
        }
    }

    /** Writes the profile on teardown when {@link #PROFILE_PROPERTY} is set. */
    public static final class ProfileHook implements com.oracle.svm.guest.staging.jdk.RuntimeSupport.Hook {
        @Override
        public void execute(boolean isFirstIsolate) {
            String path = System.getProperty(PROFILE_PROPERTY);
            if (path != null) {
                try {
                    writeProfile(path);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    /** Encodes sorted names. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static byte[] encode(String[] sortedNames) {
        int count = sortedNames.length;
        int bucketCount = (count + BUCKET_SIZE - 1) / BUCKET_SIZE;
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
        int[] bucketOffsets = new int[bucketCount];
        int maxLength = 0;
        byte[] previous = null;
        for (int id = 0; id < count; id++) {
            byte[] bytes = sortedNames[id].getBytes(StandardCharsets.UTF_8);
            maxLength = Math.max(maxLength, bytes.length);
            int shared = 0;
            if (id % BUCKET_SIZE == 0) {
                bucketOffsets[id / BUCKET_SIZE] = data.size();
            } else {
                int limit = Math.min(bytes.length, previous.length);
                while (shared < limit && bytes[shared] == previous[shared]) {
                    shared++;
                }
                writeUnsigned(data, shared);
            }
            writeUnsigned(data, bytes.length - shared);
            data.write(bytes, shared, bytes.length - shared);
            previous = bytes;
        }
        java.nio.ByteBuffer result = java.nio.ByteBuffer.allocate(Integer.BYTES * (HEADER_INTS + bucketCount) + data.size()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        result.putInt(count).putInt(maxLength);
        for (int offset : bucketOffsets) {
            result.putInt(offset);
        }
        result.put(data.toByteArray());
        return result.array();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static void writeUnsigned(java.io.ByteArrayOutputStream out, int value) {
        int v = value;
        while (v >= 0x80) {
            out.write((v & 0x7f) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }
}
