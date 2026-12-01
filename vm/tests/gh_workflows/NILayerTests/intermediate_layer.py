"""Build a base and an intermediate bundle and execute the application that imports them."""

import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile


def round_trip(directory):
    sources = [
        ("base", 'public static String value() { return "base"; }'),
        ("middle", 'public static String value() { return base.Layer.value() + "+middle"; }'),
        ("app", "public static void main(String[] args) { System.out.println(middle.Layer.value()); }"),
    ]
    native_image = shutil.which("native-image")
    jars = []
    for package, body in sources:
        source = directory / package / "Layer.java"
        source.parent.mkdir()
        source.write_text(f"package {package}; public class Layer {{ {body} }}", encoding="utf-8")
        classes = directory / (package + "-classes")
        classes.mkdir()
        subprocess.run(["javac", "-cp", os.pathsep.join(jars) or ".", "-d", classes, source], cwd=directory, check=True)
        jar = package + ".jar"
        subprocess.run(["jar", "cf", jar, "-C", classes, "."], cwd=directory, check=True)
        jars.append(jar)
        args = [native_image, "-Ob", "-cp", os.pathsep.join(jars), "-H:+UnlockExperimentalVMOptions"]
        if package != "base":
            args.append("-H:LayerUse=lib" + ("base" if package == "middle" else "middle") + ".nil")
        if package != "app":
            args.extend(["-H:LayerCreate=lib" + package + ".nil,package=" + package, "-H:Name=lib" + package])
        else:
            args.extend(["-o", "layerapp", "app.Layer"])
        subprocess.run(args, cwd=directory, check=True)
        if package == "middle":
            with ZipFile(directory / "libmiddle.nil") as bundle:
                if os.name == "nt":
                    for library in ("libbase.dll", "libbase.lib", "libmiddle.dll", "libmiddle.lib"):
                        bundle.getinfo(library)
            # The application build must be able to link from the intermediate bundle alone.
            (directory / "libbase.nil").unlink()
            for library in directory.glob("*.lib"):
                library.unlink()
    executable = directory / ("layerapp.exe" if os.name == "nt" else "layerapp")
    env = dict(os.environ, LD_LIBRARY_PATH=str(directory), DYLD_LIBRARY_PATH=str(directory))
    result = subprocess.check_output([executable], cwd=directory, env=env, text=True)
    if result.strip() != "base+middle":
        raise RuntimeError(f"Unexpected layered application output: {result!r}")


if __name__ == "__main__":
    with TemporaryDirectory() as temporary:
        round_trip(Path(temporary))
