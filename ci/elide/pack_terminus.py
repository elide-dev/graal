"""Add the isolated VMAccess distribution to a source-built Native Image JDK."""

from pathlib import Path
import runpy
import shutil
import sys
import tarfile
from zipfile import ZipFile, ZipInfo


def pack_snippets(output, distribution, version, jars):
    # Only the explicit class list and metadata in SVM_GUEST_SNIPPETS may cross
    # the VM boundary. In particular, do not copy builder service descriptors.
    entries = {}
    for name, packages in distribution["guestClasses"].items():
        with ZipFile(jars[name]) as jar:
            for package, classes in packages.items():
                for clazz in classes:
                    path = "com/oracle/svm/" + package.replace(".", "/") + "/" + clazz.replace(".", "$") + ".class"
                    if path in entries:
                        raise ValueError(f"Duplicate guest class {path}")
                    entries[path] = jar.read(path)
    for path in entries:
        if "$" in path and path.rsplit("$", 1)[0] + ".class" not in entries:
            raise ValueError(f"Missing enclosing class for {path}")
    for path, source in distribution["layout"].items():
        if source.startswith("string:"):
            data = source.removeprefix("string:").encode()
        elif source == "dependency:sdk:VERSION/version":
            data = version.read_bytes()
        elif source.startswith("extracted-dependency:"):
            name, member = source.removeprefix("extracted-dependency:").split("/", 1)
            with ZipFile(jars[name]) as jar:
                data = jar.read(member)
        else:
            raise ValueError(f"Unknown guest metadata source {source}")
        if path in entries or path.endswith(".class"):
            raise ValueError(f"Invalid guest metadata path {path}")
        entries[path] = data
    output.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(output, "w") as guest:
        for path, data in sorted(entries.items()):
            guest.writestr(ZipInfo(path), data)


def main(home, base, driver, espresso, suite, version, *jars):
    shutil.copytree(base, home, dirs_exist_ok=True)
    svm = home / "lib/svm"
    # The input tree can be read-only when materialized from the remote cache.
    for directory in (home / "bin", svm, svm / "builder"):
        directory.chmod(0o755)
    with tarfile.open(espresso) as archive:
        archive.extractall(svm, filter="data")
    for name in ("lib/libnespresso.so", "lib/libjvm.so", "espresso-vmaccess.jar"):
        if not (svm / "builder/espresso" / name).is_file():
            raise FileNotFoundError(name)
    distribution = runpy.run_path(str(suite))["suite"]["distributions"]["SVM_GUEST_SNIPPETS"]
    pack_snippets(svm / "builder/guest/svm-snippets.jar", distribution, version, {jar.stem: jar for jar in jars})
    launcher = home / "bin/native-image"
    launcher.write_text("#!/usr/bin/python3\n" + driver.read_text())
    launcher.chmod(0o755)


if __name__ == "__main__":
    main(*map(Path, sys.argv[1:]))
