"""Prepare a JDK for running a native executable without the HotSpot VM."""

from pathlib import Path
import shutil


def copy_without_hotspot(home, destination):
    # Preserve Espresso's lib/svm/builder/espresso/lib/libjvm.so and the guest JDK modules.
    excluded = {home / "bin/java", home / "bin/javac", home / "lib/server"}

    def ignore(directory, names):
        return [name for name in names if Path(directory) / name in excluded]

    shutil.copytree(home, destination, symlinks=True, ignore=ignore)
    for path in excluded:
        if (destination / path.relative_to(home)).exists():
            raise RuntimeError(f"Unexpected entry in the stripped JDK: {path.relative_to(home)}")
