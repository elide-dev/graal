#!/usr/bin/env python3
"""Exercise two real application revisions with a cached jdk.compiler layer."""

import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--cache-dir", type=Path, required=True)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap", default="8g")
    parser.add_argument("--optimize", choices=("b", "3"), default="b")
    args = parser.parse_args()
    sdk = args.sdk.resolve()
    windows = sys.platform == "win32"
    javac = sdk / "bin" / ("javac.exe" if windows else "javac")
    script = Path(__file__).with_name("incremental-native-image.py")
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        classes = root / "classes"
        classes.mkdir()
        source = root / "Tool.java"
        executable = root / "out" / ("tool.exe" if windows else "tool")
        command = [sys.executable, str(script), "--sdk", str(sdk), "--cache-dir", str(args.cache_dir),
                   "--parallelism", str(args.parallelism), "--heap", args.heap, "--optimize", args.optimize,
                   "--report", "--module", "jdk.compiler", "--report-unsupported-at-runtime",
                   "--bundle", "com.sun.tools.javac.resources.compiler", "--bundle", "com.sun.tools.javac.resources.javac",
                   "--bundle", "com.sun.tools.javac.resources.version",
                   "--class-path", str(classes), "--main", "Tool", "--output", str(executable)]
        previous = None
        for revision, expression in enumerate(('args.length', 'new Revision().value(args.length)'), start=1):
            extra = "" if revision == 1 else "class Revision { int value(int count) { return count + 1; } }"
            source.write_text(f"""
public final class Tool {{
    public static void main(String[] args) {{
        System.out.println("revision " + ({expression}));
        System.exit(com.sun.tools.javac.Main.compile(args));
    }}
}}
{extra}
""")
            subprocess.run([str(javac), "-d", str(classes), str(source)], check=True)
            completed = subprocess.run(command, stdout=subprocess.PIPE, text=True)
            print(completed.stdout, flush=True)
            completed.check_returncode()
            report = json.loads(completed.stdout.splitlines()[-1])
            if revision == 2 and not report["cache_hit"]:
                raise RuntimeError("Second build did not consume a cached layer")
            if report["application"]["compilation_units"] >= report["base"]["compilation_units"]:
                raise RuntimeError("Expected the application to compile fewer units than the base")
            libraries = list(executable.parent.glob("libni*"))
            if len(libraries) != 1:
                raise RuntimeError(f"Expected one runtime library, found {libraries}")
            stat = libraries[0].stat()
            current = libraries[0].name, stat.st_mtime_ns, stat.st_size
            if previous is not None and previous != current:
                raise RuntimeError("The application edit replaced the stable library")
            previous = current
            result = subprocess.run([str(executable), f"-Djava.home={sdk}", "-version"], cwd=root,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=True)
            print(result.stdout, flush=True)
            if f"revision {revision}" not in result.stdout.splitlines() or "javac " not in result.stdout:
                raise RuntimeError("Wrong application revision or missing compiler output")


if __name__ == "__main__":
    main()
