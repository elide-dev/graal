#!/usr/bin/env python3
"""Package Rote binary declaration pages and Native Image extensions for one finished SDK."""
import argparse
from collections import defaultdict
import hashlib
import json
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def put(objects, value):
    # Rote's platform_seed.py publishes one canonical JSON symbol table per module.
    data = json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
    key = hashlib.sha256(data).hexdigest()
    (objects / key).write_bytes(data)
    return key


def declarations(home, work, objects, jar=None):
    command = [home / "bin/java", "-Dstdout.encoding=UTF-8", "-cp", work, "ImageDeclarations"]
    if jar:
        command += [jar, "25"]
    rows = work / "symbols.tsv"
    with rows.open("wb") as stream:
        subprocess.run(command, stdout=stream, check=True)
    groups = defaultdict(dict)
    with rows.open(encoding="utf-8") as stream:
        for row in stream:
            module, symbol = row.rstrip("\n").split("\t")
            groups[module][symbol] = []
    if not jar and "java.lang.String#length()" not in groups["java.base"]:
        raise ValueError("Incomplete Rote system image")
    return {name: put(objects, symbols) for name, symbols in groups.items()}


def package(home, producer, dest, parallelism, graphs, profile="all"):
    here = Path(__file__).resolve().parent
    if graphs:
        subprocess.run([sys.executable, here / "rote-javac.py", home], check=True)
    objects = dest / "objects"
    objects.mkdir(parents=True)
    inputs = {"lib/modules": digest(home / "lib/modules"), "release": digest(home / "release")}
    jars = {}
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        subprocess.run([home / "bin/javac", "-proc:none", "-d", work, producer], check=True)
        modules = declarations(home, work, objects)
        for jar in sorted((home / "lib").rglob("*.jar")):
            name = jar.relative_to(home).as_posix()
            inputs[name] = digest(jar)
            page = declarations(home, work, objects, jar).get("jar")
            if page:
                jars[name] = page
    if "lib/svm/builder/svm.jar" not in jars:
        raise ValueError("Missing Native Image SDK declarations")
    pin = put(objects, dict(inputs=inputs, producer=digest(producer), view="system-image"))
    print(f"Rote platform {pin} covers {len(modules)} modules and {len(jars)} JARs", flush=True)
    extensions = {}
    if graphs:
        # Only record methods whose declaring type was found in the packaged platform.
        owners = set()
        for page in set(modules.values()) | set(jars.values()):
            for symbol in json.loads((objects / page).read_bytes()):
                if "#" not in symbol:
                    owners.add("L" + symbol.replace(".", "/") + ";")
        projection = dest / "owners"
        projection.write_bytes(("\n".join(sorted(owners)) + "\n").encode())
        # The macOS runners receive these same JDK and SDK bytes, including the owners projection.
        state = dict(pin=pin, modules=modules, jars=jars, inputs=inputs, owners=digest(projection))
        (dest / "pending.json").write_text(json.dumps(state), encoding="utf-8")
        return
    finish_catalog(home, dest, pin, modules, jars, inputs, extensions, graphs, profile, parallelism)


def complete(home, parts):
    dest = home / "lib/svm/rote"
    checkpoint = dest / "pending.json"
    state = json.loads(checkpoint.read_bytes())
    for name, expected in state["inputs"].items():
        if digest(home / name) != expected:
            raise ValueError("Changed SDK input " + name)
    if digest(dest / "owners") != state["owners"]:
        raise ValueError("Changed SDK owners")
    profiles = runpy.run_path(str(Path(__file__).with_name("precompute-graphs.py")))
    names = list(profiles["sdk_archives"]("all"))
    if len(names) != 22 or set(names) != {item.name for item in parts.iterdir()}:
        raise ValueError("Incomplete archive set")
    for name in names:
        profiles["install"](parts / name, dest)
    extensions = {name: digest(dest / name) for name in ("owners", *names)}
    checkpoint.unlink()
    finish_catalog(home, dest, state["pin"], state["modules"], state["jars"], state["inputs"],
                   extensions, True, "all", 4)


def finish_catalog(home, dest, pin, modules, jars, inputs, extensions, graphs, profile, parallelism):
    here = Path(__file__).resolve().parent
    write_catalog(dest, pin, modules, jars, inputs, extensions)
    # The declaration pages also serve tools that do not run Native Image.
    reader = dest / "rote_facts.py"
    shutil.copyfile(here / reader.name, reader)
    symbols = runpy.run_path(str(reader))["sdk_symbols"]
    if "java.lang.String#length()" not in symbols(dest, "java.base") or not symbols(dest, "lib/svm/builder/svm.jar"):
        raise ValueError("Unusable Rote platform declarations")
    if graphs and dest == home / "lib/svm/rote":
        if profile in ("all", "matrix"):
            extra = ["--monitored"] if profile == "matrix" else []
            subprocess.run([sys.executable, here / "check-rote-truffle.py", home, "--parallelism", str(parallelism), *extra], check=True)
        subprocess.run([sys.executable, here / "check-rote-dependencies.py", home, "--parallelism", str(parallelism)], check=True)


def write_catalog(dest, pin, modules, jars, inputs, extensions):
    catalog = put(dest / "objects", dict(pin=pin, modules=modules, jars=jars, extensions=extensions))
    (dest / "platform").write_text(catalog + "\n", encoding="ascii")
    # A compact index lets the builder validate the installed profile without parsing all pages.
    with (dest / "platform.properties").open("w", encoding="ascii", newline="\n") as index:
        for name, value in {"platform": catalog, **inputs, **extensions}.items():
            if any(c in name for c in " =:\t\\\n") or not name.isascii():
                raise ValueError(f"Invalid platform path {name!r}")
            index.write(f"{name}={value}\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("producer", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--declarations-only", action="store_true")
    parser.add_argument("--profile", choices=("default", "matrix", "all"), default="all",
                        help="Use default for standalone checks or matrix to also exercise monitored Truffle builds")
    args = parser.parse_args()
    sdk = args.home.resolve(strict=True)
    package(sdk, args.producer.resolve(strict=True), args.output or sdk / "lib/svm/rote",
            args.parallelism, not args.declarations_only, args.profile)
