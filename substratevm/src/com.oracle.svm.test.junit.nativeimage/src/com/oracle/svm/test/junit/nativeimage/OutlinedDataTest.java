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
package com.oracle.svm.test.junit.nativeimage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.VMRuntime;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.VMInspectionOptions;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.core.compress.XXH64;

/**
 * Tests outlined data (embedded sections or sidecars) with the heap-dump metadata
 * of the diagnostics role: heap dumps work with the section present, the section stays unmapped
 * until a heap dump needs it, and heap dumps degrade cleanly (or fail fatally with
 * {@code -XX:OutlinedData=require}) when the section is removed or corrupted. The degraded cases
 * run in child processes started from patched copies of this image.
 */
public class OutlinedDataTest {
    private static final String CHILD_PROPERTY = "svm.test.outlinedDataChild";
    private static final String MODE_FRESH = "fresh";
    private static final String MODE_MISSING = "missing";

    private static String childMode() {
        return System.getProperty(CHILD_PROPERTY);
    }

    private static boolean skipInChild(String mode) {
        String current = childMode();
        return current != null && !current.equals(mode);
    }

    private static void assumeOutlinedHeapDumpMetadata() {
        Assume.assumeTrue("Image built without heap dump support", VMInspectionOptions.hasHeapDumpSupport());
        Assume.assumeTrue("Image built without outlined data", OutlinedData.isEnabled());
    }

    @Test
    public void testXXH64() {
        if (childMode() != null) {
            return;
        }
        Assert.assertEquals(0xEF46DB3751D8E999L, XXH64.hash(new byte[0], 0, 0, 0));
        Assert.assertEquals(0x44BC2CF5AD770999L, XXH64.hash("abc".getBytes(StandardCharsets.US_ASCII), 0, 3, 0));
        Random random = new Random(42);
        for (int length : new int[]{0, 1, 3, 4, 7, 8, 31, 32, 33, 63, 64, 100, 4096, 65537}) {
            byte[] data = new byte[length + 5];
            random.nextBytes(data);
            long expected = XXH64.hash(data, 5, length, 7);
            try (PinnedObject pin = PinnedObject.create(data)) {
                Assert.assertEquals("length " + length, expected, XXH64.hash(pin.addressOfArrayElement(5), length, 7));
            }
        }
    }

    /** Heap dumps work with the section present and map the diagnostics role only on demand. */
    @Test
    public void testHeapDump() throws Exception {
        if (skipInChild(MODE_FRESH)) {
            return;
        }
        assumeOutlinedHeapDumpMetadata();
        if (MODE_FRESH.equals(childMode())) {
            Assert.assertFalse("Diagnostics role mapped although no heap dump was written", OutlinedData.isRoleMapped(OutlinedData.ROLE_DIAGNOSTICS));
            System.out.println("diagnostics role unmapped at startup");
        }
        Path dir = Files.createTempDirectory("outlined-data-test");
        Path file = dir.resolve("dump.hprof");
        try {
            VMRuntime.dumpHeap(file.toString(), false);
            Assert.assertTrue("heap dump too small", Files.size(file) > 1024);
            Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_DIAGNOSTICS));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testDiagnosticsRoleUnmappedAtStartup() throws Exception {
        if (childMode() != null) {
            return;
        }
        assumeOutlinedHeapDumpMetadata();
        ChildResult result = runChild(Path.of(ProcessProperties.getExecutableName()), MODE_FRESH);
        Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
        Assert.assertTrue(result.output, result.output.contains("diagnostics role unmapped at startup"));
    }

    /** In a child started from a copy without the section, heap dumps must be unsupported. */
    @Test
    public void testHeapDumpWithoutSection() throws Exception {
        if (MODE_MISSING.equals(childMode())) {
            assumeOutlinedHeapDumpMetadata();
            try {
                VMRuntime.dumpHeap(Files.createTempDirectory("outlined-data-child").resolve("dump.hprof").toString(), false);
                Assert.fail("Heap dump succeeded without the heap-dump metadata");
            } catch (UnsupportedOperationException e) {
                System.out.println("heap dump unsupported: " + e.getMessage());
            }
            return;
        }
        if (childMode() != null) {
            return;
        }
        assumeOutlinedHeapDumpMetadata();
        checkDegraded(false, OutlinedData.usesSidecars() ? "the sidecar is missing" : "the section is missing");
    }

    /** A blob that does not match its checksum is treated as missing. */
    @Test
    public void testHeapDumpWithCorruptSection() throws Exception {
        if (childMode() != null) {
            return;
        }
        assumeOutlinedHeapDumpMetadata();
        checkDegraded(true, "a blob does not match its checksum");
    }

    private static void checkDegraded(boolean corrupt, String reason) throws Exception {
        Path dir = Files.createTempDirectory("outlined-data-test");
        Path copy = dir.resolve("image");
        try {
            Files.copy(Path.of(ProcessProperties.getExecutableName()), copy);
            String suffix = OutlinedData.getSectionName(OutlinedData.ROLE_DIAGNOSTICS);
            if (!OutlinedData.usesSidecars()) {
                patchImage(copy, suffix, corrupt);
            } else if (corrupt) {
                byte[] data = Files.readAllBytes(Path.of(ProcessProperties.getExecutableName() + suffix));
                data[data.length - 1] ^= 0x5A;
                Files.write(Path.of(copy + suffix), data);
            }
            copy.toFile().setExecutable(true);

            ChildResult result = runChild(copy, MODE_MISSING);
            Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("heap dump unsupported: "));
            Assert.assertTrue(result.output, result.output.contains(reason));

            result = runChild(copy, MODE_MISSING, "-XX:OutlinedData=optional,diagnostics=require");
            Assert.assertNotEquals("Child did not fail with -XX:OutlinedData=require:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("Fatal error: the outlined image data of role 'diagnostics'"));
        } finally {
            Files.deleteIfExists(Path.of(copy + OutlinedData.getSectionName(OutlinedData.ROLE_DIAGNOSTICS)));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(dir);
        }
    }

    private record ChildResult(int exitCode, String output) {
    }

    private static ChildResult runChild(Path executable, String mode, String... options) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(List.of(options));
        command.add("-D" + CHILD_PROPERTY + "=" + mode);
        command.add("--run-explicit");
        command.add(OutlinedDataTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        return new ChildResult(process.waitFor(), output);
    }

    /**
     * Either renames the section (so that the image no longer has it, as if a tool removed it) or
     * flips a byte in the body of its first blob.
     */
    private static void patchImage(Path image, String sectionName, boolean corrupt) throws IOException {
        byte[] bytes = Files.readAllBytes(image);
        ByteBuffer elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long shoff = elf.getLong(0x28);
        int shentsize = elf.getShort(0x3A) & 0xFFFF;
        int shnum = elf.getShort(0x3C) & 0xFFFF;
        int shstrndx = elf.getShort(0x3E) & 0xFFFF;
        int strings = (int) elf.getLong((int) (shoff + (long) shstrndx * shentsize) + 0x18);
        byte[] name = sectionName.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < shnum; i++) {
            int header = (int) (shoff + (long) i * shentsize);
            int nameOffset = strings + elf.getInt(header);
            if (!matches(bytes, nameOffset, name)) {
                continue;
            }
            if (corrupt) {
                int section = (int) elf.getLong(header + 0x18);
                int firstBody = (int) elf.getLong(section + OutlinedData.HEADER_SIZE + OutlinedData.ENTRY_OFFSET);
                bytes[section + firstBody] ^= 0x5A;
            } else {
                bytes[nameOffset + name.length - 1] ^= 0x20;
            }
            Files.write(image, bytes);
            return;
        }
        Assert.fail("Section " + sectionName + " not found in " + image);
    }

    private static boolean matches(byte[] bytes, int offset, byte[] name) {
        if (offset < 0 || offset + name.length + 1 > bytes.length || bytes[offset + name.length] != 0) {
            return false;
        }
        for (int i = 0; i < name.length; i++) {
            if (bytes[offset + i] != name[i]) {
                return false;
            }
        }
        return true;
    }
}
