/*
 * Copyright (c) 2018, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.llvm;

import static com.oracle.svm.core.graal.llvm.LLVMToolchainUtils.llvmAddTextSectionSymbols;
import static com.oracle.svm.core.graal.llvm.LLVMToolchainUtils.llvmCleanupRISCVAttributes;
import static com.oracle.svm.core.graal.llvm.LLVMToolchainUtils.llvmCleanupStackMaps;
import static com.oracle.svm.core.graal.llvm.LLVMToolchainUtils.nativeLink;
import static com.oracle.svm.hosted.image.NativeImage.RWDATA_CGLOBALS_PARTITION_OFFSET;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.graalvm.collections.Pair;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.util.Timer.StopTimer;
import com.oracle.graal.pointsto.util.TimerCollection;
import com.oracle.objectfile.LayoutDecisionMap;
import com.oracle.objectfile.ObjectFile;
import com.oracle.objectfile.ObjectFile.Element;
import com.oracle.objectfile.SectionName;
import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.graal.code.CGlobalDataDirectReference;
import com.oracle.svm.core.graal.code.CGlobalDataInfo;
import com.oracle.svm.core.graal.llvm.LLVMToolchainUtils.BatchExecutor;
import com.oracle.svm.core.graal.llvm.objectfile.LLVMObjectFile;
import com.oracle.svm.core.graal.llvm.util.LLVMObjectFileReader;
import com.oracle.svm.core.graal.llvm.util.LLVMObjectFileReader.LLVMTextSectionInfo;
import com.oracle.svm.core.graal.llvm.util.LLVMOptions;
import com.oracle.svm.core.graal.llvm.util.LLVMPatchpoints;
import com.oracle.svm.core.graal.llvm.util.LLVMStackMapInfo;
import com.oracle.svm.core.heap.SubstrateReferenceMap;
import com.oracle.svm.guest.staging.c.CGlobalDataImpl;
import com.oracle.svm.hosted.image.NativeImage;
import com.oracle.svm.hosted.image.NativeImage.NativeTextSectionImpl;
import com.oracle.svm.hosted.image.NativeImageCodeCache;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.image.RelocatableBuffer;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.debug.Indent;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.code.site.DataPatch;
import jdk.vm.ci.code.site.DataSectionReference;

@Platforms(Platform.HOSTED_ONLY.class)
public class LLVMNativeImageCodeCache extends NativeImageCodeCache {
    // Small groups keep changes to layout-dependent IR local. Running a separate LLVM process
    // per group would cost more than it saves, so only use this policy in process.
    private static final int AVERAGE_METHODS_PER_BATCH = 8;

    private HostedMethod[] methodIndex;
    private final Path basePath;
    private final List<Integer> batchStarts = new ArrayList<>();
    private boolean individual;
    private final LLVMObjectFileReader objectFileReader;
    private final List<ObjectFile.Symbol> globalSymbols = new ArrayList<>();
    private final StackMapDumper stackMapDumper;
    private final LLVMBatchCompiler batchCompiler;

    public LLVMNativeImageCodeCache(Map<HostedMethod, CompilationResult> compilations, NativeImageHeap imageHeap, Platform targetPlatform, Path tempDir) {
        this(compilations, imageHeap, targetPlatform, tempDir, LLVMBatchCompiler.EXTERNAL_TOOLS);
    }

    public LLVMNativeImageCodeCache(Map<HostedMethod, CompilationResult> compilations, NativeImageHeap imageHeap, Platform targetPlatform, Path tempDir, LLVMBatchCompiler batchCompiler) {
        super(compilations, imageHeap, targetPlatform);
        this.batchCompiler = batchCompiler;

        try {
            basePath = tempDir.resolve("llvm");
            Files.createDirectory(basePath);
        } catch (IOException e) {
            throw new GraalError(e);
        }

        this.stackMapDumper = getStackMapDumper(LLVMOptions.DumpLLVMStackMap.hasBeenSet());
        this.objectFileReader = new LLVMObjectFileReader(stackMapDumper);
    }

    @Override
    public int getCodeCacheSize() {
        return getCodeAreaSize();
    }

    @Override
    public boolean definesTextSectionBoundarySymbols() {
        return false;
    }

    @Override
    public int codeSizeFor(HostedMethod method) {
        return compilationResultFor(method).getTargetCodeSize();
    }

    @Override
    @SuppressWarnings({"unused", "try"})
    public void layoutMethods(DebugContext debug, BigBang bb) {
        try (Indent indent = debug.logAndIndent("layout methods")) {
            BatchExecutor executor = new BatchExecutor(debug, bb);
            try (StopTimer t = TimerCollection.createTimerAndStart("(bitcode)")) {
                indexBitcode();
            }
            int numBatches;
            try (StopTimer t = TimerCollection.createTimerAndStart("(prelink)")) {
                numBatches = createBitcodeBatches();
            }
            try (StopTimer t = TimerCollection.createTimerAndStart("(llvm)")) {
                compileBitcodeBatches(executor, debug, numBatches);
            }
            try (StopTimer t = TimerCollection.createTimerAndStart("(postlink)")) {
                linkCompiledBatches(debug, executor, numBatches);
            }
        }
    }

    private void indexBitcode() {
        // Keep the code layouter's order, including its reserved method at index zero. Worker
        // scheduling must not affect function numbers or LLVM's choice of optimization peers.
        methodIndex = getOrderedCompilations().stream().map(Pair::getLeft).toArray(HostedMethod[]::new);
    }

    private int createBitcodeBatches() {
        int maximum = LLVMOptions.LLVMMaxFunctionsPerBatch.getValue();
        individual = maximum == 1;
        boolean automatic = batchCompiler != LLVMBatchCompiler.EXTERNAL_TOOLS && !LLVMOptions.LLVMMaxFunctionsPerBatch.hasBeenSet();
        var used = new HashSet<Long>();
        int start = 0;
        for (int i = 0; i < methodIndex.length; i++) {
            long base = LLVMPatchpoints.baseFor(methodIndex[i].getUniqueShortName());
            /*
             * Cut on stable symbols so a new method only perturbs its own neighborhood. Respect
             * an explicit batch size. A hash collision always forces a new object, because the
             * stack map reader resolves IDs within one object at a time.
             */
            boolean boundary = automatic && (base >>> 32) % AVERAGE_METHODS_PER_BATCH == 0;
            if (i != start && (boundary || i - start == maximum || used.contains(base))) {
                batchStarts.add(start);
                start = i;
                used.clear();
            }
            used.add(base);
        }
        batchStarts.add(start);
        batchStarts.add(methodIndex.length);
        return batchStarts.size() - 1;
    }

    private void compileBitcodeBatches(BatchExecutor executor, DebugContext debug, int numBatches) {
        stackMapDumper.startDumpingFunctions();
        LLVMObjectCache cache = batchCompiler.objectCache();
        executor.forEach(numBatches, batchId -> _ -> {
            int start = getBatchStart(batchId);
            int end = getBatchEnd(batchId);
            Path objectPath = getBatchCompiledPath(batchId);
            var key = cache == null ? null : cache.key(start, end, id -> compilationResultFor(methodIndex[id]).getTargetCode());
            boolean restored = cache != null && cache.restore(key, objectPath, end - start);
            if (!restored) {
                List<String> batchInputs = new ArrayList<>(end - start);
                for (int id = start; id < end; id++) {
                    try (FileOutputStream fos = new FileOutputStream(getBitcodePath(id).toString())) {
                        fos.write(compilationResultFor(methodIndex[id]).getTargetCode());
                    } catch (IOException e) {
                        throw new GraalError(e);
                    }
                    batchInputs.add(getBitcodeFilename(id));
                }
                batchCompiler.compileBatch(debug, batchInputs, getBatchBitcodeFilename(batchId), getBatchOptimizedFilename(batchId), getBatchCompiledFilename(batchId), basePath,
                                this::getFunctionName);
            }

            // Always join the object's stack maps to this build's call sites and debug info.
            LLVMStackMapInfo stackMap = objectFileReader.parseStackMap(objectPath);
            for (int id = start; id < end; id++) {
                objectFileReader.readStackMap(stackMap, compilationResultFor(methodIndex[id]), methodIndex[id], id);
            }
            if (cache != null && !restored) {
                cache.save(key, objectPath);
            }
        });
        if (cache != null) {
            cache.report(numBatches, methodIndex.length);
        }
    }

    private void linkCompiledBatches(DebugContext debug, BatchExecutor executor, int numBatches) {
        List<String> compiledBatches = IntStream.range(0, numBatches).mapToObj(this::getBatchCompiledFilename).collect(Collectors.toList());
        nativeLink(debug, getLinkedFilename(), compiledBatches, basePath, this::getFunctionName);

        LLVMTextSectionInfo textSectionInfo = objectFileReader.parseCode(getLinkedPath());

        List<Pair<HostedMethod, CompilationResult>> orderedCompilations = getOrderedCompilations();
        executor.forEach(orderedCompilations, pair -> _ -> {
            HostedMethod method = pair.getLeft();
            method.setCodeAddressOffset(textSectionInfo.getOffset(method.getUniqueShortName()));
        });
        orderedCompilations.sort(Comparator.comparingInt(o -> o.getLeft().getCodeAddressOffset()));

        executor.forEach(orderedCompilations.size(), i -> _ -> {
            var pair = orderedCompilations.get(i);
            HostedMethod method = pair.getLeft();
            CompilationResult compilation = pair.getRight();
            int offset = method.getCodeAddressOffset();
            HostedMethod nextMethod = i + 1 == orderedCompilations.size() ? null : orderedCompilations.get(i + 1).getLeft();
            int nextFunctionStartOffset = nextMethod == null ? NumUtil.safeToInt(textSectionInfo.getCodeSize()) : nextMethod.getCodeAddressOffset();
            VMError.guarantee(offset < nextFunctionStartOffset, "Methods %s and %s have the same offset: %d", method, nextMethod == null ? "end of section" : nextMethod, offset);
            int functionSize = nextFunctionStartOffset - offset;

            compilation.setTargetCode(null, functionSize);
        });

        stackMapDumper.dumpOffsets(textSectionInfo);
        stackMapDumper.close();

        llvmCleanupStackMaps(debug, getLinkedFilename(), basePath);
        long codeAreaSize = textSectionInfo.getCodeSize();
        assert codeAreaSize <= Integer.MAX_VALUE;
        llvmCleanupRISCVAttributes(debug, getLinkedFilename(), basePath);
        llvmAddTextSectionSymbols(debug, getLinkedFilename(), NativeImage.getTextSectionStartSymbol(), NativeImage.getTextSectionEndSymbol(), codeAreaSize, basePath);
        setCodeAreaSize((int) textSectionInfo.getCodeSize());
    }

    private Path getBitcodePath(int id) {
        return basePath.resolve(getBitcodeFilename(id));
    }

    private String getBitcodeFilename(int id) {
        return "f" + id + ".bc";
    }

    private String getBatchBitcodeFilename(int id) {
        return (individual ? "f" : "b") + id + ".bc";
    }

    private String getBatchOptimizedFilename(int id) {
        return (individual ? "f" : "b") + id + "o.bc";
    }

    private Path getBatchCompiledPath(int id) {
        return basePath.resolve(getBatchCompiledFilename(id));
    }

    private String getBatchCompiledFilename(int id) {
        return (individual ? "f" : "b") + id + ".o";
    }

    private Path getLinkedPath() {
        return basePath.resolve(getLinkedFilename());
    }

    private static String getLinkedFilename() {
        return "llvm.o";
    }

    private int getBatchStart(int id) {
        return batchStarts.get(id);
    }

    private int getBatchEnd(int id) {
        return batchStarts.get(id + 1);
    }

    private String getFunctionName(String fileName) {
        String function;
        if (fileName.equals("llvm.o")) {
            function = "the final object file";
        } else {
            char type = fileName.charAt(0);
            String idString = fileName.substring(1, fileName.indexOf('.'));
            if (idString.charAt(idString.length() - 1) == 'o') {
                idString = idString.substring(0, idString.length() - 1);
            }
            int id = Integer.parseInt(idString);

            switch (type) {
                case 'f':
                    function = methodIndex[id].getQualifiedName();
                    break;
                case 'b':
                    function = "batch " + id + " (f" + getBatchStart(id) + "-f" + getBatchEnd(id) + "). Use -H:LLVMMaxFunctionsPerBatch=1 to compile each method individually.";
                    break;
                default:
                    throw shouldNotReachHereUnexpectedInput(type);
            }
        }
        return function + " (" + basePath.resolve(fileName) + ")";
    }

    @Override
    public void patchAndWriteCode(DebugContext debug, RelocatableBuffer buffer, ObjectFile objectFile, boolean releaseCodeEmissionState) {
        patchMethods(objectFile);
        /* Code is written at link stage; only the relocation metadata is emitted here. */
        if (releaseCodeEmissionState) {
            clearCodeEmissionState(getOrderedCompilations());
        }
    }

    private void patchMethods(ObjectFile objectFile) {
        Element rodataSection = objectFile.elementForName(SectionName.RODATA.getFormatDependentName(objectFile.getFormat()));
        Element rwdataSection = objectFile.elementForName(SectionName.DATA.getFormatDependentName(objectFile.getFormat()));
        for (Pair<HostedMethod, CompilationResult> pair : getOrderedCompilations()) {
            CompilationResult result = pair.getRight();
            for (DataPatch dataPatch : result.getDataPatches()) {
                if (dataPatch.reference instanceof CGlobalDataDirectReference ref) {
                    CGlobalDataInfo info = ref.getDataInfo();
                    CGlobalDataImpl<?> data = info.getData();
                    if (info.isSymbolReference() && !isImageHeapSymbol(data.symbolName) && objectFile.getOrCreateSymbolTable().getSymbol(data.symbolName) == null) {
                        objectFile.createUndefinedSymbol(data.symbolName, true);
                    }

                    String symbolName = (String) dataPatch.note;
                    if (data.symbolName == null && objectFile.getOrCreateSymbolTable().getSymbol(symbolName) == null) {
                        objectFile.createDefinedSymbol(symbolName, rwdataSection, info.getOffset() + RWDATA_CGLOBALS_PARTITION_OFFSET, 0, false, true, true);
                    }
                } else if (dataPatch.reference instanceof DataSectionReference) {
                    DataSectionReference reference = (DataSectionReference) dataPatch.reference;

                    int offset = reference.getOffset();

                    String symbolName = (String) dataPatch.note;
                    if (objectFile.getOrCreateSymbolTable().getSymbol(symbolName) == null) {
                        objectFile.createDefinedSymbol(symbolName, rodataSection, offset, 0, false, true, true);
                    }
                }
            }
        }
    }

    private static boolean isImageHeapSymbol(String symbolName) {
        return symbolName.equals(Isolates.IMAGE_HEAP_BEGIN_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_END_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_RELOCATABLE_BEGIN_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_RELOCATABLE_END_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_A_RELOCATABLE_POINTER_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_WRITABLE_BEGIN_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_WRITABLE_END_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_WRITABLE_PATCHED_BEGIN_SYMBOL_NAME) ||
                        symbolName.equals(Isolates.IMAGE_HEAP_WRITABLE_PATCHED_END_SYMBOL_NAME);
    }

    @Override
    public NativeTextSectionImpl getTextSectionImpl(RelocatableBuffer buffer, ObjectFile objectFile, NativeImageCodeCache codeCache) {
        return new NativeTextSectionImpl(buffer, objectFile, codeCache) {
            @Override
            protected void defineMethodSymbol(String name, boolean global, boolean exported, Element section, HostedMethod method, CompilationResult result) {
                ObjectFile.Symbol symbol = objectFile.createUndefinedSymbol(name, true);
                if (global) {
                    globalSymbols.add(symbol);
                }
            }

            /*
             * The real text content is linked from llvm.o. Keep this section present while building
             * the image object, but do not emit a second zero-filled text section into that object.
             */
            @Override
            public int getOrDecideSize(Map<Element, LayoutDecisionMap> alreadyDecided, int sizeHint) {
                return 0;
            }

            @Override
            public byte[] getOrDecideContent(Map<Element, LayoutDecisionMap> alreadyDecided, byte[] contentHint) {
                return new byte[0];
            }

            @Override
            public int getMemSize(Map<Element, LayoutDecisionMap> alreadyDecided) {
                return 0;
            }
        };
    }

    @Override
    public Path[] getCCInputFiles(Path tempDirectory, String imageName) {
        Path[] allInputFiles;
        if (LLVMOptions.UseLLVMDataSection.getValue()) {
            allInputFiles = new Path[2];
            allInputFiles[0] = basePath.resolve(LLVMObjectFile.getLinkedFilename());
        } else {
            Path[] nativeImageFiles = super.getCCInputFiles(tempDirectory, imageName);
            allInputFiles = Arrays.copyOf(nativeImageFiles, nativeImageFiles.length + 1);
        }
        Path bitcodeFileName = getLinkedPath();
        allInputFiles[allInputFiles.length - 1] = bitcodeFileName;
        return allInputFiles;
    }

    @Override
    public List<ObjectFile.Symbol> getSymbols(ObjectFile objectFile) {
        return globalSymbols;
    }

    private StackMapDumper getStackMapDumper(boolean enable) {
        if (enable) {
            return new EnabledStackMapDumper();
        } else {
            return new DisabledStackMapDumper();
        }
    }

    public interface StackMapDumper {
        void dumpOffsets(LLVMTextSectionInfo textSectionInfo);

        void startDumpingFunctions();

        void startDumpingFunction(String methodSymbolName, int id, int totalFrameSize);

        void dumpCallSite(Call call, int actualPcOffset, SubstrateReferenceMap referenceMap);

        void endDumpingFunction();

        void close();
    }

    private final class EnabledStackMapDumper implements StackMapDumper {
        private final FileWriter stackMapDump;

        {
            try {
                stackMapDump = new FileWriter(LLVMOptions.DumpLLVMStackMap.getValue());
            } catch (IOException e) {
                throw new GraalError(e);
            }
        }

        private final ThreadLocal<StringBuilder> functionDump = new ThreadLocal<>();

        @Override
        public void dumpOffsets(LLVMTextSectionInfo textSectionInfo) {
            dump("\nOffsets\n=======\n");
            List<Pair<HostedMethod, CompilationResult>> orderedCompilations = getOrderedCompilations();
            for (int i = 0; i < orderedCompilations.size(); ++i) {
                var pair = orderedCompilations.get(i);
                int startOffset = pair.getLeft().getCodeAddressOffset();
                CompilationResult compilationResult = pair.getRight();
                assert i == 0 || checkPreviousFunctionEnd(orderedCompilations.get(i - 1), startOffset) : orderedCompilations.get(i - 1).getRight().getName();

                String methodName = textSectionInfo.getSymbol(startOffset);
                dump("[" + startOffset + "] " + methodName + " (" + compilationResult.getTargetCodeSize() + ")\n");
            }
        }

        private static boolean checkPreviousFunctionEnd(Pair<HostedMethod, CompilationResult> previousPair, int startOffset) {
            return previousPair.getLeft().getCodeAddressOffset() + previousPair.getRight().getTargetCodeSize() == startOffset;
        }

        @Override
        public void startDumpingFunctions() {
            dump("Patchpoints\n===========\n");
        }

        @Override
        public void startDumpingFunction(String methodSymbolName, int id, int totalFrameSize) {
            StringBuilder builder = new StringBuilder();
            builder.append(methodSymbolName);
            builder.append(" -> f");
            builder.append(id);
            builder.append(" (");
            builder.append(totalFrameSize);
            builder.append(")\n");
            functionDump.set(builder);
        }

        @Override
        public void dumpCallSite(Call call, int actualPcOffset, SubstrateReferenceMap referenceMap) {
            StringBuilder builder = functionDump.get();
            builder.append("  [");
            builder.append(actualPcOffset);
            builder.append("] -> ");
            builder.append(call.target != null ? ((HostedMethod) call.target).format("%H.%n") : "???");
            builder.append(" (");
            builder.append(call.pcOffset);
            builder.append(") ");
            referenceMap.dump(builder);
            builder.append("\n");
        }

        @Override
        public void endDumpingFunction() {
            dump(functionDump.get().toString());
        }

        @Override
        public void close() {
            try {
                stackMapDump.close();
            } catch (IOException e) {
                throw new GraalError(e);
            }
        }

        private void dump(String str) {
            try {
                stackMapDump.write(str);
            } catch (IOException e) {
                throw new GraalError(e);
            }
        }
    }

    private static final class DisabledStackMapDumper implements StackMapDumper {
        @Override
        public void dumpOffsets(LLVMTextSectionInfo textSectionInfo) {
        }

        @Override
        public void startDumpingFunctions() {
        }

        @Override
        public void startDumpingFunction(String methodSymbolName, int id, int totalFrameSize) {
        }

        @Override
        public void dumpCallSite(Call call, int actualPcOffset, SubstrateReferenceMap referenceMap) {
        }

        @Override
        public void endDumpingFunction() {
        }

        @Override
        public void close() {
        }
    }
}
