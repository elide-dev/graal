/*
 * Copyright (c) 2014, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.thread;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

import org.graalvm.word.LocationIdentity;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.gc.shared.graal.NativeGCAllocationSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahHeap;
import com.oracle.svm.core.genscavenge.ThreadLocalAllocation;
import com.oracle.svm.core.graal.code.PendingExceptionStateSupport;
import com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl;
import com.oracle.svm.core.thread.SafepointCheckCounter;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.core.threadlocal.VMThreadLocalInfo;
import com.oracle.svm.guest.staging.core.graal.snippets.StackOverflowRuntimeCalls;
import com.oracle.svm.guest.staging.core.stack.JavaFrameAnchorSupport;
import com.oracle.svm.guest.staging.core.thread.CarrierThreadAccess;
import com.oracle.svm.guest.staging.core.thread.MonitorThreadAccess;
import com.oracle.svm.guest.staging.core.thread.OSThreadLocals;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBytes;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.guest.staging.core.threadlocal.VMThreadLocalTable;
import com.oracle.svm.guest.staging.snippets.ExceptionUnwindRuntimeCalls;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.util.ObservableMap;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Keeps the runtime descriptors in the guest while the compiler assigns the thread-local layout. */
final class GuestVMThreadLocals {
    private final GuestAccess guest = GuestAccess.get();
    final ResolvedJavaType keyType = guest.lookupType(FastThreadLocal.class);
    private final ResolvedJavaType entryType = guest.lookupType(VMThreadLocalTable.Entry.class);
    private final ResolvedJavaMethod fromKey = JVMCIReflectionUtil.getDeclaredConstructor(entryType, keyType);
    private final Map<FastThreadLocal, JavaConstant> guestKeys = new HashMap<>();
    private final Map<JavaConstant, FastThreadLocal> builderKeys = new HashMap<>();
    private final Map<JavaConstant, VMThreadLocalInfo> infosByKey = new ConcurrentHashMap<>();
    private final Map<VMThreadLocalInfo, ResolvedJavaType> valueTypes = new ConcurrentHashMap<>();
    private final ObservableMap<VMThreadLocalInfo, JavaConstant> entries = new ObservableMap<>();

    GuestVMThreadLocals() {
        /*
         * GR-78997: while snippets still supply builder keys, pair them with the exact guest
         * fields. Names are diagnostic and need not be unique. Delete each binding once all
         * accesses to that key originate in guest code.
         */
        if (SubstrateOptions.useSerialGC() || SubstrateOptions.useEpsilonGC()) {
            /* Compiled allocation snippets and the guest slow path must update the same TLAB. */
            bind(ThreadLocalAllocation.getTlabThreadLocal(), ThreadLocalAllocation.class, "regularTLAB");
        } else if (!SubstrateUtil.NATIVE_BUILDER && SubstrateOptions.useShenandoahGC()) {
            // The native CE generator supports Serial targets only. Referencing Shenandoah
            // keys here would reserve its barrier slots in a Serial generator's own thread.
            /* NativeGCAccessedFields publishes the compiler's offsets to the native allocator and barriers. */
            bind(ShenandoahHeap.barrierAndAllocationDataTL, ShenandoahHeap.class, "barrierAndAllocationDataTL");
            bind(ShenandoahHeap.javaThreadTL, ShenandoahHeap.class, "javaThreadTL");
            bind(NativeGCAllocationSupport.podReferenceMapTL, NativeGCAllocationSupport.class, "podReferenceMapTL");
            bind(VMThreads.nextTL, VMThreads.class, "nextTL");
        }
        /* The outlined unwind path loads the holder installed by the guest thread listener. */
        bind(PendingExceptionStateSupport.getThreadLocal(), PendingExceptionStateSupport.class, "pendingExceptionState");
        bind(SafepointCheckCounter.getThreadLocal(), SafepointCheckCounter.class, "valueTL");
        bind(VMThreads.StatusSupport.statusTL, VMThreads.StatusSupport.class, "statusTL");
        bind(VMThreads.IsolateTL, VMThreads.class, "IsolateTL");
        bind(VMThreads.CodeBaseTL, VMThreads.class, "CodeBaseTL");
        bind(CarrierThreadAccess.currentThread, CarrierThreadAccess.class, "currentThread");
        bind(MonitorThreadAccess.currentVThreadId, MonitorThreadAccess.class, "currentVThreadId");
        bind(JavaFrameAnchorSupport.lastAnchorTL, JavaFrameAnchorSupport.class, "lastAnchorTL");
        bind(OSThreadLocals.OSThreadIdTL, OSThreadLocals.class, "OSThreadIdTL");
        bind(OSThreadLocals.OSThreadHandleTL, OSThreadLocals.class, "OSThreadHandleTL");
        bind(StackOverflowCheckImpl.stackBoundaryTL, StackOverflowCheckImpl.class, "stackBoundaryTL");
        bind(StackOverflowRuntimeCalls.yellowZoneStateTL, StackOverflowRuntimeCalls.class, "yellowZoneStateTL");
        bind(ExceptionUnwindRuntimeCalls.currentException, ExceptionUnwindRuntimeCalls.class, "currentException");
        bind(ExceptionUnwindRuntimeCalls.lazyDeoptStubShouldReturnToExceptionHandler, ExceptionUnwindRuntimeCalls.class, "lazyDeoptStubShouldReturnToExceptionHandler");
    }

    private void bind(FastThreadLocal key, Class<?> holder, String field) {
        ResolvedJavaType type = guest.lookupType(holder);
        type.initialize();
        JavaConstant guestKey = JVMCIReflectionUtil.readStaticField(type, field);
        VMError.guarantee(guest.lookupType(key.getClass()).isInstance(guestKey) && key.getName().equals(readName(guestKey)), "Mismatched thread-local field %s.%s", holder, field);
        VMError.guarantee(!guestKeys.containsKey(key) && !builderKeys.containsKey(guestKey), "Duplicate thread-local binding for %s.%s", holder, field);
        guestKeys.put(key, guestKey);
        builderKeys.put(guestKey, key);
    }

    void beforeAnalysis(BeforeAnalysisAccessImpl access) {
        /* Replay keys collected while parsing snippets, then scan each new guest descriptor. */
        OtherReason reason = new OtherReason("VM thread-local descriptor");
        var scanner = access.getUniverse().getHeapScanner();
        entries.addObserver((_, entry) -> scanner.rescanConstant((JavaConstant) entry, reason));
    }

    JavaConstant guestKey(FastThreadLocal key) {
        JavaConstant guestKey = guestKeys.get(key);
        /*
         * A fabricated guest key would give a shared local two different offsets. For example,
         * stack checks in a method prologue must read the boundary set by the guest thread.
         */
        VMError.guarantee(guestKey != null, "Missing guest field binding for compiler thread local %s", key.getName());
        return guestKey;
    }

    JavaConstant guestLocation(LocationIdentity identity) {
        for (var entry : entries.entrySet()) {
            if (entry.getKey().locationIdentity == identity) {
                return JVMCIReflectionUtil.readInstanceField(entry.getValue(), entryType, "locationIdentity");
            }
        }
        for (var entry : guestKeys.entrySet()) {
            if (entry.getKey().getLocationIdentity() == identity) {
                return JVMCIReflectionUtil.readInstanceField(entry.getValue(), keyType, "locationIdentity");
            }
        }
        throw VMError.shouldNotReachHere("Missing guest thread-local location for " + identity);
    }

    /**
     * A runtime snippet stores a VMThreadLocalInfo in its access nodes. Upgrade just those
     * entries before layout so the table and the compiler share one descriptor and offset.
     * The builder already computes the size, so no size supplier belongs in the guest heap.
     */
    synchronized JavaConstant guestInfo(VMThreadLocalInfo info) {
        var infoType = guest.lookupType(VMThreadLocalInfo.class);
        JavaConstant existing = entries.get(info);
        VMError.guarantee(existing != null, "Unknown runtime compiler thread local %s", info.name);
        if (infoType.isInstance(existing)) {
            return existing;
        }
        for (var entry : infosByKey.entrySet()) {
            if (entry.getValue() == info) {
                var create = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), infoType,
                                FastThreadLocal.class, int.class, boolean.class, IntSupplier.class, Class.class);
                JavaConstant valueClass = info.isObject ? guest.getProviders().getConstantReflection().asJavaClass(valueTypes.get(info)) : JavaConstant.NULL_POINTER;
                var result = guest.invoke(create, null, entry.getKey(), JavaConstant.forInt(info.maxOffset), JavaConstant.forBoolean(info.allowFloatingReads), JavaConstant.NULL_POINTER, valueClass);
                entries.put(info, result);
                return result;
            }
        }
        throw VMError.shouldNotReachHere("Missing key for runtime compiler thread local " + info.name);
    }

    VMThreadLocalInfo forBuilderKey(VMThreadLocalCollector collector, FastThreadLocal key) {
        return forKey(collector, guestKey(key), key);
    }

    VMThreadLocalInfo forGuestKey(VMThreadLocalCollector collector, JavaConstant key) {
        FastThreadLocal builderKey = builderKeys.get(key);
        return builderKey == null ? forKey(collector, key, null) : collector.forFastThreadLocal(builderKey);
    }

    private VMThreadLocalInfo forKey(VMThreadLocalCollector collector, JavaConstant key, FastThreadLocal builderKey) {
        VMThreadLocalInfo existing = infosByKey.get(key);
        if (existing != null) {
            return existing;
        }
        collector.checkNotSealed();
        ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(key);
        Class<? extends FastThreadLocal> localClass = localClass(type);
        int maxOffset = JVMCIReflectionUtil.readInstanceField(key, keyType, "maxOffset").asInt();
        boolean floating = JVMCIReflectionUtil.readInstanceField(key, keyType, "allowFloatingReads").asBoolean();
        IntSupplier sizeSupplier = null;
        if (localClass == FastThreadLocalBytes.class) {
            JavaConstant supplier = JVMCIReflectionUtil.readInstanceField(key, type, "sizeSupplier");
            ResolvedJavaMethod getSize = JVMCIReflectionUtil.getUniqueDeclaredMethod(guest.lookupType(IntSupplier.class), "getAsInt");
            sizeSupplier = () -> guest.invoke(getSize, supplier).asInt();
        }
        // A compiled builder's own keys have lost their hosted-only fields. Resolve layout and
        // value types from the actual guest key, including for locals shared with snippets.
        VMThreadLocalInfo info = builderKey == null ? new VMThreadLocalInfo(localClass, readName(key), maxOffset, floating, sizeSupplier)
                        : new VMThreadLocalInfo(builderKey, maxOffset, floating, sizeSupplier, null);
        if (localClass == FastThreadLocalObject.class) {
            JavaConstant valueClass = JVMCIReflectionUtil.readInstanceField(key, type, "valueClass");
            valueTypes.put(info, guest.getProviders().getConstantReflection().asJavaType(valueClass));
        }
        existing = infosByKey.putIfAbsent(key, info);
        if (existing != null) {
            valueTypes.remove(info);
            return existing;
        }
        collector.checkName(info.name);
        entries.put(info, guest.invoke(fromKey, null, key));
        return info;
    }

    private String readName(JavaConstant key) {
        return guest.asHostString(JVMCIReflectionUtil.readInstanceField(key, keyType, "name"));
    }

    private Class<? extends FastThreadLocal> localClass(ResolvedJavaType type) {
        if (type.equals(guest.lookupType(FastThreadLocalBytes.class))) {
            return FastThreadLocalBytes.class;
        }
        for (var candidate : VMThreadLocalInfo.THREAD_LOCAL_CLASSES) {
            if (type.equals(guest.lookupType(candidate))) {
                return candidate;
            }
        }
        throw VMError.shouldNotReachHereUnexpectedInput(type);
    }

    ResolvedJavaType valueType(VMThreadLocalInfo info, MetaAccessProvider metaAccess) {
        if (metaAccess instanceof UniverseMetaAccess wrapped) {
            return wrapped.getUniverse().lookup(valueType(info, wrapped.getWrapped()));
        }
        return valueTypes.get(info);
    }

    Collection<VMThreadLocalInfo> infos() {
        return entries.keySet();
    }

    void installLayout(List<VMThreadLocalInfo> sorted) {
        ResolvedJavaMethod setLayout = JVMCIReflectionUtil.getUniqueDeclaredMethod(entryType, "setLayout", guest.lookupType(int.class), guest.lookupType(int.class));
        JavaConstant[] result = new JavaConstant[sorted.size()];
        for (int i = 0; i < result.length; i++) {
            VMThreadLocalInfo info = sorted.get(i);
            result[i] = entries.get(info);
            guest.invoke(setLayout, result[i], JavaConstant.forInt(info.offset), JavaConstant.forInt(info.sizeInBytes));
        }
        ResolvedJavaType table = guest.lookupType(VMThreadLocalTable.class);
        ResolvedJavaMethod setEntries = JVMCIReflectionUtil.getUniqueDeclaredMethod(table, "setEntries", entryType.getArrayClass());
        guest.invoke(setEntries, GuestImageSingletonSupport.lookup(table), guest.asArrayConstant(entryType, result));
    }
}
