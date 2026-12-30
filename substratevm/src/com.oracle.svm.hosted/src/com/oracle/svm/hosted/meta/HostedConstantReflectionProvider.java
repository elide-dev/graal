/*
 * Copyright (c) 2014, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.meta;

import static com.oracle.svm.shared.util.VMError.shouldNotReachHereAtRuntime;

import java.io.Serializable;
import java.util.Objects;
import java.util.function.Consumer;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.hosted.ameta.AnalysisConstantReflectionProvider;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.debug.DebugCloseable;
import jdk.graal.compiler.replacements.SnippetObjectConstant;
import jdk.vm.ci.meta.Constant;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MemoryAccessProvider;
import jdk.vm.ci.meta.MethodHandleAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaType;

@Platforms(Platform.HOSTED_ONLY.class)
public class HostedConstantReflectionProvider extends AnalysisConstantReflectionProvider {
    // A hosted compilation runs synchronously on one worker. Count queries across provider
    // instances so a snippet or a nested phase cannot hide a fold from the enclosing compilation.
    private static final ThreadLocal<FoldQueries> FOLD_QUERIES = ThreadLocal.withInitial(FoldQueries::new);

    private static final class FoldQueries {
        Consumer<JavaConstant> fieldRead;
        long identityHashes;
        long typeChecks;
    }

    private final HostedUniverse hUniverse;
    private final HostedMetaAccess hMetaAccess;
    private final HostedMemoryAccessProvider hMemoryAccess;

    @SuppressWarnings("this-escape")
    public HostedConstantReflectionProvider(HostedUniverse hUniverse, HostedMetaAccess hMetaAccess, ClassInitializationSupport classInitializationSupport) {
        super(hUniverse.getBigBang().getUniverse(), hUniverse.getBigBang().getMetaAccess(), classInitializationSupport);
        this.hUniverse = hUniverse;
        this.hMetaAccess = hMetaAccess;
        this.hMemoryAccess = new HostedMemoryAccessProvider(hUniverse, hMetaAccess, this);
    }

    /** Number of non-null identity hashes requested by this compiler thread. */
    public static long identityHashQueries() {
        return FOLD_QUERIES.get().identityHashes;
    }

    @Override
    public int identityHashCode(JavaConstant constant) {
        int hash = super.identityHashCode(constant);
        if (!constant.isNull()) {
            FOLD_QUERIES.get().identityHashes++;
        }
        return hash;
    }

    @Override
    public MemoryAccessProvider getMemoryAccessProvider() {
        return hMemoryAccess;
    }

    /** Count late mirror resolutions and reads of image-specific type check metadata. */
    public static long typeCheckQueries() {
        return FOLD_QUERIES.get().typeChecks;
    }

    @Override
    public ResolvedJavaType asJavaType(Constant constant) {
        var type = hUniverse.lookup(super.asJavaType(constant));
        if (type != null) {
            FOLD_QUERIES.get().typeChecks++;
        }
        return type;
    }

    @Override
    public JavaConstant asJavaClass(ResolvedJavaType type) {
        return super.asJavaClass(((HostedType) type).wrapped);
    }

    @Override
    public JavaConstant readFieldValue(ResolvedJavaField field, JavaConstant receiver) {
        return readFieldValueHelper(field, receiver, false);
    }

    /** Same as {@link #readFieldValue}, except that the field value must be available. */
    public JavaConstant readConstantField(ResolvedJavaField field, JavaConstant receiver) {
        return Objects.requireNonNull(readFieldValueHelper(field, receiver, true));
    }

    private JavaConstant readFieldValueHelper(ResolvedJavaField field, JavaConstant receiver, boolean readRelocatableValues) {
        if (receiver instanceof SnippetObjectConstant snippet) {
            /*
             * Snippet counters are constructed by the compiler. Fold their final fields during
             * snippet decoding, so disabled counters disappear before code generation.
             */
            Object object = snippet.asObject(Object.class);
            if (field.isFinal() && !field.isStatic() && HostedSnippetReflectionProvider.isSnippetCounter(object) &&
                            field.getDeclaringClass().toClassName().equals(object.getClass().getName())) {
                Object value = ReflectionUtil.readField(object.getClass(), field.getName(), object);
                return hUniverse.getSnippetReflection().forBoxed(field.getJavaKind(), value);
            }
            return null;
        }
        var hField = (HostedField) field;
        assert checkHub(receiver) : "Receiver " + receiver + " of field " + hField + " read should not be java.lang.Class. Expecting to see DynamicHub here.";
        var value = super.readValue(hField.getWrapped(), receiver, true, readRelocatableValues);
        if (receiver != null && value != null) {
            var observer = FOLD_QUERIES.get().fieldRead;
            if (observer != null) {
                observer.accept(receiver);
            }
        }
        if (receiver != null && value != null && isTypeCheckField(hField.getName())) {
            // Open-world checks embed the two array marker IDs even for dynamic mirrors.
            // These are already in the layout key.
            if (!"interfaceID".equals(hField.getName()) || !isArrayMarker(receiver)) {
                FOLD_QUERIES.get().typeChecks++;
            }
        }
        return value;
    }

    /** Report receivers of successful field reads on this compiler worker, including nested phases. */
    public static DebugCloseable observeFieldReads(Consumer<JavaConstant> observer) {
        var queries = FOLD_QUERIES.get();
        var previous = queries.fieldRead;
        queries.fieldRead = previous == null ? observer : previous.andThen(observer);
        return () -> queries.fieldRead = previous;
    }

    private boolean isArrayMarker(JavaConstant receiver) {
        if (receiver instanceof ImageHeapConstant image && !image.isBackedByHostedObject()) {
            return false;
        }
        var resolved = super.asJavaType(receiver);
        var type = resolved == null ? null : hUniverse.optionalLookup(resolved);
        return type != null && (type.getJavaClass() == Cloneable.class || type.getJavaClass() == Serializable.class);
    }

    private static boolean isTypeCheckField(String name) {
        return switch (name) {
            case "typeCheckStart", "typeCheckRange", "typeCheckSlot", "typeID", "typeIDDepth", "numClassTypes", "numIterableInterfaceTypes",
                            "openTypeWorldTypeCheckSlots", "interfaceID", "arrayDimensions", "arrayElementalType", "openTypeWorldInterfaceHashParam", "openTypeWorldInterfaceHashTable" -> true;
            default -> false;
        };
    }

    private boolean checkHub(JavaConstant constant) {
        if (hMetaAccess.isInstanceOf(constant, Class.class)) {
            JavaConstant receiver = constant instanceof ImageHeapConstant image ? image.getHostedObject() : constant;
            return receiver != null && GuestAccess.get().lookupType(DynamicHub.class).isInstance(receiver);
        }
        return true;
    }

    @Override
    public MethodHandleAccessProvider getMethodHandleAccess() {
        throw shouldNotReachHereAtRuntime(); // ExcludeFromJacocoGeneratedReport
    }
}
