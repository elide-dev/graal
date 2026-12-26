#!/usr/bin/env python3
"""Tools for the CET shadow stack marking of the JDK static libraries (elide-dev/graal#337).

A Native Image built with -H:CFI=HW (linux-amd64) is marked for CET shadow stacks (SHSTK), and the
linker keeps that mark only if every linked relocatable object carries a GNU_PROPERTY_X86_FEATURE_1_AND
property with the SHSTK bit, in its .note.gnu.property section. The JDK static libraries of the
distribution (lib/static/linux-amd64/glibc) must therefore be marked. build-cet-static-libs.sh builds
them with -fcf-protection; this script checks and compares the result.

Usage:
  cet-static-libs.py check PATH...
      Fails unless every member object of every static library (.a) in PATH (a file, a directory, or a
      GraalVM/JDK home, whose lib/static/linux-amd64/glibc is checked) is SHSTK-marked.
  cet-static-libs.py compare [--ignore LIBRARY]... REFERENCE_DIR REBUILT_DIR
      Fails unless REBUILT_DIR has the same static libraries as REFERENCE_DIR (e.g. the labsjdk's
      lib/static/linux-amd64/glibc), except the ignored ones, with the same member objects, and each
      member the same defined and undefined global symbols (name, binding, type and visibility of
      defined ones).
  cet-static-libs.py mark ARCHIVE MEMBER...
      Adds the SHSTK property to the named member objects of ARCHIVE, in place, with objcopy. Only for assembly whose control flow has been audited as call/ret balanced (see
      build-cet-static-libs.sh): the mark tells the kernel that the code never returns other than
      to its caller.
  cet-static-libs.py add-thinlto CLANG SOURCE DEVKIT BUILD OUT JOBS
      Adds the LLVM bitcode for each C/C++ member to the corresponding rebuilt JDK archive.
  cet-static-libs.py self-test
      Checks the note encoder against the reader.
"""

import concurrent.futures
import os
from pathlib import Path
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile

NT_GNU_PROPERTY_TYPE_0 = 5
GNU_PROPERTY_X86_FEATURE_1_AND = 0xC0000002
GNU_PROPERTY_X86_FEATURE_1_IBT = 0x1
GNU_PROPERTY_X86_FEATURE_1_SHSTK = 0x2
SHT_SYMTAB = 2
SHT_NOTE = 7
SHT_LLVM_LTO = 0x6FFF4C0C
SHN_UNDEF = 0
STB_NAMES = {0: "LOCAL", 1: "GLOBAL", 2: "WEAK", 10: "UNIQUE"}
STT_NAMES = {0: "NOTYPE", 1: "OBJECT", 2: "FUNC", 3: "SECTION", 4: "FILE", 5: "COMMON", 6: "TLS", 10: "IFUNC"}
STV_NAMES = {0: "DEFAULT", 1: "INTERNAL", 2: "HIDDEN", 3: "PROTECTED"}
STATIC_LIB_DIR = os.path.join("lib", "static", "linux-amd64", "glibc")


def fail(message):
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


# --- ar archives -------------------------------------------------------------------------------

def ar_members(data, label):
    """(name, bytes) of each member object of a System V/GNU ar archive."""
    if not data.startswith(b"!<arch>\n"):
        fail(f"{label}: not an ar archive")
    pos, long_names, members = 8, b"", []
    while pos + 60 <= len(data):
        header = data[pos:pos + 60]
        name = header[0:16].decode("latin-1").rstrip()
        size = int(header[48:58].decode("latin-1").strip())
        body = data[pos + 60:pos + 60 + size]
        pos += 60 + size + (size & 1)
        if name in ("/", "/SYM64/"):
            continue  # symbol index
        if name == "//":
            long_names = body
            continue
        if name.startswith("/") and name[1:].isdigit():
            start = int(name[1:])
            name = long_names[start:long_names.index(b"/\n", start)].decode("latin-1")
        elif name.endswith("/"):
            name = name[:-1]
        members.append((name, body))
    return members


def archive_members(path):
    with open(path, "rb") as f:
        return ar_members(f.read(), path)


# --- ELF64 little-endian relocatable objects ---------------------------------------------------

def elf_sections(obj, label):
    if obj[:4] != b"\x7fELF" or obj[4] != 2 or obj[5] != 1:
        fail(f"{label}: not an ELF64 little-endian object")
    shoff, = struct.unpack_from("<Q", obj, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", obj, 0x3A)
    sections = []
    for i in range(shnum):
        name, stype, flags, addr, offset, size, link, info, align, entsize = struct.unpack_from(
            "<IIQQQQIIQQ", obj, shoff + i * shentsize)
        sections.append({"name_off": name, "type": stype, "flags": flags, "offset": offset, "size": size, "link": link,
                         "align": align, "entsize": entsize})
    strtab = sections[shstrndx]
    for s in sections:
        s["name"] = cstring(obj, strtab["offset"] + s["name_off"])
    return sections


def cstring(data, offset):
    end = data.index(b"\0", offset)
    return data[offset:end].decode("latin-1")


def align_up(value, alignment):
    return (value + alignment - 1) & ~(alignment - 1)


def gnu_properties(obj, label):
    """{pr_type: data} of the NT_GNU_PROPERTY_TYPE_0 notes of an object, or None if it has none."""
    found = None
    for s in elf_sections(obj, label):
        if s["type"] != SHT_NOTE:
            continue
        note = obj[s["offset"]:s["offset"] + s["size"]]
        # ELF64 property notes are 8-byte aligned (gABI and the x86-64 psABI).
        pos = 0
        while pos + 12 <= len(note):
            namesz, descsz, ntype = struct.unpack_from("<III", note, pos)
            name = note[pos + 12:pos + 12 + namesz]
            desc_start = pos + 12 + align_up(namesz, 4)
            desc = note[desc_start:desc_start + descsz]
            pos = desc_start + align_up(descsz, 8 if s["name"] == ".note.gnu.property" else 4)
            if ntype != NT_GNU_PROPERTY_TYPE_0 or name != b"GNU\0":
                continue
            found = {} if found is None else found
            p = 0
            while p + 8 <= len(desc):
                pr_type, pr_datasz = struct.unpack_from("<II", desc, p)
                found[pr_type] = desc[p + 8:p + 8 + pr_datasz]
                p += 8 + align_up(pr_datasz, 8)
    return found


def x86_feature_1_and(obj, label):
    props = gnu_properties(obj, label) or {}
    data = props.get(GNU_PROPERTY_X86_FEATURE_1_AND)
    return struct.unpack_from("<I", data)[0] if data and len(data) >= 4 else 0


def is_shstk_marked(obj, label):
    return bool(x86_feature_1_and(obj, label) & GNU_PROPERTY_X86_FEATURE_1_SHSTK)


def global_symbols(obj, label):
    """Sorted global and weak symbols: (name, 'D' or 'U', binding, type, visibility)."""
    symbols = set()
    sections = elf_sections(obj, label)
    for s in sections:
        if s["type"] != SHT_SYMTAB:
            continue
        strtab = sections[s["link"]]
        for i in range(1, s["size"] // 24):
            st_name, st_info, st_other, st_shndx, _, _ = struct.unpack_from("<IBBHQQ", obj, s["offset"] + i * 24)
            bind, stype = st_info >> 4, st_info & 0xF
            if bind == 0:
                continue
            name = cstring(obj, strtab["offset"] + st_name)
            if st_shndx == SHN_UNDEF:
                symbols.add((name, "U", STB_NAMES.get(bind, str(bind)), "", ""))
            else:
                symbols.add((name, "D", STB_NAMES.get(bind, str(bind)), STT_NAMES.get(stype, str(stype)),
                             STV_NAMES[st_other & 3]))
    return sorted(symbols)


def encode_feature_note(features):
    """A .note.gnu.property section holding GNU_PROPERTY_X86_FEATURE_1_AND = features, as GCC's
    <cet.h> emits it for ELF64: namesz 4, descsz 16, NT_GNU_PROPERTY_TYPE_0, "GNU", then one
    property (type, datasz 4, value, 4 bytes of padding to the 8-byte property alignment)."""
    desc = struct.pack("<IIII", GNU_PROPERTY_X86_FEATURE_1_AND, 4, features, 0)
    return struct.pack("<III", 4, len(desc), NT_GNU_PROPERTY_TYPE_0) + b"GNU\0" + desc


def encode_properties(props):
    """A .note.gnu.property section with the given {pr_type: data}, sorted by type as the psABI requires."""
    desc = b""
    for pr_type in sorted(props):
        data = props[pr_type]
        desc += struct.pack("<II", pr_type, len(data)) + data + b"\0" * (align_up(len(data), 8) - len(data))
    return struct.pack("<III", 4, len(desc), NT_GNU_PROPERTY_TYPE_0) + b"GNU\0" + desc


# --- commands ----------------------------------------------------------------------------------

def static_libraries(path):
    if os.path.isfile(path):
        return [path]
    if os.path.isdir(os.path.join(path, STATIC_LIB_DIR)):
        path = os.path.join(path, STATIC_LIB_DIR)
    libs = sorted(os.path.join(path, f) for f in os.listdir(path) if f.endswith(".a"))
    if not libs:
        fail(f"{path}: no static libraries")
    return libs


def check(paths):
    unmarked, objects, libs = [], 0, 0
    for path in paths:
        for lib in static_libraries(path):
            libs += 1
            bad = []
            for name, obj in archive_members(lib):
                objects += 1
                if not is_shstk_marked(obj, f"{lib}({name})"):
                    bad.append(name)
            if bad:
                unmarked.append((lib, bad))
                print(f"::error file={lib}::{len(bad)} member(s) not marked for CET shadow stacks: {', '.join(bad)}")
    print(f"checked {objects} objects in {libs} static libraries: "
          f"{sum(len(b) for _, b in unmarked)} not SHSTK-marked")
    return 1 if unmarked else 0


def compare(reference_dir, rebuilt_dir, ignored=()):
    ref = {os.path.basename(p): p for p in static_libraries(reference_dir) if os.path.basename(p) not in ignored}
    new = {os.path.basename(p): p for p in static_libraries(rebuilt_dir) if os.path.basename(p) not in ignored}
    differences = 0
    for lib in sorted(set(ref) | set(new)):
        if lib not in new or lib not in ref:
            print(f"::error::{lib}: only in {'the reference' if lib in ref else 'the rebuilt libraries'}")
            differences += 1
            continue
        ref_members, new_members = dict(archive_members(ref[lib])), dict(archive_members(new[lib]))
        if len(ref_members) != len(archive_members(ref[lib])) or len(new_members) != len(archive_members(new[lib])):
            print(f"::warning::{lib}: duplicate member names; comparing the last of each")
        for name in sorted(set(ref_members) - set(new_members)):
            print(f"::error::{lib}: member {name} only in the reference")
            differences += 1
        for name in sorted(set(new_members) - set(ref_members)):
            print(f"::error::{lib}: member {name} only in the rebuilt library")
            differences += 1
        for name in sorted(set(ref_members) & set(new_members)):
            a = set(global_symbols(ref_members[name], f"{lib}({name})"))
            b = set(global_symbols(new_members[name], f"{lib}({name})"))
            for sym in sorted(a - b):
                print(f"::error::{lib}({name}): reference only: {' '.join(x for x in sym if x)}")
                differences += 1
            for sym in sorted(b - a):
                print(f"::error::{lib}({name}): rebuilt only: {' '.join(x for x in sym if x)}")
                differences += 1
    print(f"compared {len(ref)} reference and {len(new)} rebuilt static libraries: {differences} difference(s)")
    return 1 if differences else 0


def mark(archive, selected):
    objcopy = os.environ.get("OBJCOPY", "objcopy")
    ar = os.environ.get("AR", "ar")
    work = tempfile.mkdtemp(prefix="cet-mark-")
    try:
        members = archive_members(archive)
        names = [n for n, _ in members]
        if len(set(names)) != len(names):
            fail(f"{archive}: duplicate member names, cannot rewrite it member by member")
        missing = set(selected) - set(names)
        if missing:
            fail(f"{archive}: no member(s) {', '.join(sorted(missing))}")
        marked = 0
        for name, obj in members:
            path = os.path.join(work, name)
            with open(path, "wb") as f:
                f.write(obj)
            label = f"{archive}({name})"
            if name not in selected or is_shstk_marked(obj, label):
                continue
            props = gnu_properties(obj, label)
            note = os.path.join(work, name + ".note")
            if props is None:
                with open(note, "wb") as f:
                    f.write(encode_feature_note(GNU_PROPERTY_X86_FEATURE_1_SHSTK))
                subprocess.run([objcopy, "--add-section", f".note.gnu.property={note}",
                                "--set-section-flags", ".note.gnu.property=alloc,readonly,data",
                                "--set-section-alignment", ".note.gnu.property=8", path], check=True)
            else:
                old = props.get(GNU_PROPERTY_X86_FEATURE_1_AND)
                features = (struct.unpack_from("<I", old)[0] if old else 0) | GNU_PROPERTY_X86_FEATURE_1_SHSTK
                props[GNU_PROPERTY_X86_FEATURE_1_AND] = struct.pack("<I", features)
                with open(note, "wb") as f:
                    f.write(encode_properties(props))
                subprocess.run([objcopy, "--update-section", f".note.gnu.property={note}", path], check=True)
            with open(path, "rb") as f:
                if not is_shstk_marked(f.read(), label):
                    fail(f"{label}: still not marked after objcopy")
            marked += 1
        rebuilt = os.path.join(work, "rebuilt.a")
        # D: deterministic (zero timestamps, uids), as the JDK build's archives.
        subprocess.run([ar, "rcsD", rebuilt] + names, cwd=work, check=True)
        shutil.copyfile(rebuilt, archive)
        print(f"{archive}: marked {marked} of {len(members)} member objects: {', '.join(selected)}")
    finally:
        shutil.rmtree(work)
    return 0


def thinlto_command(clang, source, devkit, build, obj, bitcode):
    """Replay the JDK's per-object defines, headers and optimization flags for the static build."""
    cmd = shlex.split(obj.with_suffix(".o.cmdline").read_text())
    if (cmd[1:3] != ["-MMD", "-MF"] or cmd.count("-o") != 1
            or "-fcf-protection=return" not in cmd
            or f"--sysroot={devkit}/x86_64-linux-gnu/sysroot" not in cmd):
        fail(f"{obj}: unexpected static JDK compile command")
    pos = cmd.index("-o")
    if (len(cmd) != pos + 4 or cmd[pos - 1] != "-c" or cmd[pos + 1] != str(obj)
            or not cmd[-1].startswith("-frandom-seed=")):
        fail(f"{obj}: unexpected compile output")
    unit = Path(cmd[pos + 2]).relative_to(source)
    if unit.suffix not in (".c", ".cc", ".cpp"):
        fail(f"{obj}: not a C or C++ translation unit")

    # Drop the dependency output, GCC-only options and GCC's warning policy. In particular,
    # Elide clang defaults to libc++, but the JDK's C++ ABI and headers are those of the devkit.
    flags = [flag for flag in cmd[4:pos - 1] if flag not in ("-fno-lifetime-dse", "-fgcse-after-reload", "-Werror")]
    if unit.suffix != ".c":
        flags.append("-stdlib=libstdc++")
    flags.extend(["-march=x86-64", "-mtune=generic"])
    # libsimdsort checks GCC >= 9.1 to enable the two dispatch targets and selects their
    # features with #pragma GCC target. Clang supports the intrinsics but ignores the pragmas.
    if unit.name in ("avx2-linux-qsort.cpp", "avx512-linux-qsort.cpp"):
        flags.extend(["-D__SIMDSORT_SUPPORTED_LINUX", "-mavx2" if unit.name.startswith("avx2-") else "-mavx512dq"])
    return [clang, "--target=x86_64-linux-gnu", f"--gcc-toolchain={devkit}", *flags, cmd[-1],
            "-Wno-unknown-warning-option", "-flto=thin",
            "-gline-tables-only", "-fdebug-compilation-dir=.", f"-ffile-prefix-map={source}=.",
            f"-ffile-prefix-map={build}=build", f"-ffile-prefix-map={devkit}=devkit",
            "-c", unit, "-o", bitcode]


def add_thinlto(compiler, src, kit, build_dir, output, jobs):
    """Preserve the original native code, relocations, symbols and CET notes for non-LTO links."""
    source, devkit, build, out = (Path(p).absolute() for p in (src, kit, build_dir, output))
    clang = Path(shutil.which(compiler) or compiler).absolute()
    objcopy = clang.with_name("llvm-objcopy")
    nm = clang.with_name("llvm-nm")
    ar = devkit / "bin" / "ar"
    for tool in (clang, objcopy, nm, ar):
        if not os.access(tool, os.X_OK):
            fail(f"missing JDK ThinLTO tool: {tool}")
    libraries = sorted(out.glob("*.a"))
    if not libraries:
        fail(f"{out}: no static libraries")

    def compile_member(item):
        obj, dest = item
        bc = dest.with_suffix(".bc")
        subprocess.run(thinlto_command(clang, source, devkit, build, obj, bc), cwd=source, check=True)
        # Match the ELF section emitted by clang -ffat-lto-objects. SHF_EXCLUDE keeps the
        # bitcode out of normal links. lld --fat-lto-objects consumes it instead of the native code.
        subprocess.run([objcopy, "--add-section", f".llvm.lto={bc}", "--set-section-type",
                        f".llvm.lto={SHT_LLVM_LTO:#x}", "--set-section-flags", ".llvm.lto=readonly,exclude",
                        obj, dest], check=True)

    count = 0
    for lib in libraries:
        if lib.name == "libjsvml.a":  # Hand-written assembly, already audited and marked.
            continue
        [archive] = (build / "support" / "native").glob(f"*/*/static/{lib.name}")
        with tempfile.TemporaryDirectory(dir=build) as tmp:
            members = []
            required = set()
            for name, data in archive_members(lib):
                obj = archive.parent / name
                if obj.name != name or obj.suffix != ".o" or obj.read_bytes() != data:
                    fail(f"{lib}({name}): cannot match member to the JDK build")
                dest = Path(tmp) / name
                members.append((obj, dest))
                # Preserve every strong definition, including hidden cross-object references.
                # The set of weak C++ template instantiations can differ across compilers.
                required.update(f"{dest.with_suffix('.bc')}: {symbol}" for symbol, kind, binding, _, _ in global_symbols(data, name)
                                if kind == "D" and binding == "GLOBAL")
            if not members or len(set(members)) != len(members):
                fail(f"{lib}: empty archive or duplicate members")
            with concurrent.futures.ThreadPoolExecutor(max_workers=int(jobs)) as pool:
                list(pool.map(compile_member, members))
            symbols = subprocess.check_output([nm, "-A", "--extern-only", "--defined-only", "--format=just-symbols",
                                               *(dest.with_suffix(".bc") for _, dest in members)], text=True)
            missing = required.difference(symbols.splitlines())
            if missing:
                fail(f"{lib}: missing ThinLTO definitions: {sorted(missing)}")
            rebuilt = Path(tmp) / lib.name
            subprocess.run([ar, "rcsD", rebuilt, *(dest for _, dest in members)], check=True)
            shutil.copyfile(rebuilt, lib)
            count += len(members)
    print(f"added ThinLTO bitcode to {count} JDK objects")
    return 0


def self_test():
    note = encode_feature_note(GNU_PROPERTY_X86_FEATURE_1_SHSTK)
    assert len(note) == 32 and len(note) % 8 == 0, note
    both = encode_properties({0xC0010002: struct.pack("<I", 1), GNU_PROPERTY_X86_FEATURE_1_AND: struct.pack("<I", 2)})
    # The FEATURE_1_AND property comes first (lower type), each padded to 8 bytes.
    assert struct.unpack_from("<I", both, 16)[0] == GNU_PROPERTY_X86_FEATURE_1_AND, both
    assert len(both) == 16 + 2 * 16, both
    print("self-test passed")
    return 0


def main(argv):
    if len(argv) == 7 and argv[0] == "add-thinlto":
        return add_thinlto(*argv[1:])
    if len(argv) >= 2 and argv[0] == "check":
        return check(argv[1:])
    if argv and argv[0] == "compare":
        args, ignored = argv[1:], []
        while len(args) >= 2 and args[0] == "--ignore":
            ignored.append(args[1])
            args = args[2:]
        if len(args) == 2:
            return compare(args[0], args[1], ignored)
    if len(argv) >= 3 and argv[0] == "mark":
        return mark(argv[1], argv[2:])
    if argv == ["self-test"]:
        return self_test()
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
