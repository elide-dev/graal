"""Check the shared library dependencies and run the native guest."""

from pathlib import Path
import subprocess
import sys


def main():
    image, parent, guest = sys.argv[1:]
    binary = Path(image).absolute()
    print(f"{binary.name} {binary.stat().st_size} bytes")
    dynamic = subprocess.check_output(["readelf", "-d", binary], text=True)
    for library in ("libbase.so", parent):
        if f"[{library}]" not in dynamic:
            raise AssertionError(f"{binary} missing {library}\n{dynamic}")
        staged = binary.parent / (binary.name.removesuffix("-bin") + ".runtime_libs") / library
        print(f"{library} {staged.stat().st_size} bytes")
    for value, expected in [(19, 42), (-4, -4)]:
        output = subprocess.check_output([binary, str(value)], text=True)
        print(output, end="")
        if guest == "LayerSL" and "Guest stack walk passed" not in output:
            raise AssertionError(output)
        result = value + 2 if guest == "LayerControl" else expected
        if output.split()[-1] != str(result):
            raise AssertionError(f"{guest}({value}) expected {result}, got {output}")


if __name__ == "__main__":
    main()
