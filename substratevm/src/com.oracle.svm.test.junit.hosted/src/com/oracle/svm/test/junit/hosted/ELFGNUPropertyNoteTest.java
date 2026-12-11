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
package com.oracle.svm.test.junit.hosted;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;

import org.junit.Test;

import com.oracle.svm.hosted.image.ELFGNUPropertyNote;
import com.oracle.svm.hosted.image.ELFGNUPropertyNote.Input;

/**
 * The x86 GNU property note that marks -H:CFI=HW images as shadow stack compatible, and the reader
 * that verifies linked images and finds unmarked linker inputs.
 */
public class ELFGNUPropertyNoteTest {

    private static final int SHSTK = ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_SHSTK;

    @Test
    public void noteLayout() {
        ByteBuffer both = ByteBuffer.wrap(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, SHSTK, 4)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(16 + 32, both.capacity());
        assertEquals(4, both.getInt(0)); // name size
        assertEquals(32, both.getInt(4)); // descriptor size: two properties of 16 bytes
        assertEquals(ELFGNUPropertyNote.NT_GNU_PROPERTY_TYPE_0, both.getInt(8));
        assertArrayEquals("GNU\0".getBytes(StandardCharsets.US_ASCII), slice(both, 12, 4));
        /* Sorted by type: FEATURE_1_AND (0xc0000002) before ISA_1_NEEDED (0xc0008002). */
        assertEquals(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_AND, both.getInt(16));
        assertEquals(4, both.getInt(20));
        assertEquals(SHSTK, both.getInt(24));
        assertEquals(0, both.getInt(28));
        assertEquals(ELFGNUPropertyNote.GNU_PROPERTY_X86_ISA_1_NEEDED, both.getInt(32));
        assertEquals(4, both.getInt(36));
        assertEquals(4, both.getInt(40));

        ByteBuffer shstkOnly = ByteBuffer.wrap(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, SHSTK, 0)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(32, shstkOnly.capacity());
        assertEquals(16, shstkOnly.getInt(4));
        assertEquals(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_AND, shstkOnly.getInt(16));

        ByteBuffer isaOnly = ByteBuffer.wrap(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, 0, 2)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(32, isaOnly.capacity());
        assertEquals(ELFGNUPropertyNote.GNU_PROPERTY_X86_ISA_1_NEEDED, isaOnly.getInt(16));
    }

    @Test
    public void readObjects() {
        assertEquals(OptionalInt.of(SHSTK), ELFGNUPropertyNote.readX86Feature1And(object(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, SHSTK, 4), 8)));
        assertEquals(OptionalInt.of(SHSTK), ELFGNUPropertyNote.readX86Feature1And(object(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, SHSTK, 0), 4)));
        /* A property note without FEATURE_1_AND has no feature bits. */
        assertEquals(OptionalInt.of(0), ELFGNUPropertyNote.readX86Feature1And(object(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, 0, 4), 8)));
        /* No note at all. */
        assertEquals(OptionalInt.empty(), ELFGNUPropertyNote.readX86Feature1And(object(null, 8)));
        assertFalse(new Input("x", OptionalInt.empty()).has(SHSTK));
        assertFalse(new Input("x", OptionalInt.of(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_IBT)).has(SHSTK));
        assertTrue(new Input("x", OptionalInt.of(3)).has(SHSTK));
        assertThrows(IllegalArgumentException.class, () -> ELFGNUPropertyNote.readX86Feature1And(new byte[64]));
    }

    @Test
    public void readArchive() throws IOException {
        byte[] marked = object(ELFGNUPropertyNote.create(ByteOrder.LITTLE_ENDIAN, SHSTK, 0), 8);
        byte[] unmarked = object(null, 8);
        String longName = "a_member_name_longer_than_fifteen_chars.o";
        ByteArrayOutputStream ar = new ByteArrayOutputStream();
        ar.writeBytes("!<arch>\n".getBytes(StandardCharsets.US_ASCII));
        member(ar, "/", new byte[]{0, 0, 0, 0}); // empty symbol table
        member(ar, "//", (longName + "/\n").getBytes(StandardCharsets.US_ASCII));
        member(ar, "short.o/", marked);
        member(ar, "/0", unmarked);
        member(ar, "notes.txt/", "not an object\n".getBytes(StandardCharsets.US_ASCII));
        Path dir = Files.createTempDirectory("gnu-property-test");
        try {
            Path archive = dir.resolve("libtest.a");
            Files.write(archive, ar.toByteArray());
            List<Input> inputs = ELFGNUPropertyNote.readArchiveOrObject(archive);
            assertEquals(2, inputs.size());
            assertEquals(archive + "(short.o)", inputs.get(0).name());
            assertTrue(inputs.get(0).has(SHSTK));
            assertEquals(archive + "(" + longName + ")", inputs.get(1).name());
            assertFalse(inputs.get(1).has(SHSTK));

            Path object = dir.resolve("single.o");
            Files.write(object, unmarked);
            assertEquals(List.of(new Input(object.toString(), OptionalInt.empty())), ELFGNUPropertyNote.readArchiveOrObject(object));

            Path script = dir.resolve("libc.so");
            Files.writeString(script, "GROUP ( /lib/libc.so.6 )\n");
            assertTrue(ELFGNUPropertyNote.readArchiveOrObject(script).isEmpty());
        } finally {
            try (var files = Files.list(dir)) {
                for (Path p : files.toList()) {
                    Files.delete(p);
                }
            }
            Files.delete(dir);
        }
    }

    private static byte[] slice(ByteBuffer buffer, int offset, int length) {
        byte[] result = new byte[length];
        buffer.get(offset, result);
        return result;
    }

    /** A minimal ELF64 x86-64 relocatable object with an optional SHT_NOTE section. */
    private static byte[] object(byte[] note, int noteAlignment) {
        int noteOffset = 64;
        int noteSize = note == null ? 0 : note.length;
        int shoff = noteOffset + ((noteSize + 7) & ~7);
        int shnum = note == null ? 1 : 2;
        ByteBuffer elf = ByteBuffer.allocate(shoff + 64 * shnum).order(ByteOrder.LITTLE_ENDIAN);
        elf.put(new byte[]{0x7f, 'E', 'L', 'F', 2, 1, 1});
        elf.putShort(16, (short) 1); // ET_REL
        elf.putShort(18, (short) 62); // EM_X86_64
        elf.putInt(20, 1);
        elf.putLong(40, shoff);
        elf.putShort(52, (short) 64);
        elf.putShort(58, (short) 64);
        elf.putShort(60, (short) shnum);
        if (note != null) {
            elf.put(noteOffset, note);
            int sh = shoff + 64;
            elf.putInt(sh + 4, 7); // SHT_NOTE
            elf.putLong(sh + 8, 2); // SHF_ALLOC
            elf.putLong(sh + 24, noteOffset);
            elf.putLong(sh + 32, noteSize);
            elf.putLong(sh + 48, noteAlignment);
        }
        return elf.array();
    }

    private static void member(ByteArrayOutputStream ar, String name, byte[] data) {
        String header = String.format("%-16s%-12s%-6s%-6s%-8s%-10d`\n", name, "0", "0", "0", "644", data.length);
        assertEquals(60, header.length());
        ar.writeBytes(header.getBytes(StandardCharsets.US_ASCII));
        ar.writeBytes(data);
        if ((data.length & 1) != 0) {
            ar.write('\n');
        }
    }
}
