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
package com.oracle.svm.hosted.code;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import com.oracle.graal.pointsto.heap.ImageHeapInstance;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;

/**
 * Reverse lookup for live heap references with a known static root. A path identifies an object,
 * never its contents. The graph supplies the live constant for relocation. No field name or
 * object reference is read from the archive.
 */
final class RoteHeapPaths {
    private static final String FACTORY = "Lcom/oracle/truffle/api/library/LibraryFactory;";
    private static final String INTEROP = "Lcom/oracle/truffle/api/interop/InteropLibraryGen;";
    private static final String DISPATCH = "Lcom/oracle/truffle/api/library/DynamicDispatchLibrary;";
    private static final String UNCACHED_DISPATCH = "Lcom/oracle/truffle/api/library/DynamicDispatchLibraryGen$UncachedDispatch;";
    private static final String MAP = "Ljava/util/concurrent/ConcurrentHashMap;";

    private final HostedUniverse universe;
    private volatile Map<JavaConstant, Path> paths;

    RoteHeapPaths(HostedUniverse universe) {
        this.universe = universe;
    }

    private record Path(HostedField root, HostedField member) {
        boolean write(DataOutputStream out) throws IOException {
            out.writeUTF("svm.heap.path.1");
            if (!CompilationGraphFingerprint.writeType(out, root.getDeclaringClass()) ||
                            !CompilationGraphFingerprint.writeType(out, root.getDeclaringClass().getSuperclass())) {
                return false;
            }
            // A folded field can have no storage slot. The owner and declared types were
            // checked during discovery. The leaf type is already in the heap dictionary.
            out.writeUTF(root.getName());
            out.writeInt(root.getModifiers());
            out.writeBoolean(member != null);
            if (member != null) {
                if (!CompilationGraphFingerprint.writeType(out, member.getType())) {
                    return false;
                }
                out.writeUTF(member.getName());
                out.writeInt(member.getModifiers());
            }
            return true;
        }
    }

    boolean write(DataOutputStream out, ImageHeapInstance object, HostedType type, ConstantReflectionProvider reflection) throws IOException {
        String descriptor = JVMCIReflectionUtil.getTypeDescriptor(type);
        if (reflection.getClass() != HostedConstantReflectionProvider.class || !(isFactory(type) || MAP.equals(descriptor) || UNCACHED_DISPATCH.equals(descriptor))) {
            return false;
        }
        Map<JavaConstant, Path> index = paths;
        if (index == null) {
            index = initialize(reflection);
        }
        var path = index.get(object);
        return path != null && path.write(out);
    }

    private synchronized Map<JavaConstant, Path> initialize(ConstantReflectionProvider reflection) {
        if (paths != null) {
            return paths;
        }
        Map<String, HostedField> roots = new HashMap<>();
        var members = new ArrayList<HostedField>();
        // Hosted layouts can omit folded fields. Use the universe, including fields without
        // locations. Only inspect reachable fields on already initialized factories.
        for (var field : universe.getFields()) {
            if (!field.isReachable() || !candidate(field.getName(), field.getModifiers())) {
                continue;
            }
            var owner = field.getDeclaringClass();
            if (field.isStatic()) {
                if (field.getType().equals(owner) && isFactory(owner) && owner.getWrapped().isReachable() &&
                                owner.getHub().getClassInitializationInfo() != null && owner.isInitialized()) {
                    addUnique(roots, JVMCIReflectionUtil.getTypeDescriptor(owner), field);
                }
            } else if (FACTORY.equals(JVMCIReflectionUtil.getTypeDescriptor(owner))) {
                String expected = isDispatch(field) ? DISPATCH : MAP;
                if (expected.equals(JVMCIReflectionUtil.getTypeDescriptor(field.getType()))) {
                    members.add(field);
                }
            }
        }
        Map<JavaConstant, Path> index = new HashMap<>();
        for (var root : roots.values()) {
            if (root == null) {
                continue;
            }
            var factory = read(reflection, root, null);
            if (factory == null) {
                continue;
            }
            addUnique(index, factory, new Path(root, null));
            for (var member : members) {
                // Many factories share the same dispatcher. Admit exactly one final path
                // to it, without consulting the volatile uncachedDispatch slot.
                if (isDispatch(member) && !INTEROP.equals(JVMCIReflectionUtil.getTypeDescriptor(root.getDeclaringClass()))) {
                    continue;
                }
                if (member.getDeclaringClass().equals(root.getDeclaringClass().getSuperclass())) {
                    var value = read(reflection, member, factory);
                    if (value != null) {
                        addUnique(index, value, new Path(root, member));
                    }
                }
            }
        }
        paths = index;
        return index;
    }

    private static boolean isFactory(HostedType type) {
        return type.getSuperclass() != null && Modifier.isFinal(type.getModifiers()) && FACTORY.equals(JVMCIReflectionUtil.getTypeDescriptor(type.getSuperclass()));
    }

    private static boolean isDispatch(HostedField field) {
        return field.getName().equals("dispatchLibrary");
    }

    static boolean candidate(String name, int modifiers) {
        if (!Modifier.isPrivate(modifiers) || !Modifier.isFinal(modifiers)) {
            return false;
        }
        if (Modifier.isStatic(modifiers)) {
            return name.equals("INSTANCE");
        }
        return name.equals("uncachedCache") || name.equals("cachedCache") || name.equals("exportCache") || name.equals("dispatchLibrary");
    }

    private static ImageHeapInstance read(ConstantReflectionProvider reflection, HostedField field, JavaConstant receiver) {
        if (field.isValueAvailable(receiver)) {
            var value = reflection.readFieldValue(field, receiver);
            if (value instanceof ImageHeapInstance instance && (isDispatch(field) ? UNCACHED_DISPATCH.equals(JVMCIReflectionUtil.getTypeDescriptor(instance.getType()))
                            : instance.getType().equals(field.getType().getWrapped()))) {
                return (ImageHeapInstance) CompressibleConstant.uncompress(instance);
            }
        }
        return null;
    }

    /** Duplicate owner descriptors or multiple paths to one snapshot object are ambiguous. */
    static <K, V> void addUnique(Map<K, V> index, K key, V value) {
        index.put(key, index.containsKey(key) ? null : value);
    }
}
