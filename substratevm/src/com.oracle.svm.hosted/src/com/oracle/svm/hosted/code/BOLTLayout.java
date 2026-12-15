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

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.collections.Pair;
import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.image.NativeImage;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.lir.LIR;
import jdk.graal.compiler.lir.StandardOp.LabelOp;
import jdk.graal.compiler.options.Option;

/**
 * Replay BOLT layout decisions before emitting instructions and encoding CodeInfo. The profiled
 * executable supplies ordering hints only. Its machine code and addresses never enter this image.
 */
@AutomaticallyRegisteredFeature
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class BOLTLayout implements InternalFeature {
    public static final class Options {
        @Option(help = "Write Native Image method symbols and LIR block offsets for BOLT layout planning.") //
        public static final HostedOptionKey<String> BOLTLayoutOutput = new HostedOptionKey<>(null);

        @Option(help = "Use a BOLT function order or a Native Image BOLT layout plan before code emission.") //
        public static final HostedOptionKey<String> BOLTLayoutInput = new HostedOptionKey<>(null);
    }

    private record Plan(int rank, String shape, int[] order) {
    }

    private final Map<String, Plan> hints = new HashMap<>();
    private final Map<CompilationResult, String> emitted = Collections.synchronizedMap(new IdentityHashMap<>());
    private final LongAdder reordered = new LongAdder();
    private final LongAdder stale = new LongAdder();

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return Options.BOLTLayoutInput.getValue() != null || Options.BOLTLayoutOutput.getValue() != null;
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (SubstrateOptions.useLLVMCodegen()) {
            throw UserError.abort("BOLT layout requires the Graal LIR backend.");
        }
        String input = Options.BOLTLayoutInput.getValue();
        if (input != null) {
            readPlan(Path.of(input));
        }
        ImageSingletons.add(BOLTLayout.class, this);
    }

    public static BOLTLayout current() {
        return ImageSingletons.contains(BOLTLayout.class) ? ImageSingletons.lookup(BOLTLayout.class) : null;
    }

    private void readPlan(Path path) {
        int lineNumber = 0;
        try (var reader = Files.newBufferedReader(path)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.split("\\t", -1);
                if (fields.length != 1 && fields.length != 3) {
                    throw UserError.abort("Invalid BOLT layout in %s at line %d", path, lineNumber);
                }
                String symbol = fields[0].strip().replaceFirst("/[0-9]+$", "");
                String shape = fields.length == 3 ? fields[1] : "";
                int[] order = fields.length == 3 ? Arrays.stream(fields[2].split(",", -1)).mapToInt(Integer::parseInt).toArray() : null;
                hints.putIfAbsent(symbol, new Plan(lineNumber, shape, order));
            }
        } catch (IOException | NumberFormatException e) {
            throw UserError.abort(e, "Cannot read BOLT layout %s at line %d", path, lineNumber);
        }
        if (hints.isEmpty()) {
            throw UserError.abort("No functions in BOLT layout %s", path);
        }
    }

    private static int[] liveOrder(LIR lir) {
        return Arrays.stream(lir.codeEmittingOrder()).filter(id -> !LIR.isBlockDeleted(id)).toArray();
    }

    private static String shape(LIR lir, int[] ids) {
        int hash = 1;
        for (int id : ids) {
            var block = lir.getBlockById(id);
            hash = 31 * hash + id;
            hash = 31 * hash + block.getSuccessorCount();
            for (int i = 0; i < block.getSuccessorCount(); i++) {
                hash = 31 * hash + block.getSuccessorAt(i).getId();
            }
        }
        return Integer.toHexString(hash);
    }

    String prepare(HostedMethod method, LIR lir) {
        Plan plan = hints.get(NativeImage.localSymbolNameForMethod(method));
        if ((plan == null || plan.order == null) && Options.BOLTLayoutOutput.getValue() == null) {
            return null;
        }
        int[] original = liveOrder(lir);
        String shape = shape(lir, original);
        if (plan != null && plan.order != null && !Arrays.equals(plan.order, original)) {
            /*
             * Keep the prologue and deleted positions. A stale plan cannot introduce, duplicate
             * or omit a block, even if an unrelated build happened to have the same hash.
             */
            if (!shape.equals(plan.shape) || plan.order.length != original.length || plan.order[0] != original[0] ||
                            !Arrays.equals(Arrays.stream(plan.order).sorted().toArray(), Arrays.stream(original).sorted().toArray())) {
                stale.increment();
            } else {
                int[] order = lir.codeEmittingOrder().clone();
                int next = 0;
                for (int i = 0; i < order.length; i++) {
                    if (!LIR.isBlockDeleted(order[i])) {
                        order[i] = plan.order[next++];
                    }
                }
                lir.setCodeEmittingOrder(order);
                reordered.increment();
            }
        }
        return shape;
    }

    void record(CompilationResult result, LIR lir, String shape) {
        if (Options.BOLTLayoutOutput.getValue() != null) {
            StringJoiner offsets = new StringJoiner(",");
            for (int id : liveOrder(lir)) {
                LabelOp label = (LabelOp) lir.getLIRforBlock(lir.getBlockById(id)).getFirst();
                offsets.add(id + ":" + label.getLabel().position());
            }
            emitted.put(result, shape + "\t" + offsets);
        }
    }

    public void apply(List<Pair<HostedMethod, CompilationResult>> methods) {
        if (!hints.isEmpty()) {
            Map<HostedMethod, Integer> ranks = new HashMap<>();
            for (var method : methods) {
                Plan plan = hints.get(NativeImage.localSymbolNameForMethod(method.getLeft()));
                if (plan != null) {
                    ranks.put(method.getLeft(), plan.rank);
                }
            }
            if (ranks.isEmpty()) {
                throw UserError.abort("The BOLT layout contains no matching Native Image methods.");
            }
            /* Stable sort retains the selected code layouter's order for unprofiled methods. */
            methods.sort(Comparator.comparingInt(pair -> ranks.getOrDefault(pair.getLeft(), Integer.MAX_VALUE)));
            System.out.printf("BOLT layout matched %d methods, reordered blocks in %d methods and skipped %d stale block orders.%n", ranks.size(), reordered.sum(), stale.sum());
        }
        String output = Options.BOLTLayoutOutput.getValue();
        if (output != null) {
            try (BufferedWriter writer = Files.newBufferedWriter(Path.of(output))) {
                for (var pair : methods) {
                    writer.write(NativeImage.localSymbolNameForMethod(pair.getLeft()));
                    String blocks = emitted.get(pair.getRight());
                    if (blocks != null) {
                        writer.write("\t" + blocks);
                    }
                    writer.newLine();
                }
            } catch (IOException e) {
                throw UserError.abort(e, "Cannot write BOLT layout to %s", output);
            }
        }
    }
}
