#!/usr/bin/env python3
"""Check reuse of array copies, allocation and SDK roots against the JVM."""

from pathlib import Path
import runpy

objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))


class Fixture(objects["Fixture"]):
    probes = {
        "overlap": """void run(int[] src, int from, int[] dst, int to, int count) {
            System.arraycopy(src, from, dst, to, count);
        }""",
        "checked": """void run(Object[] src, Object[] dst, int count) {
            System.arraycopy(src, 0, dst, 0, count);
        }""",
        "resize": "int[] run(int[] array, int size) { return java.util.Arrays.copyOf(array, size); }",
        "slice": "int[] run(int[] array, int from, int to) { return java.util.Arrays.copyOfRange(array, from, to); }",
        "empty": "java.util.Optional<?> run() { return java.util.Optional.empty(); }",
    }

    def application(self, revision):
        source = self.root / "Runner.java"
        source.write_text("""import java.util.Arrays;
            public final class Runner {
                public static void main(String[] args) {
                    int n = Integer.parseInt(args[0]) + REVISION;
                    int[] a = {n, 2, 3, 4, n + 5};
                    overlap.Probe.run(a, 0, a, 1, 4);
                    System.out.println(Arrays.toString(a));
                    overlap.Probe.run(a, 1, a, 0, 4);
                    System.out.println(Arrays.toString(a));
                    overlap.Probe.run(a, 5, a, 5, 0);
                    try {
                        overlap.Probe.run(a, -1, a, 0, 1);
                        throw new AssertionError();
                    } catch (IndexOutOfBoundsException expected) {}
                    try {
                        overlap.Probe.run(null, 0, a, 0, 0);
                        throw new AssertionError();
                    } catch (NullPointerException expected) {}
                    String[] dst = {"old", "unchanged"};
                    checked.Probe.run(args, dst, 1);
                    try {
                        checked.Probe.run(new Object[]{"first", n}, dst, 2);
                        throw new AssertionError();
                    } catch (ArrayStoreException expected) {
                        System.out.println(Arrays.toString(dst));
                    }
                    System.out.println(Arrays.toString(resize.Probe.run(a, n & 7)));
                    System.out.println(Arrays.toString(slice.Probe.run(a, 1, 7)));
                    try {
                        resize.Probe.run(a, -1);
                        throw new AssertionError();
                    } catch (NegativeArraySizeException expected) {}
                    try {
                        slice.Probe.run(a, 3, 1);
                        throw new AssertionError();
                    } catch (IllegalArgumentException expected) {}
                    System.out.println(empty.Probe.run() == java.util.Optional.empty());
                }
            }""".replace("REVISION", str(revision)), encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, source)

    @staticmethod
    def expect(outcomes, action):
        for name, counts in outcomes.items():
            if sum(counts.values()) != 1 or not (counts[f"code_{action}"] or counts[f"code_post_inline_{action}"]):
                raise RuntimeError(f"{name} expected {action}, got {dict(counts)}")

    def changed(self, read):
        # Keep the signature and change only the slice that the dependency returns.
        source = self.root / "slice/Probe.java"
        source.write_text(source.read_text(encoding="utf-8").replace("array, from, to", "array, from, to + 1"), encoding="utf-8")
        self.jdk("javac", "-proc:none", "-cp", self.paths, "-d", "classes", source)
        self.jdk("jar", "cf", "slice.jar", "-C", "classes", "slice")
        (self.root / "slice-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, "slice.jar")
        outcomes = self.build("changed", read)
        changed = outcomes.pop("slice")
        if changed["code_graph"] != 1 or sum(changed.values()) != 1:
            raise RuntimeError(f"Expected a graph miss on the changed slice, got {dict(changed)}")
        self.expect(outcomes, "reused")


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
