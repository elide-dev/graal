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
package com.oracle.svm.core.jdk;

import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Set;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * Frozen module targets in image build order. Membership is by identity even if two class loaders
 * define modules of the same name. The array has no empty buckets or per-entry nodes.
 */
public final class ModuleTargetSet extends AbstractSet<Module> {
    private final Module[] targets;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ModuleTargetSet(Set<Module> modules, Comparator<Module> order) {
        targets = modules.toArray(Module[]::new);
        Arrays.sort(targets, order);
    }

    @Override
    public int size() {
        return targets.length;
    }

    @Override
    public boolean contains(Object candidate) {
        for (Module target : targets) {
            if (candidate == target) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Iterator<Module> iterator() {
        return Arrays.asList(targets).iterator();
    }
}
