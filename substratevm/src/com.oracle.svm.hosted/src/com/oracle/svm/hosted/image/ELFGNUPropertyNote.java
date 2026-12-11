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
package com.oracle.svm.hosted.image;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/**
 * Writes and reads the x86 GNU property note ({@code .note.gnu.property}, {@code NT_GNU_PROPERTY_TYPE_0})
 * of ELF64 little-endian files, independently of the toolchain.
 *
 * The linker combines the {@link #GNU_PROPERTY_X86_FEATURE_1_AND} properties of all relocatable
 * inputs with a bitwise AND, so a feature such as {@link #GNU_PROPERTY_X86_FEATURE_1_SHSTK} is only
 * present in the output if every input object has it. {@link #readX86Feature1And} and
 * {@link #readArchiveOrObject} are used to verify the linked image and to find the inputs that
 * cleared a feature.
 */
public final class ELFGNUPropertyNote {

    public static final int NT_GNU_PROPERTY_TYPE_0 = 5;
    public static final int GNU_PROPERTY_X86_FEATURE_1_AND = 0xc0000002;
    public static final int GNU_PROPERTY_X86_ISA_1_NEEDED = 0xc0008002;
    public static final int GNU_PROPERTY_X86_FEATURE_1_IBT = 1;
    public static final int GNU_PROPERTY_X86_FEATURE_1_SHSTK = 1 << 1;

    private static final int SHT_NOTE = 7;
    private static final int PT_NOTE = 4;
    private static final int ET_REL = 1;
    private static final int EM_X86_64 = 62;

    private ELFGNUPropertyNote() {
    }

    /**
     * Creates the contents of a {@code .note.gnu.property} section with the given properties. A
     * value of 0 omits the property. Properties are sorted by type, as the gABI requires.
     */
    public static byte[] create(ByteOrder byteOrder, int x86Feature1And, int x86ISANeeded) {
        List<int[]> properties = new ArrayList<>();
        if (x86Feature1And != 0) {
            properties.add(new int[]{GNU_PROPERTY_X86_FEATURE_1_AND, x86Feature1And});
        }
        if (x86ISANeeded != 0) {
            properties.add(new int[]{GNU_PROPERTY_X86_ISA_1_NEEDED, x86ISANeeded});
        }
        assert !properties.isEmpty();
        /* Each property: type, data size, 4 bytes of data, padded to 8 bytes (ELF64). */
        int descSize = 16 * properties.size();
        byte[] name = "GNU\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buffer = ByteBuffer.allocate(12 + name.length + descSize).order(byteOrder);
        buffer.putInt(name.length);
        buffer.putInt(descSize);
        buffer.putInt(NT_GNU_PROPERTY_TYPE_0);
        buffer.put(name);
        for (int[] property : properties) {
            buffer.putInt(property[0]);
            buffer.putInt(Integer.BYTES);
            buffer.putInt(property[1]);
            buffer.putInt(0);
        }
        assert !buffer.hasRemaining();
        return buffer.array();
    }

    /** One relocatable object, or one member of an archive, and its feature bits. */
    public record Input(String name, OptionalInt x86Feature1And) {
        public boolean has(int feature) {
            return x86Feature1And.isPresent() && (x86Feature1And.getAsInt() & feature) == feature;
        }
    }

    /**
     * Returns the {@link #GNU_PROPERTY_X86_FEATURE_1_AND} bits of an ELF64 x86-64 file (object,
     * executable or shared library), or an empty value if it has no such property (which the linker
     * treats as all bits clear).
     *
     * @throws IllegalArgumentException if the bytes are not an ELF64 little-endian x86-64 file
     */
    public static OptionalInt readX86Feature1And(byte[] bytes) {
        ByteBuffer elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (!isELF(bytes) || bytes[4] != 2 /* ELFCLASS64 */ || bytes[5] != 1 /* ELFDATA2LSB */ || elf.getShort(18) != EM_X86_64) {
            throw new IllegalArgumentException("Not an ELF64 little-endian x86-64 file");
        }
        long phoff = elf.getLong(32);
        long shoff = elf.getLong(40);
        int phentsize = Short.toUnsignedInt(elf.getShort(54));
        int phnum = Short.toUnsignedInt(elf.getShort(56));
        int shentsize = Short.toUnsignedInt(elf.getShort(58));
        int shnum = Short.toUnsignedInt(elf.getShort(60));
        /* Prefer section headers: they exist in objects and in unstripped images. */
        for (int i = 0; i < shnum; i++) {
            int sh = Math.toIntExact(shoff + (long) i * shentsize);
            if (elf.getInt(sh + 4) == SHT_NOTE) {
                OptionalInt result = readNotes(elf, elf.getLong(sh + 24), elf.getLong(sh + 32), elf.getLong(sh + 48));
                if (result.isPresent()) {
                    return result;
                }
            }
        }
        if (shnum == 0) {
            for (int i = 0; i < phnum; i++) {
                int ph = Math.toIntExact(phoff + (long) i * phentsize);
                if (elf.getInt(ph) == PT_NOTE) {
                    OptionalInt result = readNotes(elf, elf.getLong(ph + 8), elf.getLong(ph + 32), elf.getLong(ph + 48));
                    if (result.isPresent()) {
                        return result;
                    }
                }
            }
        }
        return OptionalInt.empty();
    }

    private static OptionalInt readNotes(ByteBuffer elf, long offset, long size, long alignment) {
        int align = alignment == 8 ? 8 : 4;
        long pos = offset;
        long end = offset + size;
        while (pos + 12 <= end) {
            int p = Math.toIntExact(pos);
            int nameSize = elf.getInt(p);
            int descSize = elf.getInt(p + 4);
            int type = elf.getInt(p + 8);
            int nameStart = p + 12;
            int descStart = (int) alignUp(nameStart + (long) nameSize, align);
            if (type == NT_GNU_PROPERTY_TYPE_0 && nameSize == 4 && elf.getInt(nameStart) == 0x00554e47 /* "GNU\0" */) {
                return readProperties(elf, descStart, descSize);
            }
            pos = alignUp(descStart + (long) descSize, align);
        }
        return OptionalInt.empty();
    }

    private static OptionalInt readProperties(ByteBuffer elf, int start, int size) {
        int pos = start;
        while (pos + 8 <= start + size) {
            int type = elf.getInt(pos);
            int dataSize = elf.getInt(pos + 4);
            if (type == GNU_PROPERTY_X86_FEATURE_1_AND && dataSize == Integer.BYTES) {
                return OptionalInt.of(elf.getInt(pos + 8));
            }
            pos = (int) alignUp(pos + 8L + dataSize, 8);
        }
        /* A property note without FEATURE_1_AND: no feature bits. */
        return OptionalInt.of(0);
    }

    private static long alignUp(long value, int alignment) {
        return (value + alignment - 1) & -alignment;
    }

    private static boolean isELF(byte[] bytes) {
        return bytes.length >= 64 && bytes[0] == 0x7f && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F';
    }

    public static boolean isRelocatableObject(byte[] bytes) {
        return isELF(bytes) && ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(16) == ET_REL;
    }

    /**
     * Reads a relocatable object, or every relocatable member of a (regular or thin) {@code ar}
     * archive. Other files, for example shared libraries and linker scripts, yield no inputs: the
     * linker does not combine their properties.
     */
    public static List<Input> readArchiveOrObject(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        List<Input> result = new ArrayList<>();
        String magic = bytes.length >= 8 ? new String(bytes, 0, 8, StandardCharsets.US_ASCII) : "";
        if (magic.equals("!<arch>\n") || magic.equals("!<thin>\n")) {
            readArchive(file, bytes, magic.equals("!<thin>\n"), result);
        } else if (isRelocatableObject(bytes)) {
            result.add(new Input(file.toString(), readX86Feature1And(bytes)));
        }
        return result;
    }

    private static void readArchive(Path file, byte[] bytes, boolean thin, List<Input> result) throws IOException {
        String longNames = null;
        int pos = 8;
        while (pos + 60 <= bytes.length) {
            String rawName = new String(bytes, pos, 16, StandardCharsets.US_ASCII).trim();
            long size = Long.parseLong(new String(bytes, pos + 48, 10, StandardCharsets.US_ASCII).trim());
            int dataStart = pos + 60;
            String name;
            if (rawName.equals("/") || rawName.equals("/SYM64/")) {
                name = null; /* symbol table */
            } else if (rawName.equals("//")) {
                longNames = new String(bytes, dataStart, Math.toIntExact(size), StandardCharsets.US_ASCII);
                name = null;
            } else if (rawName.startsWith("/") && longNames != null) {
                int offset = Integer.parseInt(rawName.substring(1));
                int endOfName = longNames.indexOf('\n', offset);
                name = longNames.substring(offset, endOfName < 0 ? longNames.length() : endOfName);
                if (name.endsWith("/")) {
                    name = name.substring(0, name.length() - 1);
                }
            } else {
                name = rawName.endsWith("/") ? rawName.substring(0, rawName.length() - 1) : rawName;
            }
            boolean memberDataInArchive = !thin || name == null;
            if (name != null) {
                byte[] member;
                if (thin) {
                    Path memberPath = file.resolveSibling(name);
                    member = Files.readAllBytes(memberPath);
                } else {
                    member = new byte[Math.toIntExact(size)];
                    System.arraycopy(bytes, dataStart, member, 0, member.length);
                }
                if (isRelocatableObject(member)) {
                    result.add(new Input(file + "(" + name + ")", readX86Feature1And(member)));
                }
            }
            pos = dataStart + (memberDataInArchive ? Math.toIntExact(size) : 0);
            pos += pos & 1; /* members are 2-byte aligned */
        }
    }
}
