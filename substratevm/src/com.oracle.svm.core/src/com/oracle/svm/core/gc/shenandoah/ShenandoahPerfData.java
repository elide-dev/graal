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
package com.oracle.svm.core.gc.shenandoah;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.jvmstat.PerfDataEntry;
import com.oracle.svm.core.jvmstat.PerfDataHolder;
import com.oracle.svm.core.jvmstat.PerfLongConstant;
import com.oracle.svm.core.jvmstat.PerfLongCounter;
import com.oracle.svm.core.jvmstat.PerfLongVariable;
import com.oracle.svm.core.jvmstat.PerfManager;
import com.oracle.svm.core.jvmstat.PerfStringConstant;
import com.oracle.svm.core.jvmstat.PerfStringVariable;
import com.oracle.svm.core.jvmstat.PerfUnit;
import com.oracle.svm.shared.ReflectivelyAccessed;

/**
 * Groups all performance data entries supported by Shenandoah. These are the same entries that
 * HotSpot's {@code ShenandoahMonitoringSupport}, {@code CollectedHeap} and
 * {@code ThreadLocalAllocStats} create for Shenandoah (the region sampling counters, which need
 * one entry per heap region, are not supported). The Shenandoah C++ code directly writes new
 * values into the {@link PerfDataEntry} objects that live in the image heap. A sampler thread (see
 * {@link PerfManager}) is used to periodically publish the updated values to the performance data
 * memory.
 *
 * Shenandoah writes values into the {@link PerfDataEntry} objects before the performance data
 * memory is reserved. So, when allocating any mutable performance data entries in the performance
 * data memory, we must not pass a default value as this would destroy the value that Shenandoah
 * wrote earlier.
 *
 * NOTE: this class is tightly coupled with the Shenandoah C++ code (see {@code ShenandoahPerfData}
 * in {@code perfData.hpp}). If anything is changed on the Java-level, the C++ code will need to be
 * adapted as well.
 */
public class ShenandoahPerfData implements PerfDataHolder {
    @ReflectivelyAccessed private final ShenandoahTLABPerfData tlab;
    @ReflectivelyAccessed private final ShenandoahGCCausesPerfData gcCauses;
    @ReflectivelyAccessed private final ShenandoahCollectorPerfData[] collectors;
    @ReflectivelyAccessed private final ShenandoahGenerationPerfData[] generations;

    @Platforms(Platform.HOSTED_ONLY.class)
    @SuppressWarnings("this-escape")
    public ShenandoahPerfData() {
        PerfManager manager = ImageSingletons.lookup(PerfManager.class);
        manager.register(this);

        tlab = new ShenandoahTLABPerfData();
        gcCauses = new ShenandoahGCCausesPerfData();

        /* Like HotSpot, partial cycles are recorded as "young", all other cycles as "old". */
        collectors = new ShenandoahCollectorPerfData[]{
                        new ShenandoahCollectorPerfData(0),
                        new ShenandoahCollectorPerfData(1)
        };

        /* Like HotSpot, the young generation is reported as unused. */
        generations = new ShenandoahGenerationPerfData[]{
                        new ShenandoahGenerationPerfData(0, new ShenandoahSpacePerfData[0]),
                        new ShenandoahGenerationPerfData(1, new ShenandoahSpacePerfData[]{new ShenandoahSpacePerfData(1, 0)})
        };
    }

    @Override
    public void allocate() {
        tlab.allocate();
        gcCauses.allocate();

        collectors[0].allocate("Shenandoah partial");
        collectors[1].allocate("Shenandoah full");
        assert collectors.length == 2 : collectors.length;

        generations[0].allocate("Young");
        assert generations[0].spaces.length == 0 : generations[0].spaces.length;

        generations[1].allocate("Heap");
        generations[1].spaces[0].allocate("Heap");
        assert generations[1].spaces.length == 1 : generations[1].spaces.length;
        assert generations.length == 2 : generations.length;
    }

    @Override
    public void update() {
        // nothing to do
    }

    public static class ShenandoahTLABPerfData {
        @ReflectivelyAccessed private final PerfLongVariable allocThreads;
        @ReflectivelyAccessed private final PerfLongVariable fills;
        @ReflectivelyAccessed private final PerfLongVariable maxFills;
        @ReflectivelyAccessed private final PerfLongVariable alloc;
        @ReflectivelyAccessed private final PerfLongVariable gcWaste;
        @ReflectivelyAccessed private final PerfLongVariable maxGcWaste;
        @ReflectivelyAccessed private final PerfLongVariable refillWaste;
        @ReflectivelyAccessed private final PerfLongVariable maxRefillWaste;
        @ReflectivelyAccessed private final PerfLongVariable slowAlloc;
        @ReflectivelyAccessed private final PerfLongVariable maxSlowAlloc;

        @Platforms(Platform.HOSTED_ONLY.class)
        ShenandoahTLABPerfData() {
            PerfManager manager = ImageSingletons.lookup(PerfManager.class);
            allocThreads = manager.createLongVariable("sun.gc.tlab.allocThreads", PerfUnit.NONE);
            fills = manager.createLongVariable("sun.gc.tlab.fills", PerfUnit.NONE);
            maxFills = manager.createLongVariable("sun.gc.tlab.maxFills", PerfUnit.NONE);
            alloc = manager.createLongVariable("sun.gc.tlab.alloc", PerfUnit.BYTES);
            gcWaste = manager.createLongVariable("sun.gc.tlab.gcWaste", PerfUnit.BYTES);
            maxGcWaste = manager.createLongVariable("sun.gc.tlab.maxGcWaste", PerfUnit.BYTES);
            refillWaste = manager.createLongVariable("sun.gc.tlab.refillWaste", PerfUnit.BYTES);
            maxRefillWaste = manager.createLongVariable("sun.gc.tlab.maxRefillWaste", PerfUnit.BYTES);
            slowAlloc = manager.createLongVariable("sun.gc.tlab.slowAlloc", PerfUnit.NONE);
            maxSlowAlloc = manager.createLongVariable("sun.gc.tlab.maxSlowAlloc", PerfUnit.NONE);
        }

        public void allocate() {
            allocThreads.allocate();
            fills.allocate();
            maxFills.allocate();
            alloc.allocate();
            gcWaste.allocate();
            maxGcWaste.allocate();
            refillWaste.allocate();
            maxRefillWaste.allocate();
            slowAlloc.allocate();
            maxSlowAlloc.allocate();
        }
    }

    public static class ShenandoahGCCausesPerfData {
        @ReflectivelyAccessed private final PerfStringVariable cause;
        @ReflectivelyAccessed private final PerfStringVariable lastCause;

        @Platforms(Platform.HOSTED_ONLY.class)
        ShenandoahGCCausesPerfData() {
            PerfManager manager = ImageSingletons.lookup(PerfManager.class);
            cause = manager.createStringVariable("sun.gc.cause", 80);
            lastCause = manager.createStringVariable("sun.gc.lastCause", 80);
        }

        public void allocate() {
            cause.allocate();
            lastCause.allocate();
        }
    }

    public static class ShenandoahCollectorPerfData {
        private final PerfStringConstant name;

        @ReflectivelyAccessed private final PerfLongCounter invocations;
        @ReflectivelyAccessed private final PerfLongVariable lastEntryTime;
        @ReflectivelyAccessed private final PerfLongVariable lastExitTime;
        @ReflectivelyAccessed private final PerfLongCounter time;

        @Platforms(Platform.HOSTED_ONLY.class)
        ShenandoahCollectorPerfData(int index) {
            PerfManager manager = ImageSingletons.lookup(PerfManager.class);
            this.name = manager.createStringConstant("sun.gc.collector." + index + ".name");

            this.invocations = manager.createLongCounter("sun.gc.collector." + index + ".invocations", PerfUnit.EVENTS);
            this.lastEntryTime = manager.createLongVariable("sun.gc.collector." + index + ".lastEntryTime", PerfUnit.TICKS);
            this.lastExitTime = manager.createLongVariable("sun.gc.collector." + index + ".lastExitTime", PerfUnit.TICKS);
            this.time = manager.createLongCounter("sun.gc.collector." + index + ".time", PerfUnit.TICKS);
        }

        public void allocate(String collectorName) {
            name.allocate(collectorName);

            invocations.allocate();
            lastEntryTime.allocate();
            lastExitTime.allocate();
            time.allocate();
        }
    }

    public static class ShenandoahSpacePerfData {
        private final PerfStringConstant name;

        @ReflectivelyAccessed private final PerfLongVariable capacity;
        @ReflectivelyAccessed private final PerfLongVariable initCapacity;
        @ReflectivelyAccessed private final PerfLongVariable maxCapacity;
        @ReflectivelyAccessed private final PerfLongVariable used;

        @Platforms(Platform.HOSTED_ONLY.class)
        ShenandoahSpacePerfData(int generationIndex, int spaceIndex) {
            PerfManager manager = ImageSingletons.lookup(PerfManager.class);
            String prefix = "sun.gc.generation." + generationIndex + ".space." + spaceIndex + ".";
            name = manager.createStringConstant(prefix + "name");

            capacity = manager.createLongVariable(prefix + "capacity", PerfUnit.BYTES);
            initCapacity = manager.createLongVariable(prefix + "initCapacity", PerfUnit.BYTES);
            maxCapacity = manager.createLongVariable(prefix + "maxCapacity", PerfUnit.BYTES);
            used = manager.createLongVariable(prefix + "used", PerfUnit.BYTES);
        }

        public void allocate(String spaceName) {
            name.allocate(spaceName);

            capacity.allocate();
            initCapacity.allocate();
            maxCapacity.allocate();
            used.allocate();
        }
    }

    public static class ShenandoahGenerationPerfData {
        private final PerfStringConstant name;
        private final PerfLongConstant numSpaces;

        @ReflectivelyAccessed private final PerfLongVariable capacity;
        @ReflectivelyAccessed private final PerfLongVariable maxCapacity;
        @ReflectivelyAccessed private final PerfLongVariable minCapacity;
        @ReflectivelyAccessed private final ShenandoahSpacePerfData[] spaces;

        @Platforms(Platform.HOSTED_ONLY.class)
        ShenandoahGenerationPerfData(int generationIndex, ShenandoahSpacePerfData[] spaces) {
            PerfManager manager = ImageSingletons.lookup(PerfManager.class);
            String prefix = "sun.gc.generation." + generationIndex + ".";
            this.name = manager.createStringConstant(prefix + "name");
            this.numSpaces = manager.createLongConstant(prefix + "spaces", PerfUnit.NONE);

            this.capacity = manager.createLongVariable(prefix + "capacity", PerfUnit.BYTES);
            this.maxCapacity = manager.createLongVariable(prefix + "maxCapacity", PerfUnit.BYTES);
            this.minCapacity = manager.createLongVariable(prefix + "minCapacity", PerfUnit.BYTES);
            this.spaces = spaces;
        }

        public void allocate(String generationName) {
            name.allocate(generationName);
            numSpaces.allocate(spaces.length);

            capacity.allocate();
            maxCapacity.allocate();
            minCapacity.allocate();
        }
    }
}
