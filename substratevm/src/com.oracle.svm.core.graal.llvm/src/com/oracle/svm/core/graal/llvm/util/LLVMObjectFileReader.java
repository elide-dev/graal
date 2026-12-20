/*
 * Copyright (c) 2019, 2020, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.llvm.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.oracle.objectfile.ObjectFile;
import com.oracle.objectfile.SectionName;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.llvm.LLVMNativeImageCodeCache.StackMapDumper;
import com.oracle.svm.core.heap.SubstrateReferenceMap;
import com.oracle.svm.hosted.meta.HostedMethod;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.debug.GraalError;
import jdk.vm.ci.code.DebugInfo;
import jdk.vm.ci.code.ReferenceMap;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.code.site.Infopoint;
import jdk.vm.ci.code.site.InfopointReason;
import jdk.vm.ci.meta.ResolvedJavaMethod;

public class LLVMObjectFileReader {
    private static final String SYMBOL_PREFIX = (ObjectFile.getNativeFormat() == ObjectFile.Format.MACH_O) ? "_" : "";
    private final StackMapDumper stackMapDumper;

    public LLVMObjectFileReader(StackMapDumper stackMapDumper) {
        this.stackMapDumper = stackMapDumper;
    }

    private static RelocatableObjectFile readObjectFile(Path path) {
        try {
            return RelocatableObjectFile.read(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new GraalError(e);
        }
    }

    private static RelocatableObjectFile.Section findSection(RelocatableObjectFile objectFile, SectionName sectionName, Path path) {
        RelocatableObjectFile.Section section = objectFile.findSection(sectionName.getFormatDependentName(ObjectFile.getNativeFormat()));
        if (section == null) {
            throw new GraalError("Section " + sectionName.getFormatDependentName(ObjectFile.getNativeFormat()) + " not found in " + path);
        }
        return section;
    }

    public LLVMTextSectionInfo parseCode(Path path) {
        RelocatableObjectFile objectFile = readObjectFile(path);
        RelocatableObjectFile.Section text = findSection(objectFile, SectionName.TEXT, path);
        return new LLVMTextSectionInfo(text, objectFile.symbolsIn(text));
    }

    public LLVMStackMapInfo parseStackMap(Path path) {
        RelocatableObjectFile objectFile = readObjectFile(path);
        RelocatableObjectFile.Section stackMaps = findSection(objectFile, SectionName.LLVM_STACKMAPS, path);
        return new LLVMStackMapInfo(objectFile, stackMaps);
    }

    public void readStackMap(LLVMStackMapInfo info, CompilationResult compilation, ResolvedJavaMethod method, int id) {
        String name = ((HostedMethod) method).getUniqueShortName();
        String methodSymbolName = SYMBOL_PREFIX + name;
        long base = LLVMPatchpoints.baseFor(name);

        long startPatchpointID = compilation.getInfopoints().stream().filter(ip -> ip.reason == InfopointReason.METHOD_START).findFirst()
                        .orElseThrow(() -> new GraalError("No method start infopoint: " + methodSymbolName)).pcOffset;
        long frameSize = info.getFunctionStackSize(base + startPatchpointID) + LLVMTargetSpecific.get().getCallFrameSeparation();
        int totalFrameSize = NumUtil.safeToInt(frameSize == 0 ? SubstrateTarget.singleton().stackAlignment : frameSize);
        compilation.setTotalFrameSize(totalFrameSize);
        stackMapDumper.startDumpingFunction(methodSymbolName, id, totalFrameSize);

        List<Infopoint> newInfopoints = new ArrayList<>();
        for (Infopoint infopoint : compilation.getInfopoints()) {
            if (infopoint instanceof Call) {
                Call call = (Call) infopoint;
                Integer referenceMapSourcePatchpointId = JavaFrameAnchorReferenceMapSource.lookup(compilation, call.pcOffset);

                /* Optimizations might have duplicated some calls. */
                for (int actualPcOffset : info.getPatchpointOffsets(base + call.pcOffset)) {
                    long referenceMapPatchpointId = base + (referenceMapSourcePatchpointId == null ? call.pcOffset : referenceMapSourcePatchpointId);
                    /* JavaFrameAnchor IP stackmaps reuse the following Java call's statepoint map. */
                    int referenceMapPcOffset = referenceMapSourcePatchpointId == null ? actualPcOffset : getReferenceMapPcOffset(info, referenceMapPatchpointId, actualPcOffset);
                    SubstrateReferenceMap referenceMap = new SubstrateReferenceMap();
                    info.forEachStatepointOffset(referenceMapPatchpointId, referenceMapPcOffset, referenceMap::markReferenceAtOffset);
                    stackMapDumper.dumpCallSite(call, actualPcOffset, referenceMap);
                    newInfopoints.add(new Call(call.target, actualPcOffset, call.size, call.direct, copyWithReferenceMap(call.debugInfo, referenceMap)));
                }
            }
        }
        stackMapDumper.endDumpingFunction();

        compilation.clearInfopoints();
        newInfopoints.forEach(compilation::addInfopoint);
    }

    private static int getReferenceMapPcOffset(LLVMStackMapInfo info, long referenceMapPatchpointId, int anchorPcOffset) {
        int[] referenceMapPcOffsets = info.getPatchpointOffsets(referenceMapPatchpointId);
        if (referenceMapPcOffsets.length == 0) {
            throw new GraalError("Missing LLVM statepoint stack map record for JavaFrameAnchor reference map source: patchpointID=%s, anchorOffset=%s", referenceMapPatchpointId, anchorPcOffset);
        }
        Arrays.sort(referenceMapPcOffsets);
        for (int referenceMapPcOffset : referenceMapPcOffsets) {
            if (referenceMapPcOffset > anchorPcOffset) {
                return referenceMapPcOffset;
            }
        }
        if (referenceMapPcOffsets.length == 1) {
            return referenceMapPcOffsets[0];
        }
        throw new GraalError("Could not match JavaFrameAnchor stack map to reference map source: patchpointID=%s, anchorOffset=%s, sourceOffsets=%s",
                        referenceMapPatchpointId, anchorPcOffset, Arrays.toString(referenceMapPcOffsets));
    }

    private static DebugInfo copyWithReferenceMap(DebugInfo debugInfo, ReferenceMap referenceMap) {
        if (debugInfo == null) {
            return null;
        }

        DebugInfo newInfo = new DebugInfo(debugInfo.getBytecodePosition(), debugInfo.getVirtualObjectMapping());
        newInfo.setCalleeSaveInfo(debugInfo.getCalleeSaveInfo());
        newInfo.setReferenceMap(referenceMap);
        return newInfo;
    }

    public static final class LLVMTextSectionInfo {
        private final long codeSize;
        private final Map<Integer, String> offsetToSymbol = new TreeMap<>();
        private final Map<String, Integer> symbolToOffset = new HashMap<>();

        private LLVMTextSectionInfo(RelocatableObjectFile.Section text, List<RelocatableObjectFile.Symbol> symbols) {
            this.codeSize = text.size();
            for (RelocatableObjectFile.Symbol symbol : symbols) {
                int offset = NumUtil.safeToInt(symbol.address() - text.address());
                if (offset >= 0 && offset < codeSize && LLVMTargetSpecific.get().isSymbolValid(symbol.name())) {
                    offsetToSymbol.put(offset, symbol.name());
                    symbolToOffset.put(symbol.name(), offset);
                }
            }
        }

        public long getCodeSize() {
            return codeSize;
        }

        public String getSymbol(int offset) {
            return offsetToSymbol.get(offset);
        }

        public int getOffset(String methodName) {
            return symbolToOffset.get(SYMBOL_PREFIX + methodName);
        }
    }
}
