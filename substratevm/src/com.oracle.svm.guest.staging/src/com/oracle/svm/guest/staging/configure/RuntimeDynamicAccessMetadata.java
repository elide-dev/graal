/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.svm.guest.staging.configure;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.TypeReachabilityCondition;

import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.shared.meta.GuestTypeReachabilityCondition;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;

/**
 * The dynamic access metadata for some value that can be accessed at run time. Contains a set of
 * {@link #conditions} that dictate whether the value (e.g., a resource) should be accessible; also
 * tracks whether the value is present because it was preserved.
 * <p>
 * If any of the {@link #conditions} is satisfied then the whole set becomes also
 * {@link #satisfied}. {@link RuntimeDynamicAccessMetadata}s can be created at build time
 * {@link #createHosted(AccessCondition,boolean)} and stored to the image heap, or it can be encoded
 * ({@link #getTypesForEncoding(Function, Function)} and later decoded at run time
 * ({@link #createDecoded(Object[], boolean)}. The current implementation does not cache
 * {@link #conditions}, although this will be implemented in the future (GR-49526)
 */
public class RuntimeDynamicAccessMetadata {

    private final Object[] conditions;
    private volatile boolean satisfied;
    private final boolean preserved;

    @Platforms(Platform.HOSTED_ONLY.class) //
    private static final ConcurrentHashMap<MetadataKey, RuntimeDynamicAccessMetadata> INTERNED = new ConcurrentHashMap<>();

    public static RuntimeDynamicAccessMetadata emptySet(boolean preserved) {
        return alwaysAvailable(preserved);
    }

    public static RuntimeDynamicAccessMetadata alwaysAvailable(boolean preserved) {
        return preserved ? AlwaysAvailableRuntimeDynamicAccessMetadata.ALWAYS_AVAILABLE_PRESERVED : AlwaysAvailableRuntimeDynamicAccessMetadata.ALWAYS_AVAILABLE_NOT_PRESERVED;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static RuntimeDynamicAccessMetadata createHosted(AccessCondition condition, boolean preserved) {
        return addCondition(null, condition, preserved);
    }

    /**
     * Returns metadata with {@code cnd} merged in. Existing always-available metadata remains
     * always available: adding a condition to something that is already unconditional must not
     * narrow its availability. If any merged registration is non-preserved, the resulting metadata
     * is non-preserved.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static RuntimeDynamicAccessMetadata addCondition(RuntimeDynamicAccessMetadata current, AccessCondition cnd, boolean preserved) {
        VMError.guarantee(cnd instanceof TypeReachabilityCondition || cnd instanceof GuestTypeReachabilityCondition, "Invalid type reachability condition.");
        boolean mergedPreserved = current == null ? preserved : current.preserved && preserved;
        if (cnd == AccessCondition.unconditional() || current != null && current.isAlwaysAvailable()) {
            return alwaysAvailable(mergedPreserved);
        }
        Object newRuntimeCondition = createRuntimeCondition(cnd);
        Object[] mergedConditions;
        if (current == null || current.conditions == null || current.conditions.length == 0) {
            mergedConditions = new Object[]{newRuntimeCondition};
        } else {
            Object[] oldConditions = current.conditions;
            for (Object oldCondition : oldConditions) {
                if (oldCondition.equals(newRuntimeCondition)) {
                    return current.preserved == mergedPreserved ? current : intern(oldConditions, mergedPreserved);
                }
            }
            mergedConditions = Arrays.copyOf(oldConditions, oldConditions.length + 1);
            mergedConditions[oldConditions.length] = newRuntimeCondition;
        }
        return intern(mergedConditions, mergedPreserved);
    }

    public boolean isAlwaysAvailable() {
        return conditions == null;
    }

    /**
     * Returns metadata that is available whenever either input metadata is available. This is used
     * when the same value is registered multiple times and the runtime should honor the union of
     * all registrations. If any merged registration is non-preserved, the resulting metadata is
     * non-preserved.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static RuntimeDynamicAccessMetadata merge(RuntimeDynamicAccessMetadata current, RuntimeDynamicAccessMetadata additional) {
        if (current == null) {
            return additional;
        } else if (additional == null) {
            return current;
        }
        boolean mergedPreserved = current.preserved && additional.preserved;
        if (current.isAlwaysAvailable() || additional.isAlwaysAvailable()) {
            return alwaysAvailable(mergedPreserved);
        }
        Object[] mergedConditions = Arrays.copyOf(current.conditions, current.conditions.length + additional.conditions.length);
        int mergedLength = current.conditions.length;
        for (Object additionalCondition : additional.conditions) {
            boolean seen = false;
            for (Object currentCondition : current.conditions) {
                if (currentCondition.equals(additionalCondition)) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                mergedConditions[mergedLength++] = additionalCondition;
            }
        }
        if (mergedLength < mergedConditions.length) {
            mergedConditions = Arrays.copyOf(mergedConditions, mergedLength);
        }
        return intern(mergedConditions, mergedPreserved);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public <T> EconomicSet<T> getTypesForEncoding(Function<Class<?>, T> fromClass, Function<GuestTypeReachabilityCondition, T> fromGuest) {
        if (conditions == null || satisfied) {
            return EconomicSet.emptySet();
        }
        EconomicSet<T> types = EconomicSet.create();
        for (Object condition : conditions) {
            types.add(condition instanceof Class<?> type ? fromClass.apply(type) : fromGuest.apply((GuestTypeReachabilityCondition) condition));
        }
        return types;
    }

    public static RuntimeDynamicAccessMetadata unmodifiableEmptyMetadata() {
        return UnmodifiableRuntimeDynamicAccessMetadata.UNMODIFIABLE_EMPTY_METADATA;
    }

    public static RuntimeDynamicAccessMetadata createDecoded(Object[] conditions, boolean preserved) {
        if (conditions == null || conditions.length == 0) {
            return alwaysAvailable(preserved);
        }
        return new RuntimeDynamicAccessMetadata(canonicalConditions(conditions), preserved);
    }

    /**
     * Checks if any of the conditions has been satisfied. Once a condition becomes satisfied, the
     * result is cached. This code can be concurrently executed, however there are no concurrency
     * primitives beyond the volatile cache. The implementation relies on the fact that checking if a
     * condition is satisfied is an idempotent operation.
     *
     * @return <code>true</code> if any of the elements is satisfied.
     */
    public boolean satisfied() {
        boolean result = satisfied;
        if (!result) {
            final var localConditions = conditions;
            if (localConditions == null) {
                satisfied = result = true;
            } else {
                for (Object condition : localConditions) {
                    if (isSatisfied(condition)) {
                        satisfied = result = true;
                        break;
                    }
                }
            }
        }

        if (GuestStagingDependencyBridge.singleton().trackUnsatisfiedTypeReachedConditions() && !result) {
            LogUtils.info("Unsatisfied runtime conditions reachable at build-time: " + Arrays.toString(conditions));
            new Exception().printStackTrace(System.out);
            return true;
        }

        return result;
    }

    /*
     * Used in snippets, returns true only if the condition was already satisfied beforehand.
     */
    public final boolean isKnownSatisfied() {
        return satisfied;
    }

    /**
     * A member can be queried under any of its registrations. Reading a field or invoking an
     * executable requires a registration that also grants access.
     */
    public RuntimeDynamicAccessMetadata queryConditions() {
        return this;
    }

    public RuntimeDynamicAccessMetadata withQueryConditions(RuntimeDynamicAccessMetadata queryMetadata) {
        if (Arrays.equals(conditions, queryMetadata.conditions)) {
            return this;
        }
        return new MemberAccessMetadata(this, queryMetadata);
    }

    private static final class MemberAccessMetadata extends RuntimeDynamicAccessMetadata {
        private final RuntimeDynamicAccessMetadata queryMetadata;

        MemberAccessMetadata(RuntimeDynamicAccessMetadata access, RuntimeDynamicAccessMetadata queryMetadata) {
            super(access.conditions, access.preserved);
            this.queryMetadata = queryMetadata;
        }

        @Override
        public RuntimeDynamicAccessMetadata queryConditions() {
            return queryMetadata;
        }
    }

    public boolean isPreserved() {
        return preserved;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public RuntimeDynamicAccessMetadata withPreserved(boolean newPreserved) {
        if (preserved == newPreserved) {
            return this;
        }
        return conditions == null ? alwaysAvailable(newPreserved) : intern(conditions, newPreserved);
    }

    @Override
    public String toString() {
        String conditionsString = this.conditions == null ? "[]" : Arrays.toString(this.conditions);
        return conditionsString + " = " + satisfied;
    }

    private RuntimeDynamicAccessMetadata(Object[] conditions, boolean preserved) {
        this.conditions = conditions == null || conditions.length == 0 ? null : conditions;
        this.satisfied = this.conditions == null;
        this.preserved = preserved;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static RuntimeDynamicAccessMetadata intern(Object[] conditions, boolean preserved) {
        Object[] canonicalConditions = Arrays.copyOf(conditions, conditions.length);
        Arrays.sort(canonicalConditions, (a, b) -> conditionName(a).compareTo(conditionName(b)));
        MetadataKey key = new MetadataKey(canonicalConditions, preserved);
        return INTERNED.computeIfAbsent(key, unused -> new RuntimeDynamicAccessMetadata(canonicalConditions, preserved));
    }

    private static Object[] canonicalConditions(Object[] conditions) {
        Object[] result = Arrays.copyOf(conditions, conditions.length);
        Arrays.sort(result, (a, b) -> ((Class<?>) a).getName().compareTo(((Class<?>) b).getName()));
        return result;
    }

    private record MetadataKey(Object[] conditions, boolean preserved) {
        @Override
        public boolean equals(Object obj) {
            return obj instanceof MetadataKey other && preserved == other.preserved && Arrays.equals(conditions, other.conditions);
        }

        @Override
        public int hashCode() {
            return 31 * Boolean.hashCode(preserved) + Arrays.hashCode(conditions);
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static String conditionName(Object condition) {
        return condition instanceof Class<?> type ? type.getName() : ((GuestTypeReachabilityCondition) condition).typeName();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static Object createRuntimeCondition(AccessCondition cnd) {
        if (cnd instanceof GuestTypeReachabilityCondition resolved) {
            VMError.guarantee(resolved.runtimeChecked(), "A build-time condition must be resolved before encoding.");
            return resolved;
        }
        TypeReachabilityCondition condition = (TypeReachabilityCondition) cnd;
        VMError.guarantee(!condition.isAlwaysTrue() && condition.isRuntimeChecked(), "Expected a runtime condition.");
        return condition.getType();
    }

    private static boolean isSatisfied(Object condition) {
        if (condition instanceof Class<?> typeReachedCondition) {
            return DynamicHub.fromClass(typeReachedCondition).isReached();
        } else {
            throw VMError.shouldNotReachHere("Only typeReached condition is supported.");
        }
    }

    public static final class UnmodifiableRuntimeDynamicAccessMetadata extends RuntimeDynamicAccessMetadata {
        private static final RuntimeDynamicAccessMetadata UNMODIFIABLE_EMPTY_METADATA = new UnmodifiableRuntimeDynamicAccessMetadata(new Object[0]);

        private UnmodifiableRuntimeDynamicAccessMetadata(Object[] conditions) {
            super(conditions, false);
        }
    }

    public static final class AlwaysAvailableRuntimeDynamicAccessMetadata extends RuntimeDynamicAccessMetadata {
        private static final RuntimeDynamicAccessMetadata ALWAYS_AVAILABLE_NOT_PRESERVED = new AlwaysAvailableRuntimeDynamicAccessMetadata(false);
        private static final RuntimeDynamicAccessMetadata ALWAYS_AVAILABLE_PRESERVED = new AlwaysAvailableRuntimeDynamicAccessMetadata(true);

        private AlwaysAvailableRuntimeDynamicAccessMetadata(boolean preserved) {
            super(null, preserved);
        }
    }
}
