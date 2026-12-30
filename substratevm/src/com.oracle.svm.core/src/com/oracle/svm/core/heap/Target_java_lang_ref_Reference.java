/*
 * Copyright (c) 2014, 2020, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.heap;

import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.util.function.BooleanSupplier;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Delete;
import com.oracle.svm.core.annotate.Inject;
import com.oracle.svm.core.annotate.KeepOriginal;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.annotate.TargetElement;
import com.oracle.svm.core.jdk.OpenJDK;
import com.oracle.svm.guest.staging.core.heap.UnknownClass;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIFieldValueTransformer;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.nodes.java.ReachabilityFenceNode;
import jdk.vm.ci.meta.JavaConstant;

/**
 * Substitution of {@link Reference}, which is the abstract base class of all non-strong reference
 * classes, the basis of the cleaner mechanism, and subject to special treatment by the garbage
 * collector.
 * <p>
 * Implementation methods are in the separate class {@link ReferenceInternals} because
 * {@link Reference} can be subclassed and subclasses could otherwise inadvertently override
 * injected methods by declaring methods with identical names and signatures.
 * <p>
 * This class serves three purposes:
 * <ul>
 * <li>It has a {@linkplain #referent reference to an object,} which is excluded from the reference
 * map. If the object is not otherwise strongly reachable, the garbage collector can choose to
 * reclaim it and will then set our reference (and possibly others) to {@code null}.
 * <li>It has {@linkplain #discovered linkage} to become part of a linked list of reference objects
 * that are discovered during garbage collection, when allocation is restricted, or become part of a
 * linked list of reference objects which are pending to be added to a reference queue.
 * <li>It has {@linkplain #next linkage} to optionally become part of a {@linkplain #queue linked
 * reference queue,} which is used to clean up resources associated with reclaimed objects.
 * </ul>
 */
@UnknownClass
@TargetClass(Reference.class)
@Substitute
public final class Target_java_lang_ref_Reference<T> {
    @Inject @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.FieldOffset, name = ReferenceInternals.REFERENT_FIELD_NAME, declClass = Target_java_lang_ref_Reference.class) //
    static long referentFieldOffset;

    @Inject @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.FieldOffset, name = "queue", declClass = Target_java_lang_ref_Reference.class) //
    static long queueFieldOffset;

    @Inject @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.FieldOffset, name = "next", declClass = Target_java_lang_ref_Reference.class) //
    static long nextFieldOffset;

    @Inject @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.FieldOffset, name = "discovered", declClass = Target_java_lang_ref_Reference.class) //
    static long discoveredFieldOffset;

    /**
     * The object we reference. The field must not be in the regular reference map since we do all
     * the garbage collection support manually. The garbage collector performs Pointer-level access
     * to the field. This is fine from the point of view of the static analysis, because the field
     * stores by the garbage collector do not change the type of the referent.
     *
     * {@link Target_java_lang_ref_Reference#clear0()} may set this field to null.
     */
    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Custom, declClassName = "com.oracle.svm.core.heap.ComputeReferenceValue") //
    @ExcludeFromReferenceMap(reason = "The GC processes this field manually.") //
    T referent;

    @SuppressWarnings("unused") //
    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) //
    @ExcludeFromReferenceMap(reason = "The GC processes this field manually.") //
    transient Target_java_lang_ref_Reference<?> discovered;

    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Custom, declClassName = "com.oracle.svm.core.heap.ComputeQueueValue") //
    volatile Target_java_lang_ref_ReferenceQueue<? super T> queue;

    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) //
    volatile Reference<?> next;

    @Substitute
    Target_java_lang_ref_Reference(T referent) {
        this(referent, null);
    }

    @Substitute
    @Uninterruptible(reason = "The initialization of the fields must be atomic with respect to collection.")
    Target_java_lang_ref_Reference(T referent, Target_java_lang_ref_ReferenceQueue<? super T> queue) {
        this.referent = referent;
        this.queue = (queue == null) ? Target_java_lang_ref_ReferenceQueue.NULL_QUEUE : queue;
    }

    @Substitute
    T get() {
        // Route through ReferenceInternals.getReferent so that the read keeps the referent alive
        // under concurrent-marking collectors (Shenandoah). This is a no-op for STW collectors such
        // as the Serial GC, which inherit Heap.keepReferentAlive()'s default. SoftReference and
        // WeakReference inherit this get(); PhantomReference overrides get() to return null.
        return ReferenceInternals.getReferent(ReferenceInternals.uncast(this));
    }

    @Substitute
    @TargetElement(onlyWith = OpenJDK.class)
    @SuppressWarnings("unchecked")
    private T get0() {
        /* Use the regular referent field access so the selected GC's read barrier is applied. */
        return (T) ReferenceInternals.getReferent(SubstrateUtil.cast(this, Reference.class));
    }

    @KeepOriginal
    native void clear();

    @Substitute
    private void clear0() {
        ReferenceInternals.clear(SubstrateUtil.cast(this, Reference.class));
    }

    @KeepOriginal
    native void clearImpl();

    @KeepOriginal
    native boolean refersToImpl(T obj);

    @KeepOriginal
    public native boolean refersTo(T obj);

    @Substitute
    boolean refersTo0(Object obj) {
        return ReferenceInternals.refersTo(SubstrateUtil.cast(this, Reference.class), obj);
    }

    @KeepOriginal
    native boolean enqueue();

    @KeepOriginal
    native boolean isEnqueued();

    /** May be used by {@code JavaLangRefAccess} via {@code SharedSecrets}. */
    @Substitute
    static boolean waitForReferenceProcessing() throws InterruptedException {
        return ReferenceInternals.waitForReferenceProcessing();
    }

    @Override
    @KeepOriginal //
    protected native Object clone() throws CloneNotSupportedException;

    /** Intrinsified to a {@link ReachabilityFenceNode}. */
    @Substitute //
    @SuppressWarnings("unused")
    static void reachabilityFence(Object ref) {
        throw VMError.shouldNotReachHere("Unreachable, intrinsified during bytecode parsing");
    }

    @KeepOriginal
    native T getFromInactiveFinalReference();

    @Substitute //
    void clearInactiveFinalReference() {
        // assert this instanceof FinalReference;
        assert next != null; // I.e. FinalReference is inactive
        ReferenceInternals.clear(SubstrateUtil.cast(this, Reference.class));
    }
}

/** We provide our own {@link com.oracle.svm.core.heap.ReferenceHandler}. */
@TargetClass(value = Reference.class, innerClass = "ReferenceHandler")
@Delete
final class Target_java_lang_ref_Reference_ReferenceHandler {
}

@Platforms(Platform.HOSTED_ONLY.class)
class ComputeReferenceValue implements JVMCIFieldValueTransformer {
    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        /*
         * Phantom references in the image heap may serve as markers, but never retain a referent.
         * For other references use JVMCI's direct field read. Calling Reference.get() would also
         * invoke user overrides, some of which intentionally throw.
         */
        GuestAccess guest = GuestAccess.get();
        return guest.lookupType(PhantomReference.class).isInstance(receiver) ? JavaConstant.NULL_POINTER
                        : JVMCIReflectionUtil.readInstanceField(receiver, guest.lookupType(Reference.class), ReferenceInternals.REFERENT_FIELD_NAME);
    }
}

@Platforms(Platform.HOSTED_ONLY.class)
class ComputeQueueValue implements JVMCIFieldValueTransformer {
    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        return JVMCIReflectionUtil.readInstanceField(receiver, GuestAccess.get().lookupType(Reference.class), "queue");
    }
}

@Platforms(Platform.HOSTED_ONLY.class)
class NotSerialNotEpsilonGC implements BooleanSupplier {
    @Override
    public boolean getAsBoolean() {
        return !SubstrateOptions.useSerialGC() && !SubstrateOptions.useEpsilonGC();
    }
}
