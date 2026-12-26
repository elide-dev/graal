#!/usr/bin/env python3
"""Check Native Image compilation reuse for volatile primitive static fields."""

import runpy
from pathlib import Path


objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))

MODEL = """package model;

public final class Model {
    public static volatile double padding;
    public static volatile long counter;
    public static volatile int value;
    public static volatile int other;
    public static volatile boolean seen;

    public static int initial(int seed) { return seed ^ 7; }
}
"""

PROBES = {
    # EncapsulatingNodeReference.getCurrent() reads seenNullContext before setting it.
    "first": """boolean run() {
        if (!Model.seen) {
            Model.seen = true;
            return true;
        }
        return false;
    }""",
    "flag": "boolean run() { return Model.seen; }",
    "update": """int run(int next) {
        int previous = Model.value;
        Model.value = next;
        return previous;
    }""",
    "swap": """void run() {
        int previous = Model.value;
        Model.value = Model.other;
        Model.other = previous;
    }""",
    "wide": """long run(long next) {
        long previous = Model.counter;
        Model.counter = next;
        return previous;
    }""",
    "independent": "int run(int x) { return (x * 19) ^ (x >>> 13); }",
}

RUNNER = """import model.Model;

public final class Runner {
    public static void main(String[] args) {
        int seed = Integer.parseInt(args[0]) + REVISION;
        SET_PADDING
        int initial = Model.initial(seed);
        Model.value = initial;
        Model.counter = 1L << 40;
        if (flag.Probe.run() || !first.Probe.run() || !Model.seen) throw new AssertionError("first visit");
        if (!flag.Probe.run() || first.Probe.run()) throw new AssertionError("repeat visit");
        int next = independent.Probe.run(seed);
        if (update.Probe.run(next) != initial || Model.value != next) throw new AssertionError("first update");
        Model.seen = false;
        if (flag.Probe.run() || !first.Probe.run()) throw new AssertionError("reset");
        if (update.Probe.run(~next) != next || Model.value != ~next) throw new AssertionError("second update");
        long wideValue = (1L << 48) + seed;
        if (wide.Probe.run(wideValue) != (1L << 40) || Model.counter != wideValue) throw new AssertionError("long update");
        Model.other = next;
        swap.Probe.run();
        if (Model.value != next || Model.other != ~next) throw new AssertionError("wrong field");
        CHECK_PADDING
        System.out.println(initial + ":" + Model.seen + ":" + Model.value);
    }
}
"""


class Fixture(objects["Fixture"]):
    model = MODEL
    probes = PROBES

    def application(self, revision, shifted=False):
        source = self.root / "Runner.java"
        setup = "double marker = seed + 0.5; Model.padding = marker;" if shifted else ""
        check = 'if (Model.padding != marker) throw new AssertionError("padding changed");' if shifted else ""
        code = RUNNER.replace("REVISION", str(revision)).replace("SET_PADDING", setup).replace("CHECK_PADDING", check)
        source.write_text(code, encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, source)

    @staticmethod
    def expect(outcomes, action, changed=False):
        for name, counts in outcomes.items():
            if changed and name != "independent":
                expected = ("code_graph",)
            else:
                expected = (f"code_{action}", f"code_post_inline_{action}")
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                raise RuntimeError(f"{name} expected {expected}, got {dict(counts)}")

    def changed(self, read):
        # Doubles precede longs, ints and booleans in the primitive field array. Make a new
        # double reachable from the application while keeping every indexed JAR unchanged.
        # The archive must relocate each operand to the current field when its offset changes.
        self.application(17, shifted=True)
        self.expect(self.build("shifted", read), "reused")

        # Restore reachability and change the model JAR without changing its field layout.
        self.application(17)
        (self.root / "Model.java").write_text(MODEL.replace("seed ^ 7", "seed ^ 31"), encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "classes", "Model.java")
        self.jdk("jar", "cf", "model.jar", "-C", "classes", "model")
        (self.root / "model-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, "model.jar")
        self.expect(self.build("changed", read), "reused", changed=True)


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
