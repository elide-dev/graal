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
package com.oracle.graal.pointsto.results;

import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.graal.pointsto.results.StrengthenGraphs.CachedJavaMethodProfile;
import com.oracle.svm.util.GuestAccess;

import jdk.vm.ci.meta.JavaMethodProfile.ProfiledMethod;

public class SyntheticMethodProfileTest {
    private static final Comparator<ProfiledMethod> BY_NAME = Comparator.comparing(item -> item.getMethod().getName());

    private static ProfiledMethod target(String name, double probability) throws ReflectiveOperationException {
        var method = GuestAccess.get().getProviders().getMetaAccess().lookupJavaMethod(Object.class.getMethod(name));
        return new ProfiledMethod(method, probability);
    }

    @Test
    public void equalTargetsInternAcrossDiscoveryOrders() throws ReflectiveOperationException {
        // More targets than the default three dispatches. A different prefix can change which
        // callees the inliner specializes even if the profile has the same membership.
        var a = target("getClass", 0.1875);
        var b = target("hashCode", 0.1875);
        var c = target("notify", 0.1875);
        var d = target("toString", 0.1875);
        var first = CachedJavaMethodProfile.create(0.25, new ProfiledMethod[]{c, a, b, d}, BY_NAME);
        var second = CachedJavaMethodProfile.create(0.25, new ProfiledMethod[]{d, b, c, a}, BY_NAME);
        Assert.assertArrayEquals(new ProfiledMethod[]{a, b, c, d}, first.profile().getMethods());
        Assert.assertArrayEquals(first.profile().getMethods(), second.profile().getMethods());
        Assert.assertEquals(0.25, first.profile().getNotRecordedProbability(), 0.0);
        Assert.assertEquals(first.hashCode(), second.hashCode());
        var profiles = new ConcurrentHashMap<CachedJavaMethodProfile, CachedJavaMethodProfile>();
        profiles.put(first, first);
        Assert.assertSame(first, profiles.putIfAbsent(second, second));
    }

    @Test
    public void preservesMembershipAndUnsortedFallbackOrder() throws ReflectiveOperationException {
        var a = target("getClass", 0.5);
        var b = target("hashCode", 0.5);
        var c = target("toString", 0.5);
        var ordered = CachedJavaMethodProfile.create(0, new ProfiledMethod[]{b, a}, BY_NAME);
        var changed = CachedJavaMethodProfile.create(0, new ProfiledMethod[]{b, c}, BY_NAME);
        var original = CachedJavaMethodProfile.create(0, new ProfiledMethod[]{b, a}, null);
        Assert.assertNotEquals(ordered, changed);
        Assert.assertArrayEquals(new ProfiledMethod[]{a, b}, ordered.profile().getMethods());
        Assert.assertArrayEquals(new ProfiledMethod[]{b, a}, original.profile().getMethods());
    }
}
