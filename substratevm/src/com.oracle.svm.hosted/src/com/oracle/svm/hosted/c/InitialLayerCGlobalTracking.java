/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.c;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import com.oracle.svm.core.graal.code.CGlobalDataInfo;
import com.oracle.svm.core.imagelayer.DynamicImageLayerInfo;
import com.oracle.svm.guest.staging.c.CGlobalDataImpl;
import com.oracle.svm.hosted.imagelayer.CodeLocation;
import com.oracle.svm.hosted.snapshot.c.CGlobalDataInfoData;
import com.oracle.svm.hosted.snapshot.util.SnapshotStructList;
import com.oracle.svm.shared.util.VMError;

/**
 * Tracks CGlobals installed in the initial layer. This information is used to ensure CGlobals refer
 * to a consistent location regardless of which layer the code was compiled in.
 */
public class InitialLayerCGlobalTracking {

    private static final String LAYERED_CGLOBAL_SYMBOL_PREFIX = "__svm_layered_cglobal";

    private final Map<CGlobalDataImpl<?>, Integer> toPersistEncodedDataIdx = new ConcurrentHashMap<>();
    private final AtomicInteger nextIdx = new AtomicInteger(0);

    private Map<CGlobalDataInfo, String> toPersistLayeredSymbolNameMap;

    private final CGlobalDataFeature cGlobalDataFeature;

    InitialLayerCGlobalTracking(CGlobalDataFeature cGlobalDataFeature) {
        this.cGlobalDataFeature = cGlobalDataFeature;
    }

    // Persisted graph operands index this table. Retain the inherited prefix even when an
    // intermediate layer does not itself access some of the globals.
    private final List<CGlobalDataInfoData.Loader> inherited = new ArrayList<>();

    void inherit(CGlobalDataImpl<?> data, CGlobalDataInfoData.Loader info) {
        int index = nextIdx.getAndIncrement();
        VMError.guarantee(index == inherited.size() && toPersistEncodedDataIdx.putIfAbsent(data, index) == null);
        inherited.add(info);
    }

    public void registerCGlobal(CGlobalDataImpl<?> data) {
        toPersistEncodedDataIdx.computeIfAbsent(data, _ -> nextIdx.getAndIncrement());
    }

    public int getEncodedIndex(CGlobalDataImpl<?> data) {
        return toPersistEncodedDataIdx.get(data);
    }

    public void persist(IntFunction<SnapshotStructList.Writer<CGlobalDataInfoData.Writer>> init) {
        var entries = init.apply(toPersistEncodedDataIdx.size()).iterator();
        for (var previous : inherited) {
            var entry = entries.next();
            entry.setLayeredSymbolName(previous.getLayeredSymbolName());
            entry.setNonConstant(previous.getNonConstant());
            entry.setIsGlobalSymbol(previous.getIsGlobalSymbol());
            entry.setIsSymbolReference(previous.getIsSymbolReference());
            var origin = previous.getLinkingInfo();
            if (origin.hasOriginalSymbolName()) {
                entry.initLinkingInfo().setOriginalSymbolName(origin.getOriginalSymbolName());
            } else if (origin.hasCodeLocation()) {
                var location = entry.initLinkingInfo().initCodeLocation();
                location.setBytecodeIndex(origin.getCodeLocation().getBytecodeIndex());
                location.setStacktraceName(origin.getCodeLocation().getStacktraceName());
            }
        }
        toPersistEncodedDataIdx.entrySet().stream()
                        .filter(entry -> entry.getValue() >= inherited.size())
                        .sorted(Map.Entry.comparingByValue())
                        .forEachOrdered(entry -> persistCGlobalInfo(cGlobalDataFeature.getDataInfo(entry.getKey()), entries.next()));
        VMError.guarantee(!entries.hasNext());
    }

    private void persistCGlobalInfo(CGlobalDataInfo info, CGlobalDataInfoData.Writer builder) {
        String layeredSymbolName = toPersistLayeredSymbolNameMap.get(info);
        assert layeredSymbolName != null;
        builder.setLayeredSymbolName(layeredSymbolName);
        CGlobalDataImpl<?> data = info.getData();
        if (data.symbolName != null) {
            builder.initLinkingInfo().setOriginalSymbolName(data.symbolName);
        } else {
            /*
             * Note in layered image builds the uniqueness of creation sites is checked in
             * CGlobalDataFeature#createCGlobalDataInfo.
             */
            var location = builder.initLinkingInfo().initCodeLocation();
            CodeLocation codeLocation = CodeLocation.fromStackFrame(info.getData().codeLocation);
            location.setBytecodeIndex(codeLocation.bci());
            location.setStacktraceName(codeLocation.name());
        }
        builder.setNonConstant(data.nonConstant);
        builder.setIsGlobalSymbol(info.isGlobalSymbol());
        builder.setIsSymbolReference(info.isSymbolReference());
    }

    void writeData(CGlobalDataFeature.SymbolConsumer createSymbol,
                    Map<CGlobalDataImpl<?>, CGlobalDataInfo> fullMap) {

        toPersistLayeredSymbolNameMap = new HashMap<>();
        int symbolCount = 0;
        for (CGlobalDataInfo info : fullMap.values()) {
            assert toPersistEncodedDataIdx.containsKey(info.getData()) : info;

            String layeredSymbolName;
            if (info.isSymbolReference()) {
                /*
                 * Symbol references only refer to the actual data, so these can be freely recreated
                 * across layers.
                 */
                layeredSymbolName = Objects.requireNonNull(info.getData().symbolName);
            } else {
                /*
                 * CGlobals linked to a chunk of global data must be referred to by symbol
                 * references within other layers. If a CGlobal already has a global symbol, then we
                 * can simply refer to this global name. Otherwise, we must associate an internal
                 * global symbol with this CGlobal so that we can refer to it in subsequent layers.
                 *
                 * Note hidden global symbols also need a new symbol to be created. This is because
                 * hidden global symbols are not exported from the shared layer images (which are
                 * shared libraries) and hence are not visible for dynamic linking.
                 */
                if (info.isGlobalSymbol() && !info.isHiddenSymbol()) {
                    layeredSymbolName = info.getData().symbolName;
                } else {
                    // create symbol name
                    layeredSymbolName = String.format("%s_%s_%s", LAYERED_CGLOBAL_SYMBOL_PREFIX, DynamicImageLayerInfo.getCurrentLayerNumber(), symbolCount);
                    symbolCount++;
                    createSymbol.apply(info.getOffset(), layeredSymbolName, true, false);
                }
            }
            var prev = toPersistLayeredSymbolNameMap.put(info, layeredSymbolName);
            VMError.guarantee(prev == null);
        }
    }
}
