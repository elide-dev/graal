/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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
package jdk.graal.compiler.asm.amd64.test;

import java.util.EnumSet;
import java.util.HexFormat;
import java.util.function.Consumer;

import org.junit.Test;

import jdk.graal.compiler.asm.amd64.AMD64Address;
import jdk.graal.compiler.asm.amd64.AMD64Assembler;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.core.common.Stride;
import jdk.graal.compiler.test.GraalTest;
import jdk.vm.ci.amd64.AMD64;
import jdk.vm.ci.amd64.AMD64.CPUFeature;
import jdk.vm.ci.code.TargetDescription;

/**
 * Encodings of the CET shadow stack instructions, checked against the Intel SDM (and GNU as).
 */
public class AMD64ShadowStackInstructionsTest extends GraalTest {

    // Expected bytes are from GNU as 2.46. Only encoding is exercised; the target need not match the host.
    private static final TargetDescription TARGET = new TargetDescription(new AMD64(EnumSet.of(CPUFeature.SSE, CPUFeature.SSE2)), true, 16, 4096, true);

    @Test
    public void rdsspq() {
        assertEncoding("f3 48 0f 1e c8", asm -> asm.rdsspq(AMD64.rax));
        assertEncoding("f3 48 0f 1e cb", asm -> asm.rdsspq(AMD64.rbx));
        assertEncoding("f3 48 0f 1e cc", asm -> asm.rdsspq(AMD64.rsp));
        assertEncoding("f3 49 0f 1e c8", asm -> asm.rdsspq(AMD64.r8));
        assertEncoding("f3 49 0f 1e cb", asm -> asm.rdsspq(AMD64.r11));
        assertEncoding("f3 49 0f 1e cf", asm -> asm.rdsspq(AMD64.r15));
    }

    @Test
    public void incsspq() {
        assertEncoding("f3 48 0f ae e8", asm -> asm.incsspq(AMD64.rax));
        assertEncoding("f3 48 0f ae e9", asm -> asm.incsspq(AMD64.rcx));
        assertEncoding("f3 48 0f ae ef", asm -> asm.incsspq(AMD64.rdi));
        assertEncoding("f3 49 0f ae e8", asm -> asm.incsspq(AMD64.r8));
        assertEncoding("f3 49 0f ae ef", asm -> asm.incsspq(AMD64.r15));
    }

    @Test
    public void rstorssp() {
        assertEncoding("f3 0f 01 28", asm -> asm.rstorssp(new AMD64Address(AMD64.rax)));
        assertEncoding("f3 0f 01 2c 24", asm -> asm.rstorssp(new AMD64Address(AMD64.rsp)));
        assertEncoding("f3 0f 01 6d 08", asm -> asm.rstorssp(new AMD64Address(AMD64.rbp, 8)));
        assertEncoding("f3 41 0f 01 6c 24 f8", asm -> asm.rstorssp(new AMD64Address(AMD64.r12, -8)));
        assertEncoding("f3 41 0f 01 ac cd 00 01 00 00", asm -> asm.rstorssp(new AMD64Address(AMD64.r13, AMD64.rcx, Stride.S8, 0x100)));
    }

    @Test
    public void saveprevssp() {
        assertEncoding("f3 0f 01 ea", AMD64Assembler::saveprevssp);
    }

    private void assertEncoding(String expected, Consumer<AMD64MacroAssembler> emitter) {
        AMD64MacroAssembler asm = new AMD64MacroAssembler(TARGET);
        emitter.accept(asm);
        assertDeepEquals(expected, HexFormat.ofDelimiter(" ").formatHex(asm.copy(0, asm.position())));
    }
}
