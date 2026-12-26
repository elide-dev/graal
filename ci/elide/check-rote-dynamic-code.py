#!/usr/bin/env python3
"""Check Native Image compilation reuse for dynamic type checks and cached receiver classes."""

import runpy
from pathlib import Path


objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))

MODEL = """package model;

public final class Model {
    public final Class<?> receiverClass;
    public final Class<?> otherClass;

    public Model(Class<?> receiverClass, Class<?> otherClass) {
        this.receiverClass = receiverClass;
        this.otherClass = otherClass;
    }
}
"""

PROBES = {
    # Unrolling makes the two class literals visible after the checkpoint.
    "unrolled": """int run(Object value) {
        int matches = 0;
        for (int i = 0; i < 2; i++) {
            Class<?> type = i == 0 ? Number.class : CharSequence.class;
            if (type.isInstance(value)) matches |= 1 << i;
        }
        return matches;
    }""",
    "dynamic": "boolean run(Class<?> type, Object value) { return type.isInstance(value); }",
    "checked": "Object run(Class<?> type, Object value) { return type.cast(value); }",
    "guard": "boolean run(Model cache, Object value) { return cache.receiverClass.isInstance(value); }",
    # Truffle dispatch can select a cached receiver class or the current receiver's class.
    "dispatch": """boolean run(Model cache, Object receiver, Object value) {
        Class<?> type = cache == null ? receiver.getClass() : cache.receiverClass;
        return type.isInstance(value);
    }""",
}

RUNNER = """import model.Model;

public final class Runner {
    private static void test(Class<?> type, Object value, boolean matches) {
        if (dynamic.Probe.run(type, value) != matches) throw new AssertionError("bad isInstance");
        Model cache = new Model(type, Object.class);
        if (guard.Probe.run(cache, value) != matches) throw new AssertionError("bad cached class");
        if (dispatch.Probe.run(cache, null, value) != matches) throw new AssertionError("bad dispatch");
        if (matches || value == null) {
            if (checked.Probe.run(type, value) != value) throw new AssertionError("cast changed reference");
        } else {
            try {
                checked.Probe.run(type, value);
                throw new AssertionError("cast accepted incompatible value");
            } catch (ClassCastException expected) {
                // A non-null value failed the type check.
            }
        }
        // Keep both Class fields live and observable when the dependency changes.
        if (!dynamic.Probe.run(cache.otherClass, cache)) throw new AssertionError("bad second class");
    }

    public static void main(String[] args) {
        int seed = Integer.parseInt(args[0]) + REVISION;
        Object text = args[0];
        Object array = new int[seed & 31];
        if (unrolled.Probe.run(seed) != 1 || unrolled.Probe.run(text) != 2 || unrolled.Probe.run(array) != 0) {
            throw new AssertionError("wrong type after unrolling");
        }
        test(String.class, text, true);
        test(String.class, null, false);
        test(CharSequence.class, text, true);
        test(CharSequence.class, array, false);
        test(Object[].class, args, true);
        test(Object[].class, array, false);
        test(int[].class, array, true);
        String[][] matrix = new String[1][1];
        test(Cloneable[].class, matrix, true);
        test(java.io.Serializable[].class, matrix, true);
        test(Runnable[].class, matrix, false);
        test(Runnable[].class, new Thread[1], true);
        test(int.class, seed, false);
        test(int.class, null, false);
        test(void.class, text, false);
        Object[] values = seed < 0 ? args : new Object[]{text};
        test(values.getClass().getComponentType(), array, seed >= 0);
        if (!dispatch.Probe.run(null, text, args[0])) throw new AssertionError("missing receiver class");
        if (dispatch.Probe.run(null, array, text)) throw new AssertionError("wrong receiver class");
        try {
            dynamic.Probe.run(null, null);
            throw new AssertionError("null class accepted");
        } catch (NullPointerException expected) {
            // A null Class receiver fails even if the tested value is also null.
        }
        System.out.println(seed);
    }
}
"""


class Fixture(objects["Fixture"]):
    model = MODEL
    probes = PROBES

    def application(self, revision):
        source = self.root / "Runner.java"
        source.write_text(RUNNER.replace("REVISION", str(revision)), encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, source)

    @staticmethod
    def expect(outcomes, action, changed=False):
        for name, counts in outcomes.items():
            if name == "unrolled":
                expected = ("code_dynamic_fold",) if action == "record" else ("code_no_entry",)
            elif changed and name in ("guard", "dispatch"):
                expected = ("code_graph",)
            else:
                expected = (f"code_{action}", f"code_post_inline_{action}")
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                raise RuntimeError(f"{name} expected {expected}, got {dict(counts)}")

    def changed(self, read):
        # Reorder the two fields while preserving their descriptors, constructor and caller JARs.
        updated = MODEL.replace("receiverClass;\n    public final Class<?> otherClass;", "otherClass;\n    public final Class<?> receiverClass;")
        (self.root / "Model.java").write_text(updated, encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "classes", "Model.java")
        self.jdk("jar", "cf", "model.jar", "-C", "classes", "model")
        (self.root / "model-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, "model.jar")
        self.expect(self.build("changed", read), "reused", changed=True)


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
