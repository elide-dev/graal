#!/usr/bin/env python3
"""Experimental two-stage Native Image build for a stable SDK/library layer and an editable application."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import time
import uuid


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(data)
    return h.hexdigest()


def recipe(args):
    # Layer compatibility checks also run inside Native Image. In particular, never
    # suppress verification of the class path or the options stored by the producer.
    sdk = args.sdk
    inputs = [sdk / "release"]
    for directory in ("bin", "lib", "conf"):
        inputs.extend(sorted(p for p in (sdk / directory).rglob("*") if p.is_file()))
    return {
        "format": 1,
        "host": [sys.platform, platform.machine()],
        "sdk": str(sdk),
        "files": [(str(p.relative_to(sdk)), digest(p)) for p in inputs],
        "modules": args.module,
        "dependencies": [(str(p), digest(p)) for p in args.dependency],
        "bundles": args.bundle,
        "optimization": args.optimize,
        "report_unsupported_at_runtime": args.report_unsupported_at_runtime,
        "toolchain": args.toolchain,
    }


def key(config):
    return hashlib.sha256(json.dumps(config, sort_keys=True).encode()).hexdigest()


def build(args, work, name, *, base=None):
    windows = sys.platform == "win32"
    builder = args.sdk / "bin" / ("native-image.cmd" if windows else "native-image")
    command = [str(builder), "-O" + args.optimize, "-J-Dsvm.graphCache=false"]
    if args.parallelism:
        command += [f"--parallelism={args.parallelism}", f"-J-XX:ActiveProcessorCount={args.parallelism}"]
    if args.heap:
        command += [f"-J-Xmx{args.heap}"]
    command += ["-H:+UnlockExperimentalVMOptions", "-H:BuildOutputJSONFile=metrics.json"]
    if args.report_unsupported_at_runtime:
        command.append("-H:+ReportUnsupportedElementsAtRuntime")
    if args.bundle:
        command.append("-H:IncludeResourceBundles=" + ",".join(args.bundle))
    paths = list(args.dependency)
    if base is None:
        selectors = [f"module={m}" for m in args.module] + [f"path={p}" for p in paths]
        command.append("-H:LayerCreate=" + ",".join([name + ".nil", *selectors]))
    else:
        paths += args.class_path
        command.append(f"-H:LayerUse={base}")
        if not windows:
            rpath = "@loader_path" if sys.platform == "darwin" else "$ORIGIN"
            command.append("-H:LinkerRPath=" + rpath)
    command.append("-H:-UnlockExperimentalVMOptions")
    if paths:
        command += ["-cp", os.pathsep.join(map(str, paths))]
    command += ["-o", name]
    if base is not None:
        command.append(args.main)
    subprocess.run(command, cwd=work, check=True)


def library_suffix():
    return {"win32": ".dll", "darwin": ".dylib"}.get(sys.platform, ".so")


def check_layer(directory):
    if key(json.loads((directory / "recipe.json").read_text())) != directory.name:
        raise ValueError(f"Layer recipe mismatch in {directory}")
    metadata = json.loads((directory / "artifacts.json").read_text())
    if not isinstance(metadata, dict):
        raise ValueError(f"Invalid layer metadata in {directory}")
    archives = [name for name in metadata if name.endswith(".nil")]
    if len(archives) != 1 or Path(archives[0]).name != archives[0]:
        raise ValueError(f"Invalid layer metadata in {directory}")
    archive = directory / archives[0]
    library = archive.with_suffix(library_suffix())
    if set(metadata) != {archive.name, library.name}:
        raise ValueError(f"Layer library mismatch in {directory}")
    for path in (archive, library):
        if not path.is_file() or digest(path) != metadata[path.name]:
            raise ValueError(f"Damaged layer {directory}. Remove the affected cache entry and retry.")
    return archive, library


def prepare(args):
    config = recipe(args)
    directory = args.cache_dir / key(config)
    cached = directory.exists()
    if not cached:
        print(f"Building shared layer {directory}", flush=True)
        args.cache_dir.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=args.cache_dir) as temp:
            work = Path(temp) / "layer"
            work.mkdir()
            # Distinct library names keep existing executables runnable across cache
            # invalidations and across separate producers of the same recipe.
            name = "libni" + uuid.uuid4().hex[:20]
            build(args, work, name)
            artifacts = {p.name: digest(p) for p in (work / (name + ".nil"), work / (name + library_suffix()))}
            if config != recipe(args):
                raise ValueError("Layer inputs changed during the build. Retry with stable inputs.")
            (work / "recipe.json").write_text(json.dumps(config, indent=2))
            (work / "artifacts.json").write_text(json.dumps(artifacts))
            try:
                work.rename(directory)
            except OSError:
                # A concurrent producer can win the rename. Always use its matching pair.
                if not directory.is_dir():
                    raise
    else:
        print(f"Reusing shared layer {directory}", flush=True)
    archive, library = check_layer(directory)
    return archive, library, cached


def counts(work):
    metrics = json.loads((work / "metrics.json").read_text())
    return {
        "reachable_methods": metrics["analysis_results"]["methods"]["reachable"],
        "compilation_units": metrics["image_details"]["code_area"]["compilation_units"],
        "code_bytes": metrics["image_details"]["code_area"]["bytes"],
    }


def run(args):
    start = time.monotonic()
    archive, library, cached = prepare(args)
    summary = {"cache_hit": cached, "layer": archive.stem, "library_bytes": library.stat().st_size,
               "archive_bytes": archive.stat().st_size, "layer_seconds": time.monotonic() - start}
    if args.report:
        summary["base"] = counts(archive.parent)
    if args.precompute:
        return summary
    output = args.output
    if output.name == library.name:
        raise ValueError("The output name conflicts with the layer library")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temp:
        work = Path(temp)
        build(args, work, output.stem if sys.platform == "win32" else output.name, base=archive)
        if args.report:
            summary["application"] = counts(work)
        # Publish the executable last so a failed rebuild preserves the previous program.
        target = output.parent / library.name
        if not target.exists() or digest(target) != digest(library):
            shutil.copy2(library, work / library.name)
            os.replace(work / library.name, target)
        os.replace(work / output.name, output)
        summary["executable_bytes"] = output.stat().st_size
        summary["total_seconds"] = time.monotonic() - start
        print(f"Output {output} with {target} in {summary['total_seconds']:.2f}s", flush=True)
        return summary


def arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True, help="GraalVM home")
    parser.add_argument("--cache-dir", type=Path, required=True, help="Private persistent layer directory")
    parser.add_argument("--module", action="append", default=[], help="Stable JDK module, repeatable")
    parser.add_argument("--dependency", action="append", type=Path, default=[], help="Stable JAR, repeatable")
    parser.add_argument("--bundle", action="append", default=[], help="Resource bundle in the stable layer")
    parser.add_argument("--toolchain", default="", help="Cache namespace for a pinned native toolchain or sysroot")
    parser.add_argument("--optimize", choices=("b", "1", "2", "3", "s"), default="b")
    parser.add_argument("--report-unsupported-at-runtime", action="store_true")
    parser.add_argument("--parallelism", type=int)
    parser.add_argument("--heap", help="Maximum builder heap, for example 8g")
    parser.add_argument("--report", action="store_true", help="Print a final JSON line with per-layer work counts and sizes")
    parser.add_argument("--precompute", action="store_true", help="Build only the shared layer")
    parser.add_argument("--class-path", type=Path, default=[], action="append", help="Editable classes or JAR, repeatable")
    parser.add_argument("--main", help="Application entry point")
    parser.add_argument("--output", type=Path, help="Executable path")
    args = parser.parse_args(argv)
    args.sdk = args.sdk.resolve(strict=True)
    args.cache_dir = args.cache_dir.resolve()
    if not (args.sdk / "release").is_file():
        parser.error("Expected a GraalVM home with a release file")
    if any(not module or "," in module for module in args.module):
        parser.error("Supply one module name per --module")
    if not args.module and not args.dependency:
        parser.error("Select a stable --module or --dependency")
    if args.parallelism is not None and args.parallelism < 1:
        parser.error("--parallelism must be positive")
    if args.precompute:
        if args.output or args.main or args.class_path:
            parser.error("--precompute takes no application inputs")
    else:
        if not args.main or args.main.startswith(("-", "@")) or not args.output:
            parser.error("Supply --main and --output or select --precompute")
        if not args.output.name or args.output.name.startswith(("-", "@")) or args.output.name in ("..", "metrics.json"):
            parser.error("Invalid executable name")
        args.output = args.output.absolute()
        if sys.platform == "win32" and args.output.suffix.lower() != ".exe":
            args.output = args.output.with_name(args.output.name + ".exe")
    args.dependency = [p.resolve(strict=True) for p in args.dependency]
    args.class_path = [p.resolve(strict=True) for p in args.class_path]
    for p in args.dependency:
        if not p.is_file() or p.suffix.lower() != ".jar" or "," in str(p):
            parser.error(f"Expected a stable JAR path without commas, got {p}")
    if any(os.pathsep in str(p) for p in args.dependency + args.class_path):
        parser.error("A class path entry contains the class path separator")
    if args.output and (args.output.is_dir() or args.output.resolve() in args.dependency + args.class_path):
        parser.error("The executable must be separate from input files and directories")
    if set(args.dependency).intersection(args.class_path):
        parser.error("Keep the editable class path separate from the stable dependencies")
    if any(os.environ.get(k) for k in ("NATIVE_IMAGE_OPTIONS", "NATIVE_IMAGE_CONFIG_FILE")):
        parser.error("Unset external Native Image options so the cache recipe is explicit")
    return args


if __name__ == "__main__":
    try:
        options = arguments(sys.argv[1:])
        result = run(options)
        if options.report:
            print(json.dumps(result))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
