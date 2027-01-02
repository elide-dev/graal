/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.heap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.image.ImageHeapLayoutInfo;
import com.oracle.svm.core.image.ImageHeapObject;
import com.oracle.svm.core.image.ImageHeapObjectSorter;
import com.oracle.svm.core.image.ImageHeapPartition;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.pgo.profiles.PGOProfilesLookup;
import com.oracle.svm.shared.option.HostedOptionKey;

import jdk.graal.compiler.options.Option;

/**
 * Optional refinement of the selected heap sorter. Class profiles use equal-size exchanges.
 * Object plans may mix sizes within the same collector and object ordering group.
 */
public final class ImageHeapLayoutProfile extends ImageHeapObjectSorter {
    public static final class Options {
        @Option(help = "File of frequently accessed class records, one binary class name and byte size per line separated by a tab.") //
        public static final HostedOptionKey<String> ImageHeapClassProfile = new HostedOptionKey<>(null);

        @Option(help = "File of image heap object priorities from a matching standalone layout report.") //
        public static final HostedOptionKey<String> ImageHeapObjectProfile = new HostedOptionKey<>(null);

        @Option(help = "Write a tab-separated image heap map and report profile coverage at build time.") //
        public static final HostedOptionKey<String> ImageHeapLayoutReport = new HostedOptionKey<>(null);
    }

    private final ImageHeapObjectSorter delegate;
    private final Set<ImageHeapObject> selected = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<ImageHeapObject, Integer> originalRanks = new IdentityHashMap<>();
    private final Map<ImageHeapObject, ImageHeapObjectPlan.Entry> entries = new IdentityHashMap<>();
    private final Map<String, ImageHeapObjectPlan.Partition> plans;
    private final Map<ImageHeapObject, Integer> matchedPriorities = new IdentityHashMap<>();
    private int exchanges;

    public static ImageHeapObjectSorter wrap(ImageHeapObjectSorter delegate, NativeImageHeap heap) {
        String path = Options.ImageHeapClassProfile.getValue();
        String objects = Options.ImageHeapObjectProfile.getValue();
        if (objects != null && path != null) {
            throw UserError.abort("Use either ImageHeapClassProfile or ImageHeapObjectProfile.");
        }
        if (path == null && objects == null && Options.ImageHeapLayoutReport.getValue() == null) {
            return delegate;
        }
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            throw UserError.abort("Image heap profiles and layout reports require a standalone image.");
        }
        return new ImageHeapLayoutProfile(delegate, heap, path, objects);
    }

    private ImageHeapLayoutProfile(ImageHeapObjectSorter delegate, NativeImageHeap heap, String path, String objectPath) {
        this.delegate = delegate;
        try {
            plans = objectPath == null ? Map.of() : ImageHeapObjectPlan.parse(Files.readAllLines(Path.of(objectPath)));
        } catch (IOException | IllegalArgumentException e) {
            throw UserError.abort(e, "Cannot read image heap object profile %s: %s", objectPath, e.getMessage());
        }
        if (path == null) {
            return;
        }
        Map<String, Long> sizes;
        try {
            sizes = readProfile(Files.readAllLines(Path.of(path)));
        } catch (IOException | IllegalArgumentException e) {
            throw UserError.abort(e, "Cannot read image heap class profile %s: %s", path, e.getMessage());
        }
        Map<String, ImageHeapObject> candidates = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (var obj : heap.getObjects()) {
            var type = obj.isDynamicHub() ? heap.hConstantReflection.asJavaType(obj.getConstant()) : null;
            if (type != null && !type.isHidden()) {
                String name = type.toClassName();
                if (sizes.containsKey(name) && candidates.put(name, obj) != null) {
                    duplicates.add(name);
                }
            }
        }
        candidates.forEach((name, obj) -> {
            if (!duplicates.contains(name) && sizes.get(name) == obj.getSize()) {
                selected.add(obj);
            }
        });
        System.out.printf("Image heap class profile: %d of %d matched, %d ambiguous.%n", selected.size(), sizes.size(), duplicates.size());
    }

    static Map<String, Long> readProfile(List<String> lines) {
        Map<String, Long> result = new HashMap<>();
        int lineNumber = 0;
        for (String line : lines) {
            lineNumber++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                throw new IllegalArgumentException("Missing class name or size at line " + lineNumber);
            }
            long size = Long.parseLong(line.substring(tab + 1));
            if (size <= 0 || result.putIfAbsent(line.substring(0, tab), size) != null) {
                throw new IllegalArgumentException("Invalid size or duplicate class at line " + lineNumber);
            }
        }
        return result;
    }

    @Override
    protected void doSort(ImageHeapPartition partition, List<ImageHeapObject> objects, Comparator<ImageHeapObject> primary) {
        delegate.sort(partition, objects, primary);
        boolean report = Options.ImageHeapLayoutReport.getValue() != null;
        var plan = plans.get(partition.getName());
        Comparator<ImageHeapObject> group = primary.thenComparing(this::compareGroup);
        if (report || plan != null) {
            long layout = ImageHeapObjectPlan.index(objects, group, entries);
            for (int i = 0; report && i < objects.size(); i++) {
                originalRanks.put(objects.get(i), i);
            }
            if (plan != null) {
                Map<Integer, Integer> priorities;
                if (!plan.domains().isEmpty()) {
                    priorities = ImageHeapObjectPlan.match(plan, objects, entries);
                    System.out.printf("Image heap object profile groups in %s: %d of %d matched.%n", partition.getName(), priorities.size(), plan.priorities().size());
                } else if (layout != plan.layout() || plan.priorities().keySet().stream().anyMatch(id -> id >= objects.size())) {
                    System.out.printf("Image heap object profile skipped stale partition %s.%n", partition.getName());
                    return;
                } else {
                    priorities = plan.priorities();
                }
                for (ImageHeapObject object : objects) {
                    Integer priority = priorities.get(entries.get(object).id());
                    if (priority != null) {
                        selected.add(object);
                        if (report) {
                            matchedPriorities.put(object, priority);
                        }
                    }
                }
                ImageHeapObjectPlan.order(objects, group, o -> priorities.getOrDefault(entries.get(o).id(), Integer.MAX_VALUE));
            }
        }
        if (plans.isEmpty() && !selected.isEmpty()) {
            exchanges += pack(objects, primary, ImageHeapObject::isDynamicHub, ImageHeapObject::getSize, selected::contains);
        }
    }

    static <T> int pack(List<T> objects, Comparator<T> primary, Predicate<T> isClass, ToLongFunction<T> size, Predicate<T> hot) {
        Map<Long, Integer> next = new HashMap<>();
        int swaps = 0;
        int start = 0;
        for (int i = 0; i < objects.size(); i++) {
            T obj = objects.get(i);
            if (!isClass.test(obj)) {
                start = i + 1;
                next.clear();
                continue;
            }
            if (i > start && primary.compare(objects.get(start), obj) != 0) {
                start = i;
                next.clear();
            }
            if (hot.test(obj)) {
                long bytes = size.applyAsLong(obj);
                int slot = next.getOrDefault(bytes, start);
                while (slot < i && size.applyAsLong(objects.get(slot)) != bytes) {
                    slot++;
                }
                if (slot < i) {
                    Collections.swap(objects, slot, i);
                    swaps++;
                }
                next.put(bytes, slot + 1);
            }
        }
        return swaps;
    }

    @Override
    public void afterHeapLayout() {
        delegate.afterHeapLayout();
        if (!plans.isEmpty()) {
            int requested = plans.values().stream().mapToInt(p -> p.priorities().size()).sum();
            System.out.printf("Image heap object profile: %d of %d matched.%n", selected.size(), requested);
        }
        if (Options.ImageHeapClassProfile.getValue() != null) {
            System.out.printf("Image heap class profile: %d equal-size exchanges.%n", exchanges);
        }
    }

    public static void reportCoverage(HostedUniverse universe) {
        if (Options.ImageHeapLayoutReport.getValue() == null) {
            return;
        }
        PGOProfilesLookup lookup = PGOProfilesLookup.singletonOrNull();
        if (lookup != null) {
            long calls = universe.getMethods().stream().filter(m -> lookup.getCallCountProfile(m).isPresent()).count();
            long times = universe.getMethods().stream().filter(m -> lookup.getFirstCallTimestampProfile(m).isPresent()).count();
            int paths = lookup.getContextAugmentedHeapPaths().map(List::size).orElse(0);
            int accesses = lookup.getImageHeapAccessProfiles().map(List::size).orElse(0);
            System.out.printf("Image profiles: %d hosted methods, %d with counts, %d with timestamps, %d heap paths, %d access records.%n", universe.getMethods().size(), calls, times, paths,
                            accesses);
        }
    }

    public static void writeReport(NativeImageHeap heap, ImageHeapLayoutInfo layout, ImageHeapObjectSorter sorter) {
        String path = Options.ImageHeapLayoutReport.getValue();
        if (path == null) {
            return;
        }
        ImageHeapLayoutProfile profile = (ImageHeapLayoutProfile) sorter;
        int pageSize = SubstrateOptions.getPageSize();
        try (var writer = Files.newBufferedWriter(Path.of(path))) {
            writer.write("offset\tsize\tpage\tpartition\twritable\trelocatable\tpatched\ttype\tclass\trank\tselected\tlayout\tid\tdomain\tpriority\n");
            for (var obj : heap.getObjects()) {
                long offset = obj.getOffset();
                long relative = offset - layout.getStartOffset();
                var type = obj.isDynamicHub() ? heap.hConstantReflection.asJavaType(obj.getConstant()) : null;
                String name = type == null ? "" : type.toClassName();
                var entry = profile.entries.get(obj);
                String identity = entry == null ? "\t-1\t" : Long.toHexString(entry.layout()) + "\t" + entry.id() + "\t" + Long.toHexString(entry.domain());
                writer.write(relative + "\t" + obj.getSize() + "\t" + relative / pageSize + "\t" + obj.getPartition().getName() + "\t" + obj.getPartition().isWritable() + "\t" +
                                layout.isReadOnlyRelocatable(offset) + "\t" + layout.isWritablePatched(offset) + "\t" + obj.getObjectType().toClassName() + "\t" + name + "\t" +
                                profile.originalRanks.getOrDefault(obj, -1) + "\t" + profile.selected.contains(obj) + "\t" + identity + "\t" + profile.matchedPriorities.getOrDefault(obj, -1) + "\n");
            }
        } catch (IOException e) {
            throw UserError.abort(e, "Cannot write image heap layout report %s", path);
        }
    }
}
