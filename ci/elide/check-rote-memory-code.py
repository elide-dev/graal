#!/usr/bin/env python3
"""Exercise Native Image code reuse for raw array reads, monitors, and image heap references."""

import runpy
from pathlib import Path


objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))

MODEL = """package model;
import jdk.internal.misc.Unsafe;

public final class Model {
    public static final class Pair {
        public final int first;
        public final Object second;

        public Pair(int first, Object second) {
            this.first = first;
            this.second = second;
        }
    }

    public enum Choice { YES, NO }
    public static final Choice PICK = Boolean.getBoolean("probe.other") ? Choice.NO : Choice.YES;
    public static final Unsafe U = Unsafe.getUnsafe();
    public static final String LEFT = new String(System.getProperty("probe.left", "same"));
    public static final String RIGHT = new String("same");
    public static final int[] TABLE = {Integer.getInteger("probe.table", 19), 23, -41, 71};

    public static int counter;

    public static int opaque(Object guard, int x) {
        if (!Thread.holdsLock(guard)) {
            throw new AssertionError("missing monitor");
        }
        if (x < 0) {
            throw new IllegalStateException();
        }
        counter++;
        return x ^ 29;
    }
}
"""


def raw(method, kind, element):
    return f"""{kind} run({kind}[] a, int i) {{
        if (a == null) return {"null" if kind == "Object" else "-1"};
        long offset = jdk.internal.misc.Unsafe.ARRAY_{element}_BASE_OFFSET + (long) (i & 3) * jdk.internal.misc.Unsafe.ARRAY_{element}_INDEX_SCALE;
        return Model.U.{method}(a, offset);
    }}"""


PROBES = {
    "raw": raw("getInt", "int", "INT"),
    "vol": raw("getIntVolatile", "int", "INT"),
    "ref": raw("getReference", "Object", "OBJECT"),
    "locked": "int run(Object g, int x) { synchronized (g) { return x * 47; } }",
    "nested": "int run(Object g, int x) { synchronized (g) { return Model.opaque(g, x); } }",
    "pair": "Model.Pair run(int x, Object second) { return new Model.Pair(x, second); }",
    "ints": "int[] run(int n, int x) { int[] a = new int[n]; a[0] = x; return a; }",
    "refarray": "Object[] run(Object x) { return new Object[] { x, null, x }; }",
    "unbox": "int run(Integer x) { return x.intValue(); }",
    "fence": "void run(Object x) { java.lang.ref.Reference.reachabilityFence(x); }",
    "isarray": "boolean run(Class<?> x) { return x.isArray(); }",
    "empty": "java.util.List<?> run() { return java.util.Collections.emptyList(); }",
    "choice": "Model.Choice run(int x) { return x < 0 ? Model.Choice.YES : Model.Choice.NO; }",
    "choicehash": "int run() { return Model.Choice.YES.hashCode(); }",
    "picked": "Model.Choice run() { return Model.PICK; }",
    "literal": 'String run(int x) { return x < 0 ? "negative" : "positive"; }',
    "distinct": "String run(int x) { return x < 0 ? Model.LEFT : Model.RIGHT; }",
    "table": "int run(int x) { return Model.TABLE[x & 3]; }",
}

RUNNER = """import model.Model;
public final class Runner {
    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]) + REVISION;
        int[] a = {x, x + 1, x + 2, x + 3};
        Object[] refs = {args[0], "one", "two", "three"};
        System.out.println(raw.Probe.run(a, x));
        System.out.println(vol.Probe.run(a, x));
        System.out.println(ref.Probe.run(refs, x));
        Object g = new Object();
        System.out.println(locked.Probe.run(g, x));
        try {
            System.out.println(nested.Probe.run(g, x));
        } catch (IllegalStateException expected) {
            System.out.println("exception");
        }
        if (Thread.holdsLock(g)) throw new AssertionError("monitor leaked");
        synchronized (g) {
            System.out.println(nested.Probe.run(g, x & 31));
            if (!Thread.holdsLock(g)) throw new AssertionError("outer monitor lost");
        }
        // Both virtual threads enter the same archived synchronized method. The
        // counter is deliberately non-atomic so missed updates fail the test.
        Model.counter = 0;
        Runnable task = () -> {
            for (int i = 0; i < 2000; i++) nested.Probe.run(g, i);
        };
        Thread first = Thread.startVirtualThread(task);
        Thread second = Thread.startVirtualThread(task);
        first.join();
        second.join();
        if (Model.counter != 4000) throw new AssertionError("lost monitor updates");
        Model.Pair result = pair.Probe.run(x, g);
        System.out.println(result.first);
        if (result.second != g) throw new AssertionError("wrong instance field");
        System.out.println(java.util.Arrays.toString(ints.Probe.run((x & 3) + 1, x)));
        Object[] objects = refarray.Probe.run(g);
        if (objects[0] != g || objects[1] != null || objects[2] != g) throw new AssertionError("wrong array");
        System.out.println(unbox.Probe.run(x));
        try {
            unbox.Probe.run(null);
            throw new AssertionError("unboxed null");
        } catch (NullPointerException expected) {
            System.out.println("null");
        }
        fence.Probe.run(result);
        System.out.println(isarray.Probe.run(objects.getClass()));
        System.out.println(isarray.Probe.run(g.getClass()));
        System.out.println(empty.Probe.run() == java.util.Collections.emptyList());
        Model.Choice selected = choice.Probe.run(x);
        System.out.println(selected.name());
        System.out.println(selected.ordinal());
        Model.Choice expected = x < 0 ? Model.Choice.YES : Model.Choice.NO;
        if (selected != expected) throw new AssertionError("wrong live enum");
        if (choicehash.Probe.run() != Model.Choice.YES.hashCode()) throw new AssertionError("stale enum hash");
        System.out.println(picked.Probe.run().name());
        String value = literal.Probe.run(x);
        System.out.println(value);
        System.out.println(value == value.intern());
        String s = distinct.Probe.run(x);
        System.out.println(s);
        System.out.println(s == Model.LEFT);
        System.out.println(s == Model.RIGHT);
        System.out.println(table.Probe.run(x));
    }
}
"""


class Fixture(objects["Fixture"]):
    model = MODEL
    probes = PROBES
    java_options = ("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",)

    def __init__(self, options, root):
        super().__init__(options, root)
        self.flags.extend([*self.java_options, "--initialize-at-build-time=model.Model,model.Model$Choice"])

    def application(self, revision):
        source = self.root / "Runner.java"
        source.write_text(RUNNER.replace("REVISION", str(revision)), encoding="utf-8")
        self.jdk("javac", *self.java_options, "-proc:none", "-d", "app", "-cp", self.paths, source)

    def expect(self, outcomes, action, changed=False):
        failures = []
        for name, counts in outcomes.items():
            expected = (f"code_{action}", f"code_post_inline_{action}")
            if changed and name in ("table", "distinct", "picked"):
                expected = ("code_graph",)
            elif name in self.uncached:
                expected = ("code_no_entry",)
            elif name in ("choicehash", "isarray") and action != "record":
                # Require capture. A folded enum hash or the graph for Class.isArray can
                # differ across images. Only a fingerprint miss may replace a hit. Runner
                # checks both results and a verification miss must leave no replay entry.
                expected += ("code_graph",)
                if action == "verify" and counts["code_graph"]:
                    self.uncached.add(name)
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                failures.append(f"{name} expected {expected}, got {dict(counts)}")
        if failures:
            raise RuntimeError("\n".join(failures))

    def changed(self, read):
        # All indexed JARs and application classes stay byte-identical. Only
        # values read by the build-time initializer change.
        properties = ("-Dprobe.table=57", "-Dprobe.left=diff", "-Dprobe.other=true")
        self.java_options += properties
        self.expect(self.build("changed", read, *properties), "reused", changed=True)


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
