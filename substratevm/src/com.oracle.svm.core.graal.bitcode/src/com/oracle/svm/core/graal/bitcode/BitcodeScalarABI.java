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
package com.oracle.svm.core.graal.bitcode;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The register contract between one LLVM expression and its containing SVM method. LLVM never
 * owns the frame. In particular, no Win64 call or unwind record is needed for this instruction.
 */
enum BitcodeScalarABI {
    LINUX_AMD64("x86_64-unknown-linux-gnu", "rax", "rdi", "rsi", "rdx"),
    WINDOWS_AMD64("x86_64-pc-windows-msvc", "rax", "rdx", "r8", "r9"),
    LINUX_AARCH64("aarch64-unknown-linux-gnu", "r0", "r0", "r1", "r2"),
    MACOS_AARCH64("arm64-apple-macos11", "r0", "r0", "r1", "r2");

    final String triple;
    final String result;
    final List<String> registers;

    BitcodeScalarABI(String triple, String result, String... registers) {
        this.triple = triple;
        this.result = result;
        this.registers = List.of(registers);
    }

    String header(String type, int parameters) {
        StringBuilder ir = new StringBuilder("define cc 107 ").append(type).append(" @scalar(");
        if (this == WINDOWS_AMD64) {
            /*
             * LLVM's Win64 cc 107 starts with RCX. SubstrateAMD64RegisterConfig starts Java
             * arguments in RDX, R8, R9. An unused parameter consumes RCX without a move or stack
             * space, and the first three real arguments then use exactly the SVM registers.
             */
            ir.append("i64 %reserved, ");
        }
        for (int i = 0; i < parameters; i++) {
            if (i > 0) {
                ir.append(", ");
            }
            ir.append(type).append(" %p").append(i);
        }
        return ir.append(") nounwind memory(none) {\n").toString();
    }

    /*
     * Take the encoding directly from LLVM's MC printer. Reject unresolved fixups, memory
     * operations, branches, spills and writes to any register other than the result. The final
     * return belongs to the temporary function and must never be copied into the SVM method.
     */
    private static final Pattern AMD64 = Pattern.compile("(?:add|sub|imul|and|or|xor|mov|neg|not|shl|shr|sal|sar)[lq]\\s+(?:(?:%[a-z0-9]+|\\$-?[0-9]+),\\s*)*%[er]ax");
    private static final Pattern LEA = Pattern.compile("lea[lq]\\s+-?[0-9]*\\(%[a-z0-9]+(?:,%[a-z0-9]+(?:,[1248])?)?\\),\\s*%[er]ax");
    private static final Pattern X86_REGISTER = Pattern.compile("%([a-z0-9]+)");
    private static final Pattern AARCH64 = Pattern.compile(
                    "(?:add|sub|mul|and|orr|eor|neg|mvn|lsl|lsr|asr|madd|msub|mov)\\s+[xw]0(?:,\\s*(?:[xw](?:[012]|zr)|#-?(?:0x[0-9a-f]+|[0-9]+)|lsl #[0-9]+))+");
    private static final Pattern ENCODING = Pattern.compile("(.+?)\\s+(?:#|//|;) encoding: \\[((?:0x[0-9a-f]{2},)*0x[0-9a-f]{2})\\]");

    Optional<byte[]> extract(String assembly, int parameters) {
        if (parameters < 1 || parameters > registers.size()) {
            return Optional.empty();
        }
        boolean amd64 = this == LINUX_AMD64 || this == WINDOWS_AMD64;
        var body = new ByteArrayOutputStream();
        boolean started = false;
        for (String raw : assembly.lines().toList()) {
            String line = raw.strip();
            if (!started) {
                started = line.startsWith("scalar:") || line.startsWith("_scalar:");
                continue;
            }
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//") || line.startsWith(";")) {
                continue;
            }
            var match = ENCODING.matcher(line);
            if (!match.matches()) {
                return Optional.empty();
            }
            String instruction = match.group(1);
            String bytes = match.group(2).replace("0x", "").replace(",", "");
            if (instruction.equals(amd64 ? "retq" : "ret")) {
                if (body.size() == 0 || !bytes.equals(amd64 ? "c3" : "c0035fd6")) {
                    return Optional.empty();
                }
                return Optional.of(body.toByteArray());
            }
            if (amd64) {
                if (!validAMD64(instruction, parameters) || bytes.length() > 30) {
                    return Optional.empty();
                }
            } else if (!AARCH64.matcher(instruction).matches() || bytes.length() != 8) {
                return Optional.empty();
            }
            body.writeBytes(HexFormat.of().parseHex(bytes));
        }
        return Optional.empty();
    }

    private boolean validAMD64(String instruction, int parameters) {
        // Single-operand IMUL implicitly overwrites RDX, a live input on both x86 ABIs.
        if (!(AMD64.matcher(instruction).matches() || LEA.matcher(instruction).matches()) || (instruction.startsWith("imul") && !instruction.contains(","))) {
            return false;
        }
        var operands = X86_REGISTER.matcher(instruction);
        while (operands.find()) {
            String name = switch (operands.group(1)) {
                case "eax" -> "rax";
                case "edi" -> "rdi";
                case "esi" -> "rsi";
                case "edx" -> "rdx";
                case "r8d" -> "r8";
                case "r9d" -> "r9";
                default -> operands.group(1);
            };
            if (!result.equals(name) && !registers.subList(0, parameters).contains(name)) {
                return false;
            }
        }
        return true;
    }
}
