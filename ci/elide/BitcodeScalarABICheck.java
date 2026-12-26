package com.oracle.svm.core.graal.bitcode;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

/** Cross-check the scalar backend's actual MC admission rules against a local LLVM toolchain. */
public final class BitcodeScalarABICheck {
    private static final BitcodeScalarABI WINDOWS = BitcodeScalarABI.WINDOWS_AMD64;

    private static String compile(String llc, BitcodeScalarABI abi, String type, int count, String body) throws Exception {
        var process = new ProcessBuilder(llc, "-O2", "-mtriple=" + abi.triple, "-show-mc-encoding", "-", "-o", "-")
                        .redirectErrorStream(true).start();
        try (var out = process.getOutputStream()) {
            out.write((abi.header(type, count) + body + "\n}\n").getBytes(StandardCharsets.UTF_8));
        }
        String assembly = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new AssertionError(assembly);
        }
        return assembly;
    }

    private static String encoding(BitcodeScalarABI abi, String assembly, int count) {
        return HexFormat.of().formatHex(abi.extract(assembly, count).orElseThrow(() -> new AssertionError(assembly)));
    }

    private static void reject(BitcodeScalarABI abi, String assembly, int count) {
        if (abi.extract(assembly, count).isPresent()) {
            throw new AssertionError("Unexpectedly admitted " + assembly);
        }
    }

    private static void checkWindows(String llc) throws Exception {
        if (!WINDOWS.registers.equals(List.of("rdx", "r8", "r9")) || !WINDOWS.result.equals("rax")) {
            throw new AssertionError("Scalar mapping must match SubstrateAMD64RegisterConfig");
        }
        // The extracted bytes must be exactly one MOV into EAX/RAX from the corresponding
        // Java argument. The synthetic RCX argument must never reach an admitted instruction.
        for (String type : List.of("i32", "i64")) {
            var expected = type.equals("i32") ? List.of("89d0", "4489c0", "4489c8") : List.of("4889d0", "4c89c0", "4c89c8");
            for (int i = 0; i < 3; i++) {
                String assembly = compile(llc, WINDOWS, type, 3, "ret " + type + " %p" + i);
                if (!encoding(WINDOWS, assembly, 3).equals(expected.get(i))) {
                    throw new AssertionError("Unexpected Microsoft ABI input register " + assembly);
                }
                reject(WINDOWS, assembly, i);
            }
        }
        reject(WINDOWS, compile(llc, WINDOWS, "i64", 3, "ret i64 %reserved"), 3);
        for (String unhandled : List.of("movq %rcx, %rax", "movq %rdi, %rax", "movq %rdx, %r8", "imulq %rax",
                        "movq 40(%rsp), %rax", "movq (%rdx), %rax", "leaq (%rsp,%r8), %rax", "addq %rax, %rdx", "callq helper")) {
            reject(WINDOWS, "scalar:\n" + unhandled + " # encoding: [0x01]\nretq # encoding: [0xc3]\n", 3);
        }
    }

    public static void main(String[] args) throws Exception {
        checkWindows(args[0]);
        for (var abi : BitcodeScalarABI.values()) {
            for (String type : List.of("i32", "i64")) {
                String assembly = compile(args[0], abi, type, 2, "%sum = add " + type + " %p0, %p1\nret " + type + " %sum");
                encoding(abi, assembly, 2);
                reject(abi, assembly.replace("ret", "jmp"), 2);
                reject(abi, assembly.replace("encoding: [", "encoding: [A,"), 2);
                reject(abi, assembly, 4);
            }
        }
        System.out.println("Verified scalar LLVM register mapping and fallback on all four targets");
    }
}
