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
package com.oracle.svm.hosted.foreign;

/**
 * Leaf functions for the FFM upcall ABI in AbiUtils. No stack adjustment, argument shuffle or
 * call through a dispatcher. The existing stub handles thread attachment and the return value.
 */
final class LinkedUpcallAssembly {
    private LinkedUpcallAssembly() {
    }

    private static final String ENTRY = "__svm_ffi_upcall_";

    static String unix(int count, String records, String offsets, int stride, boolean arm, boolean darwin) {
        String prefix = darwin ? "_" : "";
        String data = prefix + records;
        String table = prefix + offsets;
        String visibility = darwin ? ".private_extern " : ".hidden ";
        StringBuilder out = new StringBuilder();
        if (!darwin) {
            /* Native Image references external C symbols as functions. Define data explicitly. */
            out.append(".type ").append(data).append(",%object\n.size ").append(data).append(",").append(count * stride).append('\n');
            out.append(".type ").append(table).append(",%object\n.size ").append(table).append(",").append(count * Integer.BYTES).append('\n');
        }
        out.append(darwin ? ".section __DATA,__data\n" : ".bss\n");
        out.append(".p2align 3\n.globl ").append(data).append('\n').append(visibility).append(data).append('\n');
        out.append(data).append(":\n.space ").append(count * stride).append('\n');
        out.append(darwin ? ".section __TEXT,__const\n" : ".section .rodata\n");
        out.append(".p2align 2\n.globl ").append(table).append('\n').append(visibility).append(table).append('\n');
        out.append(table).append(":\n");
        for (int i = 0; i < count; i++) {
            out.append(".long ").append(prefix).append(ENTRY).append(i).append(" - ").append(table).append('\n');
        }
        out.append(".text\n");
        for (int i = 0; i < count; i++) {
            String name = prefix + ENTRY + i;
            String record = data + "+" + (stride * i);
            out.append(".p2align 4\n");
            if (!darwin) {
                out.append(".type ").append(name).append(",%function\n");
            }
            out.append(name).append(":\n.cfi_startproc\n");
            if (arm) {
                out.append("hint #34\n"); // BTI c
                if (darwin) {
                    out.append("adrp x16, ").append(data).append("@PAGE+").append(stride * i).append('\n');
                    out.append("add x16, x16, ").append(data).append("@PAGEOFF+").append(stride * i).append('\n');
                } else {
                    out.append("adrp x16, ").append(record).append("\nadd x16, x16, :lo12:").append(record).append('\n');
                }
                /* x8 is the indirect result register. x16 is the ABI scratch register for calls. */
                out.append("ldp x12, x11, [x16]\nldr x16, [x16, #16]\nbr x16\n");
            } else {
                out.append("endbr64\nmovq ").append(record).append("(%rip), %r11\nmovq ").append(record).append("+8(%rip), %r10\njmp *").append(record).append("+16(%rip)\n");
            }
            out.append(".cfi_endproc\n");
            if (!darwin) {
                out.append(".size ").append(name).append(", .-").append(name).append('\n');
            }
        }
        if (!darwin) {
            /* This input must not clear the final link's IBT/SHSTK or BTI/PAC properties. */
            out.append(".section .note.GNU-stack,\"\",%progbits\n.section .note.gnu.property,\"a\",%note\n.p2align 3\n");
            out.append(".long 4,16,5\n.asciz \"GNU\"\n.long ").append(arm ? "0xc0000000" : "0xc0000002").append(",4,3,0\n");
        }
        return out.toString();
    }

    static String windows(int count, String records, String offsets, int stride) {
        StringBuilder out = new StringBuilder();
        out.append(".data?\nALIGN 8\nPUBLIC ").append(records).append('\n').append(records).append(" BYTE ").append(count * stride).append(" DUP (?)\n");
        out.append(".code\n");
        for (int i = 0; i < count; i++) {
            String name = ENTRY + i;
            String record = records + "+" + (i * stride);
            out.append("ALIGN 16\n").append(name).append(" PROC FRAME\n.endprolog\n");
            out.append("DB 0F3h, 00Fh, 01Eh, 0FAh\n"); // ENDBR64
            out.append("mov r11, QWORD PTR [").append(record).append("]\nmov r10, QWORD PTR [").append(record).append("+8]\njmp QWORD PTR [").append(record).append("+16]\n");
            out.append(name).append(" ENDP\n");
        }
        /* MASM can resolve differences within one section without base relocations. */
        out.append("ALIGN 4\nPUBLIC ").append(offsets).append('\n').append(offsets).append(" ");
        for (int i = 0; i < count; i++) {
            out.append("DWORD ").append(ENTRY).append(i).append(" - ").append(offsets).append('\n');
        }
        return out.append("END\n").toString();
    }
}
