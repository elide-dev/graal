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
package com.oracle.svm.core.graal.llvm.util;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import jdk.graal.compiler.debug.GraalError;

/**
 * A minimal reader for the relocatable objects that llc produces (64-bit little-endian ELF and
 * Mach-O): sections, symbols and relocations. It replaces reading the objects through LLVM's
 * in-process object file API, so that the backend needs LLVM in-process only to author bitcode.
 */
public final class RelocatableObjectFile {

    /** A section; {@code address} is the section's address in the object (0 for ELF objects). */
    public record Section(int index, String name, long address, long size, ByteBuffer contents) {
    }

    /** A symbol; {@code address} is in the same address space as {@link Section#address()}. */
    public record Symbol(String name, long address, int sectionIndex) {
    }

    /** A relocation at {@code offset} within its section, against {@code symbol} (may be null). */
    public record Relocation(long offset, Symbol symbol) {
    }

    private final List<Section> sections = new ArrayList<>();
    private final List<Symbol> symbols = new ArrayList<>();
    private final List<List<Relocation>> relocations = new ArrayList<>();

    private RelocatableObjectFile() {
    }

    public static RelocatableObjectFile read(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        RelocatableObjectFile file = new RelocatableObjectFile();
        if (bytes.length >= 4 && buffer.getInt(0) == 0x464c457f) {
            file.readELF(buffer);
        } else if (bytes.length >= 4 && buffer.getInt(0) == 0xfeedfacf) {
            file.readMachO(buffer);
        } else {
            throw new GraalError("Unsupported object file format (expected 64-bit little-endian ELF or Mach-O)");
        }
        return file;
    }

    /** The first section whose name starts with {@code prefix}, or null. */
    public Section findSection(String prefix) {
        for (Section section : sections) {
            if (section.name().startsWith(prefix)) {
                return section;
            }
        }
        return null;
    }

    /** The named symbols defined in {@code section}. */
    public List<Symbol> symbolsIn(Section section) {
        List<Symbol> result = new ArrayList<>();
        for (Symbol symbol : symbols) {
            if (symbol.sectionIndex() == section.index()) {
                result.add(symbol);
            }
        }
        return result;
    }

    /** The relocations that apply to {@code section}, ordered by offset. */
    public List<Relocation> relocationsFor(Section section) {
        return relocations.get(section.index());
    }

    private static ByteBuffer slice(ByteBuffer buffer, long offset, long size) {
        return buffer.slice(Math.toIntExact(offset), Math.toIntExact(size)).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static String cString(ByteBuffer buffer, int offset) {
        int end = offset;
        while (end < buffer.limit() && buffer.get(end) != 0) {
            end++;
        }
        byte[] bytes = new byte[end - offset];
        buffer.get(offset, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String fixedString(ByteBuffer buffer, int offset, int length) {
        int end = offset;
        while (end < offset + length && buffer.get(end) != 0) {
            end++;
        }
        byte[] bytes = new byte[end - offset];
        buffer.get(offset, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    // ELF

    private static final int SHT_SYMTAB = 2;
    private static final int SHT_RELA = 4;
    private static final int SHT_REL = 9;
    private static final int SHT_SYMTAB_SHNDX = 18;
    private static final int SHN_XINDEX = 0xffff;
    private static final int SHN_LORESERVE = 0xff00;
    private static final int STT_SECTION = 3;
    private static final int STT_FILE = 4;

    private void readELF(ByteBuffer buffer) {
        if (buffer.get(4) != 2 || buffer.get(5) != 1) {
            throw new GraalError("Unsupported ELF object (expected ELFCLASS64, little-endian)");
        }
        long shoff = buffer.getLong(0x28);
        int shentsize = Short.toUnsignedInt(buffer.getShort(0x3a));
        int shnum = Short.toUnsignedInt(buffer.getShort(0x3c));
        int shstrndx = Short.toUnsignedInt(buffer.getShort(0x3e));
        if (shnum == 0) {
            shnum = Math.toIntExact(buffer.getLong(Math.toIntExact(shoff) + 0x20));
        }
        if (shstrndx == SHN_XINDEX) {
            shstrndx = buffer.getInt(Math.toIntExact(shoff) + 0x28);
        }

        int[] type = new int[shnum];
        long[] addr = new long[shnum];
        long[] offset = new long[shnum];
        long[] size = new long[shnum];
        int[] link = new int[shnum];
        int[] info = new int[shnum];
        int[] nameOffset = new int[shnum];
        for (int i = 0; i < shnum; i++) {
            int h = Math.toIntExact(shoff + (long) i * shentsize);
            nameOffset[i] = buffer.getInt(h);
            type[i] = buffer.getInt(h + 0x04);
            addr[i] = buffer.getLong(h + 0x10);
            offset[i] = buffer.getLong(h + 0x18);
            size[i] = buffer.getLong(h + 0x20);
            link[i] = buffer.getInt(h + 0x28);
            info[i] = buffer.getInt(h + 0x2c);
        }
        ByteBuffer shstrtab = slice(buffer, offset[shstrndx], size[shstrndx]);
        for (int i = 0; i < shnum; i++) {
            /* SHT_NOBITS sections have no contents in the file. */
            ByteBuffer contents = type[i] == 8 ? ByteBuffer.allocate(0) : slice(buffer, offset[i], size[i]);
            sections.add(new Section(i, cString(shstrtab, nameOffset[i]), addr[i], size[i], contents));
            relocations.add(new ArrayList<>());
        }

        int symtab = -1;
        int symtabShndx = -1;
        for (int i = 0; i < shnum; i++) {
            if (type[i] == SHT_SYMTAB) {
                symtab = i;
            } else if (type[i] == SHT_SYMTAB_SHNDX) {
                symtabShndx = i;
            }
        }
        List<Symbol> symbolsByIndex = new ArrayList<>();
        if (symtab >= 0) {
            ByteBuffer table = slice(buffer, offset[symtab], size[symtab]);
            ByteBuffer strtab = slice(buffer, offset[link[symtab]], size[link[symtab]]);
            ByteBuffer shndxTable = symtabShndx >= 0 ? slice(buffer, offset[symtabShndx], size[symtabShndx]) : null;
            int count = Math.toIntExact(size[symtab] / 24);
            for (int s = 0; s < count; s++) {
                int e = s * 24;
                String name = cString(strtab, table.getInt(e));
                int stType = table.get(e + 4) & 0xf;
                int shndx = Short.toUnsignedInt(table.getShort(e + 6));
                if (shndx == SHN_XINDEX && shndxTable != null) {
                    shndx = shndxTable.getInt(s * 4);
                } else if (shndx >= SHN_LORESERVE) {
                    shndx = -1;
                }
                Symbol symbol = new Symbol(name, table.getLong(e + 8), shndx);
                symbolsByIndex.add(symbol);
                if (s != 0 && stType != STT_SECTION && stType != STT_FILE && !name.isEmpty()) {
                    symbols.add(symbol);
                }
            }
        }

        for (int i = 0; i < shnum; i++) {
            if (type[i] != SHT_RELA && type[i] != SHT_REL) {
                continue;
            }
            int entrySize = type[i] == SHT_RELA ? 24 : 16;
            ByteBuffer table = slice(buffer, offset[i], size[i]);
            List<Relocation> target = relocations.get(info[i]);
            for (int e = 0; e + entrySize <= size[i]; e += entrySize) {
                int symbolIndex = (int) (table.getLong(e + 8) >>> 32);
                Symbol symbol = symbolIndex > 0 && symbolIndex < symbolsByIndex.size() ? symbolsByIndex.get(symbolIndex) : null;
                target.add(new Relocation(table.getLong(e), symbol));
            }
            target.sort(Comparator.comparingLong(Relocation::offset));
        }
    }

    // Mach-O

    private static final int LC_SEGMENT_64 = 0x19;
    private static final int LC_SYMTAB = 0x2;
    private static final int N_STAB = 0xe0;
    private static final int N_TYPE = 0x0e;
    private static final int N_SECT = 0x0e;

    private void readMachO(ByteBuffer buffer) {
        int ncmds = buffer.getInt(16);
        int cmd = 32;
        List<int[]> relocationTables = new ArrayList<>();
        int symoff = -1;
        int nsyms = 0;
        int stroff = 0;
        int strsize = 0;
        for (int c = 0; c < ncmds; c++) {
            int kind = buffer.getInt(cmd);
            int cmdsize = buffer.getInt(cmd + 4);
            if (kind == LC_SEGMENT_64) {
                int nsects = buffer.getInt(cmd + 64);
                for (int s = 0; s < nsects; s++) {
                    int h = cmd + 72 + s * 80;
                    String name = fixedString(buffer, h, 16);
                    long address = buffer.getLong(h + 32);
                    long size = buffer.getLong(h + 40);
                    int fileOffset = buffer.getInt(h + 48);
                    int sectionType = buffer.getInt(h + 64) & 0xff;
                    boolean zeroFill = sectionType == 0x1 || sectionType == 0xc || sectionType == 0x12;
                    int index = sections.size() + 1; /* Mach-O section ordinals start at 1. */
                    ByteBuffer contents = zeroFill ? ByteBuffer.allocate(0) : slice(buffer, fileOffset, size);
                    sections.add(new Section(index, name, address, size, contents));
                    relocationTables.add(new int[]{buffer.getInt(h + 56), buffer.getInt(h + 60)});
                }
            } else if (kind == LC_SYMTAB) {
                symoff = buffer.getInt(cmd + 8);
                nsyms = buffer.getInt(cmd + 12);
                stroff = buffer.getInt(cmd + 16);
                strsize = buffer.getInt(cmd + 20);
            }
            cmd += cmdsize;
        }
        /* relocations is indexed by Section.index(), and Mach-O ordinals start at 1. */
        relocations.add(new ArrayList<>());

        List<Symbol> symbolsByIndex = new ArrayList<>();
        if (symoff >= 0) {
            ByteBuffer strtab = slice(buffer, stroff, strsize);
            for (int s = 0; s < nsyms; s++) {
                int e = symoff + s * 16;
                int type = buffer.get(e + 4) & 0xff;
                int sect = buffer.get(e + 5) & 0xff;
                String name = cString(strtab, buffer.getInt(e));
                boolean inSection = (type & N_STAB) == 0 && (type & N_TYPE) == N_SECT;
                Symbol symbol = new Symbol(name, buffer.getLong(e + 8), inSection ? sect : -1);
                symbolsByIndex.add(symbol);
                if (inSection && !name.isEmpty()) {
                    symbols.add(symbol);
                }
            }
        }
        for (int[] table : relocationTables) {
            List<Relocation> list = new ArrayList<>();
            for (int r = 0; r < table[1]; r++) {
                int e = table[0] + r * 8;
                int address = buffer.getInt(e);
                int packed = buffer.getInt(e + 4);
                boolean external = ((packed >>> 27) & 1) != 0;
                int symbolIndex = packed & 0xffffff;
                if (address < 0) {
                    continue; /* scattered relocation, not used by llc's 64-bit output */
                }
                Symbol symbol = external && symbolIndex < symbolsByIndex.size() ? symbolsByIndex.get(symbolIndex) : null;
                list.add(new Relocation(address, symbol));
            }
            list.sort(Comparator.comparingLong(Relocation::offset));
            relocations.add(list);
        }
    }
}
