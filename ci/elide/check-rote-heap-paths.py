#!/usr/bin/env python3
"""Check live Truffle factory and cache identities in a Linux Native Image build."""

import os
from pathlib import Path
import runpy


objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))
truffle = runpy.run_path(str(Path(__file__).with_name("check-rote-truffle.py")))

MODEL = """package model;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.library.LibraryFactory;
import com.oracle.truffle.api.library.ReflectionLibrary;

public final class Model {
    // Read private references only in this test's initializer. The application never mutates them.
    private static Object cache(Object factory, String name) {
        try {
            var field = LibraryFactory.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(factory);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    public static final LibraryFactory<?> FACTORY = InteropLibrary.getFactory();
    public static final LibraryFactory<?> SECOND = ReflectionLibrary.getFactory();
    public static final Object FIXED = cache(FACTORY, "uncachedCache");
    public static final Object OTHER = cache(SECOND, "uncachedCache");
    public static final Object CACHED = cache(FACTORY, "cachedCache");
    public static final Object EXPORTS = cache(FACTORY, "exportCache");
    public static volatile int calls;
    public static boolean opaque() { return ++calls == 1; }
    public static final boolean CHANGE = Boolean.getBoolean("probe.change");
    public static final Object OWNER = CHANGE ? OTHER : FIXED;
    public static final Object FIELD = CHANGE ? CACHED : FIXED;
}
"""

PROBES = {name: f"Object run() {{ return Model.{name.upper()}; }}" for name in ("factory", "fixed", "owner", "field", "exports")}

# Keep both a symbolic cache and a string live across a call excluded from inlining.
PROBES["frame"] = """Object run() {
    Object cache = Model.FIXED;
    String label = "frame label";
    return Model.opaque() ? cache : label;
}"""

# Unrolling exposes a constant getMessages receiver after the checkpoint.
PROBES["unrolled"] = """int run(Object messages, com.oracle.truffle.api.library.LibraryFactory<?> other) {
    int mask = 0;
    for (int i = 0; i < 2; i++) {
        var factory = i == 0 ? Model.FACTORY : other;
        if (factory.getMessages() == messages) mask |= 1 << i;
    }
    return mask;
}"""

RUNNER = """import model.Model;

public final class Runner {
    public static void main(String[] args) {
        if (factory.Probe.run() != Model.FACTORY || fixed.Probe.run() != Model.FIXED || exports.Probe.run() != Model.EXPORTS ||
                        owner.Probe.run() != (Model.CHANGE ? Model.OTHER : Model.FIXED) ||
                        field.Probe.run() != (Model.CHANGE ? Model.CACHED : Model.FIXED) ||
                        Model.OTHER == Model.FIXED || Model.CACHED == Model.FIXED || Model.EXPORTS == Model.FIXED) {
            throw new AssertionError("Wrong factory or cache");
        }
        if (frame.Probe.run() != Model.FIXED || !"frame label".equals(frame.Probe.run()) || Model.calls != 2) {
            throw new AssertionError("Wrong frame reference");
        }
        if (unrolled.Probe.run(Model.FACTORY.getMessages(), Model.SECOND) != 1 ||
                        unrolled.Probe.run(Model.SECOND.getMessages(), Model.SECOND) != 2 ||
                        unrolled.Probe.run(Model.FACTORY.getMessages(), Model.FACTORY) != 3) {
            throw new AssertionError("Wrong messages after unrolling");
        }
        System.out.println(Model.CHANGE + " " + (Integer.parseInt(args[0]) + REVISION));
    }
}
"""


class Fixture(objects["Fixture"]):
    model = MODEL
    probes = PROBES

    def setup(self):
        cp = truffle["indexed_classpath"](self.tools.parent, self.root)
        self.paths += os.pathsep + cp
        self.flags.extend(["--initialize-at-build-time=model.Model", "--add-opens=org.graalvm.truffle/com.oracle.truffle.api.library=ALL-UNNAMED",
                           "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime", "-H:-UnlockExperimentalVMOptions"])
        self.java_options = ("-cp", cp)
        super().setup()
        self.java_options = ()

    def application(self, revision):
        source = self.root / "Runner.java"
        source.write_text(RUNNER.replace("REVISION", str(revision)), encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, source)

    @staticmethod
    def expect(outcomes, action, changed=False):
        for name, counts in outcomes.items():
            if name == "unrolled":
                expected = ("code_heap_fold",) if action == "record" else ("code_no_entry",)
            elif changed and name in ("owner", "field"):
                # The smaller image may lack a reachable path to the replacement cache.
                # If both paths exist, they must produce different graph keys.
                expected = ("code_graph", "code_ineligible/binding.com.oracle.graal.pointsto.heap.ImageHeapInstance")
            else:
                expected = (f"code_{action}", f"code_post_inline_{action}", f"code_post_host_inline_{action}")
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                raise RuntimeError(f"{name} expected {expected}, got {dict(counts)}")

    def changed(self, read):
        # Keep the same indexed JARs. Switch just the owner or just the field.
        self.java_options = ("-Dprobe.change=true",)
        self.expect(self.build("changed", read, "-J-Dprobe.change=true"), "reused", changed=True)


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
