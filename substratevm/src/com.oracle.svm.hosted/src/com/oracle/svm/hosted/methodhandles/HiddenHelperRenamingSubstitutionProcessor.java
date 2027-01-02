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
package com.oracle.svm.hosted.methodhandles;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Member;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.oracle.graal.pointsto.infrastructure.SubstitutionProcessor;
import com.oracle.graal.pointsto.meta.BaseLayerType;
import com.oracle.svm.hosted.annotation.CustomSubstitutionType;
import com.oracle.svm.hosted.lambda.LambdaParser;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.bytecode.BytecodeStream;
import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.util.Digest;
import jdk.vm.ci.meta.ConstantPool;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.UnresolvedJavaType;

/** Name JDK-generated concatenation and type switch helpers independently of their VM addresses. */
final class HiddenHelperRenamingSubstitutionProcessor extends SubstitutionProcessor {
    private static final String SWITCH = "$$TypeSwitch";
    private static final String CONCAT = "Ljava/lang/String$$StringConcat";

    private final ConcurrentMap<ResolvedJavaType, HelperType> substitutions = new ConcurrentHashMap<>();
    private final Set<String> names = ConcurrentHashMap.newKeySet();

    @Override
    public ResolvedJavaType lookup(ResolvedJavaType type) {
        String name = type.getName();
        int suffix = name.lastIndexOf(".0x");
        if (suffix < 0 || type instanceof BaseLayerType || type instanceof HelperType) {
            return type;
        }
        String base = name.substring(0, suffix);
        if (!(base.equals(CONCAT) || base.endsWith(SWITCH)) || !type.isHidden()) {
            return type;
        }
        return substitutions.computeIfAbsent(type, original -> {
            String site = base.endsWith(SWITCH) ? switchSite(original, base.substring(0, base.length() - SWITCH.length())) : null;
            String digest = site != null ? Digest.digestAsHex(site) : structuralDigest(original, base);
            if (digest != null) {
                String stable = base + ".0x" + digest + ";";
                if (names.add(stable)) {
                    return new HelperType(original, stable);
                }
            }
            // Keep a distinct VM name for an unknown shape or an indistinguishable duplicate.
            return new HelperType(original, name);
        });
    }

    /**
     * Two switches in one class can have exactly the same bytecode and constants. Look up
     * already linked sites only. Resolving other sites here could run application bootstraps.
     */
    private static String switchSite(ResolvedJavaType type, String owner) {
        ResolvedJavaType host = type.lookupType(UnresolvedJavaType.create(owner + ";"), false);
        if (host == null) {
            return null;
        }
        for (var caller : LambdaParser.allExecutablesDeclaredInClass(host).toList()) {
            byte[] code = caller.getCode();
            if (code == null) {
                continue;
            }
            for (var stream = new BytecodeStream(code); stream.currentBCI() < stream.endBCI(); stream.next()) {
                if (stream.currentBC() == Bytecodes.INVOKEDYNAMIC) {
                    JavaConstant target = caller.getConstantPool().lookupAppendix(stream.readCPI4(), Bytecodes.INVOKEDYNAMIC);
                    if (target != null && references(target, type, new HashSet<>())) {
                        return caller.getName() + caller.getSignature().toMethodDescriptor() + "@" + stream.currentBCI();
                    }
                }
            }
        }
        return null;
    }

    /** Follow direct handles and the bound arguments introduced by switch adaptations. */
    private static boolean references(JavaConstant handle, ResolvedJavaType type, Set<JavaConstant> visited) {
        var providers = GuestAccess.get().getProviders();
        var handleType = providers.getMetaAccess().lookupJavaType(handle);
        if (handleType == null || !providers.getMetaAccess().lookupJavaType(MethodHandle.class).isAssignableFrom(handleType) || !visited.add(handle)) {
            return false;
        }
        for (var field : handleType.getInstanceFields(true)) {
            if (field.getName().equals("member")) {
                JavaConstant value = providers.getConstantReflection().readFieldValue(field, handle);
                Member member = providers.getSnippetReflection().asObject(Member.class, value);
                if (member != null && type.equals(providers.getMetaAccess().lookupJavaType(member.getDeclaringClass()))) {
                    return true;
                }
            } else if (field.getName().startsWith("argL")) {
                JavaConstant value = providers.getConstantReflection().readFieldValue(field, handle);
                if (value != null && !value.isNull() && references(value, type, visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Concat helpers can be shared across call sites. Include the recipe as well as the code. */
    private static String structuralDigest(ResolvedJavaType type, String base) {
        var methods = type.getDeclaredMethods(false);
        if (methods.length == 0) {
            return null;
        }
        ConstantPool pool = methods[0].getConstantPool();
        StringBuilder key = new StringBuilder();
        String self = base.substring(1) + "+0x";
        for (int i = 1; i < pool.length(); i++) {
            var tag = pool.getTag(i);
            if (tag == ConstantPool.Tag.UTF8) {
                String value = pool.lookupUtf8(i);
                // HotSpot appends a VM address to the hidden class's own constant pool name.
                if (value.startsWith(self)) {
                    value = base;
                }
                key.append(i).append(':').append(value.length()).append(':').append(value);
            }
        }
        Arrays.sort(methods, Comparator.comparing(m -> m.getName() + m.getSignature().toMethodDescriptor()));
        for (var method : methods) {
            byte[] code = method.getCode();
            if (code == null) {
                return null;
            }
            key.append(':');
            HexFormat.of().formatHex(key, code);
        }
        return Digest.digestAsHex(key.toString());
    }

    private static final class HelperType extends CustomSubstitutionType {
        private final String name;

        HelperType(ResolvedJavaType original, String name) {
            super(original);
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }
    }
}
