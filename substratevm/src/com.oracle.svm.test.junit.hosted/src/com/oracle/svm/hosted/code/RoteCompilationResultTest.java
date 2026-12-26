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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.code.SharedCompilationResult;
import com.oracle.svm.hosted.SecurityServicesFeature;
import com.oracle.svm.hosted.code.RoteCompilationCache.Entry;
import com.oracle.svm.hosted.code.RoteCompilationResult.CallPatch;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue.Strings;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.CompilationIdentifier;
import jdk.graal.compiler.options.OptionValues;
import jdk.vm.ci.meta.JavaKind;

public class RoteCompilationResultTest {
    private static final String AMD64 = "AMD64";
    private static final String AARCH64 = "AArch64";

    @Test
    public void deoptFrameOnlyDropsDeadSlots() {
        var source = new JavaKind[]{JavaKind.Object, JavaKind.Long, JavaKind.Illegal};
        Assert.assertTrue(RoteDeoptTargets.compatible(source, source.clone()));
        Assert.assertTrue(RoteDeoptTargets.compatible(source, new JavaKind[]{JavaKind.Illegal, JavaKind.Long, JavaKind.Illegal}));
        Assert.assertFalse(RoteDeoptTargets.compatible(source, new JavaKind[]{JavaKind.Object, JavaKind.Long, JavaKind.Int}));
        Assert.assertFalse(RoteDeoptTargets.compatible(source, new JavaKind[]{JavaKind.Object, JavaKind.Double, JavaKind.Illegal}));
        Assert.assertFalse(RoteDeoptTargets.compatible(source, new JavaKind[]{JavaKind.Object, JavaKind.Long}));
        Assert.assertFalse(RoteDeoptTargets.compatible(null, source));
    }

    @Test
    public void dependencyArchiveLimitsPreferSortedJarMethodsThenFillWithPlatformCode() throws IOException {
        var methods = new TreeMap<String, Entry>();
        var jar = new Entry("\0", new byte[1], true, false);
        var sdk = new Entry("x", new byte[1], false, false);
        methods.put("d", jar);
        methods.put("c", jar);
        methods.put("b", new Entry("x", new byte[64], true, true));
        methods.put("a", sdk);
        methods.put("0".repeat(65536), jar);
        var byCount = new TreeMap<>(methods);
        RoteCompilationCache.limitEntries(byCount, 4096, 2);
        Assert.assertEquals(Map.of("b", methods.get("b"), "c", jar), byCount);
        // Each JAR record occupies 12 bytes. Modified UTF writes a NUL as two bytes, plus
        // one byte for the key, two length prefixes, a four-byte code length and one code byte.
        var exact = new TreeMap<>(methods);
        RoteCompilationCache.limitEntries(exact, 12, 10);
        Assert.assertEquals(Map.of("c", jar), exact);
        Assert.assertEquals(1L, byCount.values().stream().filter(Entry::postInline).count());
        Assert.assertEquals(0L, exact.values().stream().filter(Entry::postInline).count());
        RoteCompilationCache.limitEntries(methods, 23, 10);
        Assert.assertEquals(Map.of("a", sdk, "c", jar), methods);
    }

    @Test
    public void registrationDoesNotMaskTargetOrInitializationChanges() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        var providers = new OptionValues(defaults, SecurityServicesFeature.Options.AdditionalSecurityProviders, Strings.buildWithCommaDelimiter("example.Provider"));
        String baseline = RoteCompilationCache.options(defaults);
        Assert.assertNotNull(baseline);
        Assert.assertEquals(baseline, RoteCompilationCache.options(providers));
        Assert.assertNotEquals(baseline, RoteCompilationCache.options(new OptionValues(providers, SubstrateOptions.SharedArenaSupport, false)));
        Assert.assertNotEquals(baseline, RoteCompilationCache.options(new OptionValues(providers, SubstrateOptions.UseLibC, "musl")));
        Assert.assertNotEquals(baseline, RoteCompilationCache.options(new OptionValues(providers, FutureDefaultsOptions.FutureDefaults, Strings.buildWithCommaDelimiter("all"))));
    }

    @Test
    public void ignoresOnlyDisassemblyCommentsWhenCollectingPatches() {
        var result = new CompilationResult(CompilationIdentifier.INVALID_COMPILATION_ID);
        result.addAnnotation(new CompilationResult.CodeComment(0, "[method prologue]"));
        result.addAnnotation(new CompilationResult.CodeComment(16, "[method epilogue]"));
        Assert.assertTrue(RoteCompilationResult.callPatches(result).isEmpty());
        var patch = new CallPatch(16, 4);
        result.addAnnotation(patch);
        Assert.assertEquals(Map.of(16, patch), RoteCompilationResult.callPatches(result));
        result.addAnnotation(new CallPatch(16, 4));
        Assert.assertNull(RoteCompilationResult.callPatches(result));

        var jump = new CompilationResult(CompilationIdentifier.INVALID_COMPILATION_ID);
        jump.addAnnotation(new CompilationResult.JumpTable(0, 1, 2, CompilationResult.JumpTable.EntryFormat.OFFSET_ONLY));
        Assert.assertNull(RoteCompilationResult.callPatches(jump));
    }

    @Test
    public void relocatesRelativeCallsAndConditionalBranchesOnAMD64() {
        byte[] code = {7, (byte) 0xe8, 0, 0, 0, 0, 0x0f, (byte) 0x85, 0, 0, 0, 0, 9};
        Assert.assertTrue(RoteCompilationResult.validInstruction(AMD64, 1, 5, code, code.length));
        Assert.assertTrue(RoteCompilationResult.validInstruction(AMD64, 6, 6, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AMD64, 6, 6, code, 11));
        new CallPatch(1, 5).patch(100, 15, code);
        new CallPatch(6, 6).patch(100, -2, code);
        Assert.assertArrayEquals(new byte[]{7, (byte) 0xe8, 10, 0, 0, 0, 0x0f, (byte) 0x85, -8, -1, -1, -1, 9}, code);
        Assert.assertFalse(RoteCompilationResult.validInstruction(AMD64, 1, 5, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AMD64, 6, 6, code, code.length));
    }

    @Test
    public void preservesLinkBitAndInstructionRelativeOffsetsOnAArch64() {
        byte[] code = {0, 0, 0, (byte) 0x94, 0, 0, 0, 0x14};
        Assert.assertTrue(RoteCompilationResult.validInstruction(AARCH64, 0, 4, code, code.length));
        Assert.assertTrue(RoteCompilationResult.validInstruction(AARCH64, 4, 4, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AMD64, 0, 4, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction("unknown", 0, 4, code, code.length));
        new CallPatch(0, 4).patch(128, 12, code);
        new CallPatch(4, 4).patch(128, -4, code);
        Assert.assertArrayEquals(new byte[]{3, 0, 0, (byte) 0x94, -1, -1, -1, 0x17}, code);
        Assert.assertFalse(RoteCompilationResult.validInstruction(AARCH64, 0, 4, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AARCH64, 4, 4, code, code.length));
    }

    @Test
    public void rejectsMalformedAndOverlappingPatches() throws IOException {
        var used = new BitSet();
        RoteCompilationResult.claimPatch(used, 8, 4);
        RoteCompilationResult.claimPatch(used, 4, 4);
        Assert.assertThrows(IOException.class, () -> RoteCompilationResult.claimPatch(used, 4, 4));
        Assert.assertThrows(IOException.class, () -> RoteCompilationResult.claimPatch(used, 0, 5));
        Assert.assertThrows(IOException.class, () -> RoteCompilationResult.claimPatch(used, 11, 4));
        byte[] code = {0, 0, 0, 0, 0x14};
        Assert.assertFalse(RoteCompilationResult.validInstruction(AMD64, 0, 5, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AARCH64, 1, 4, code, code.length));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AARCH64, 0, 4, code, Integer.MIN_VALUE));
        Assert.assertFalse(RoteCompilationResult.validInstruction(AARCH64, Integer.MAX_VALUE, 4, code, code.length));
    }

    private static byte[] body(String architecture, int framePointer, int prologues, int handlers) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(8);
            out.writeLong(0);
            out.writeInt(-1);
            out.writeInt(1);
            out.writeInt(16);
            out.writeInt(-1);
            out.writeInt(16);
            if (architecture.equals(AMD64)) {
                out.writeInt(8);
            }
            out.writeInt(framePointer);
            out.writeInt(prologues);
            for (int i = 0; i < prologues; i++) {
                out.writeInt(0);
                out.writeUTF("PROLOGUE_START");
            }
            out.writeInt(handlers);
            for (int i = 0; i < handlers; i++) {
                out.writeInt(0);
                out.writeInt(i + 1);
            }
            out.writeInt(0);
            out.writeInt(0);
        }
        return bytes.toByteArray();
    }

    private static SharedCompilationResult read(String architecture, byte[] bytes) throws IOException {
        var result = new SharedCompilationResult(CompilationIdentifier.INVALID_COMPILATION_ID, "test") {
        };
        RoteCompilationResult.readBody(result, bytes, Map.of(), architecture);
        return result;
    }

    @Test
    public void validatesFrameBoundsAndConflictingMetadata() throws IOException {
        var amd = read(AMD64, body(AMD64, 0, 1, 1));
        Assert.assertEquals(8, amd.getFrameSize());
        Assert.assertEquals(0, amd.getFramePointerSaveAreaOffset());
        Assert.assertEquals(1, amd.getMarks().size());
        Assert.assertEquals(1, amd.getExceptionHandlers().size());
        var arm = read(AARCH64, body(AARCH64, -1, 0, 0));
        Assert.assertEquals(16, arm.getTotalFrameSize());
        Assert.assertFalse(arm.hasFramePointerSaveAreaOffset());
        Assert.assertThrows(IOException.class, () -> read(AMD64, body(AMD64, -2, 0, 0)));
        Assert.assertThrows(IOException.class, () -> read(AMD64, body(AMD64, 12, 0, 0)));
        Assert.assertThrows(IOException.class, () -> read(AARCH64, body(AARCH64, 0, 0, 0)));
        Assert.assertThrows(IOException.class, () -> read(AMD64, body(AMD64, 0, 2, 0)));
        Assert.assertThrows(IOException.class, () -> read(AMD64, body(AMD64, 0, 1, 2)));
    }

    @Test
    public void rejectsTruncatedBodiesTrailingBytesAndUnknownTargets() throws IOException {
        var data = body(AMD64, -1, 0, 0);
        for (int length = 0; length < data.length; length++) {
            var truncated = Arrays.copyOf(data, length);
            Assert.assertThrows(IOException.class, () -> read(AMD64, truncated));
        }
        Assert.assertThrows(IOException.class, () -> read(AMD64, Arrays.copyOf(data, data.length + 1)));
        Assert.assertThrows(IOException.class, () -> read("unknown", data));
        data[data.length - 1] = 1;
        Assert.assertThrows(IOException.class, () -> read(AMD64, Arrays.copyOf(data, data.length + 2)));
    }
}
