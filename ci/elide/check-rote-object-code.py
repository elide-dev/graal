#!/usr/bin/env python3
"""Check Native Image compilation reuse for object operations and polymorphic calls."""

import argparse
from collections import Counter
import csv
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


MODEL = """package model;

public final class Model {
    public interface Operation {
        int apply(int x);
    }
    public abstract static class Op implements Operation {
        public abstract int calc(int x);
    }
    public static final class A extends Op {
        public int calc(int x) { return (x ^ 177) * 37; }
        public int apply(int x) { return x + (x >>> 13); }
    }
    public static final class B extends Op {
        public int calc(int x) { return (x * 41) ^ 29; }
        public int apply(int x) { return (x >>> 11) - x; }
    }
    public static final class C extends Op {
        public int calc(int x) { return (x << 3) + 111; }
        public int apply(int x) { return (x >>> 3) ^ 123; }
    }
    public static final class Pair {
        public final int x;
        public final int y;
        public Pair(int x, int y) { this.x = x; this.y = y; }
    }
    public static int opaque(int x) { return (x ^ (x >>> 12)) * 27; }
    public static int retain(Pair p) { return (p.x ^ p.y) * 119; }
    public static int retain(int[] a) { return (a[0] ^ a[1]) * 47; }
    public static Pair makePair(int x) { return new Pair(x * 11, x ^ 37); }
    public static int[] makeArray(int x) { return new int[]{x * 3, x ^ 17}; }
}
"""

# Each probe JAR has only one compiled method. No implementation or helper method can count as
# a hit for its caller in the per-origin profile.
PROBES = {
    "testiface": "boolean run(Object value) { return value instanceof Model.Operation; }",
    "cast": "Model.A run(Object value) { return (Model.A) value; }",
    "exact": "boolean run(Object value) { return value instanceof Model.A; }",
    "lookup": "Class<?> run(Object value) { return value.getClass(); }",
    "nullable": "Class<?> run(Object value) { return value.getClass(); }",
    "equal": "boolean run(Model.Op op) { return op.getClass() == Model.A.class; }",
    "literal": "Class<?> run(int x) { return x == 0 ? Model.A.class : Model.B.class; }",
    # Return the allocation, make it escape in just one branch, or retain its
    # virtual state in the call frame while an opaque helper runs.
    "box": "Model.Pair run(int x) { return Model.makePair(x); }",
    "vector": "int[] run(int x) { return Model.makeArray(x); }",
    "branch": "int run(int x) { Model.Pair p = Model.makePair(x); return x == 0 ? Model.retain(p) : p.x + p.y; }",
    "brancharray": "int run(int x) { int[] a = Model.makeArray(x); return x == 0 ? Model.retain(a) : a[0] + a[1]; }",
    "keep": "int run(int x) { Model.Pair p = Model.makePair(x); int v = Model.opaque(x); return p.x + p.y + v; }",
    "keeparray": "int run(int x) { int[] a = Model.makeArray(x); int v = Model.opaque(x); return a[0] + a[1] + v; }",
    "join": "int run(int x) { Model.Pair p = x >= 0 ? Model.makePair(x) : Model.makePair(~x); return Model.retain(p); }",
    "dispatch": "int run(Model.Op op, int x) { return op.calc(x); }",
    "iface": "int run(Model.Operation op, int x) { return op.apply(x); }",
}

SEEDS = ("-17", "0", "1", "2", "-19", "2147483647", "-2147483648")


class Fixture:
    model = MODEL
    probes = PROBES
    java_options = ()

    def __init__(self, options, root):
        home = options.home.resolve(strict=True)
        self.root = root
        self.uncached = set()
        self.tools = home / "bin"
        self.producer = home / "lib/svm/rote-javac.jar"
        self.jars = [root / f"{name}.jar" for name in ("model", *self.probes)]
        self.paths = os.pathsep.join(map(str, [root / "app", *self.jars]))
        # Inline the factories during high-tier optimization, leaving each
        # caller and the targets of the indirect calls separately observable.
        helpers = ["model.*.calc", "model.*.apply", "model.Model.opaque", "model.Model.retain"]
        never_inline = ",".join([f"{name}.Probe.run" for name in self.probes] + helpers)
        self.flags = ["-O3", f"--parallelism={options.parallelism}", f"-J-XX:ActiveProcessorCount={options.parallelism}",
                      "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true", "-J-Dsvm.roteBitcode=false",
                      "-J-Dsvm.roteCode.explain=true", f"-J-Dsvm.rote.cacheDir={root / 'cache'}",
                      "-H:+UnlockExperimentalVMOptions", "-H:+PrintMethodFlowProfile", f"-H:NeverInline={never_inline}",
                      "-H:-AOTTrivialInline", "-H:PriorityForceInline=model.Model.make*,model.Model$Pair.<init>"]
        if options.gc:
            self.flags.append(f"--gc={options.gc}")
        if options.slow_monitors:
            self.flags.append("-H:-UseMonitorFastPath")
        if options.open_hubs:
            self.flags.append("-H:-ClosedTypeWorldHubLayout")
        self.flags.append("-H:-UnlockExperimentalVMOptions")
        if options.heap:
            self.flags.append(f"-J-Xmx{options.heap}")

    def jdk(self, tool, *args):
        subprocess.run([self.tools / tool, *args], cwd=self.root, check=True)

    def setup(self):
        sources = [self.root / "Model.java"]
        sources[0].write_text(self.model, encoding="utf-8")
        for name, method in self.probes.items():
            source = self.root / name / "Probe.java"
            source.parent.mkdir()
            source.write_text(f"package {name}; import model.Model; public final class Probe {{ public static {method} }}", encoding="utf-8")
            sources.append(source)
        self.jdk("javac", *self.java_options, "-proc:none", "-d", "classes", *sources)
        for jar in self.jars:
            self.jdk("jar", "cf", jar, "-C", "classes", jar.stem)
        self.jdk("java", "-jar", self.producer, *self.jars)
        self.application(0)

    def application(self, revision, third=False):
        # Change only the dispatch inputs. Feeding C to the other callers could
        # also change their profiles and invalidate otherwise reusable code.
        extra = """Model.Op c = new Model.C();
                    System.out.println(dispatch.Probe.run(c, x));
                    System.out.println(iface.Probe.run(c, x));""" if third else ""
        # Keep Pair materialized in the application so both fields have a hosted layout.
        (self.root / "Runner.java").write_text(f"""import model.Model;
            public final class Runner {{
                private static volatile Model.Pair escaped;
                public static void main(String[] args) {{
                    int x = Integer.parseInt(args[0]) + {revision};
                    escaped = new Model.Pair(x, ~x);
                    System.out.println(escaped.x + ":" + escaped.y);
                    System.out.println(literal.Probe.run(x).getName());
                    escaped = box.Probe.run(x);
                    System.out.println(escaped.x + ":" + escaped.y);
                    System.out.println(Model.retain(vector.Probe.run(x)));
                    System.out.println(branch.Probe.run(x));
                    System.out.println(brancharray.Probe.run(x));
                    System.out.println(keep.Probe.run(x));
                    System.out.println(keeparray.Probe.run(x));
                    System.out.println(join.Probe.run(x));
                    System.out.println(lookup.Probe.run(args).getName());
                    System.out.println(lookup.Probe.run("probe").getName());
                    System.out.println(lookup.Probe.run(String.class).getName());
                    System.out.println(nullable.Probe.run(args).getName());
                    System.out.println(nullable.Probe.run(args[0]).getName());
                    try {{
                        nullable.Probe.run(null);
                        throw new AssertionError("Object.getClass accepted null");
                    }} catch (NullPointerException expected) {{
                        System.out.println("null");
                    }}
                    System.out.println(cast.Probe.run(null));
                    System.out.println(exact.Probe.run(null));
                    System.out.println(testiface.Probe.run(escaped));
                    for (int i = 0; i < 2; i++) {{
                        Model.Op op = i == 0 ? new Model.A() : new Model.B();
                        try {{
                            System.out.println(cast.Probe.run(op).getClass().getName());
                        }} catch (ClassCastException expected) {{
                            System.out.println("bad cast");
                        }}
                        System.out.println(exact.Probe.run(op));
                        System.out.println(testiface.Probe.run(op));
                        System.out.println(equal.Probe.run(op));
                        System.out.println(dispatch.Probe.run(op, x));
                        System.out.println(iface.Probe.run(op, x));
                    }}
                    {extra}
                }}
            }}""", encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, "Runner.java")

    def build(self, mode, *flags):
        work = self.root / mode
        work.mkdir()
        image = work / "runner"
        print(f"Building Rote object probe ({mode})", flush=True)
        run = subprocess.run([self.tools / "native-image", *self.flags, *flags, "-cp", self.paths, "-o", image, "Runner"],
                             cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        (work / "build.log").write_text(run.stdout, encoding="utf-8")
        if run.returncode:
            print(run.stdout, flush=True)
            run.check_returncode()
        outcomes = {name: Counter() for name in self.probes}
        report, = (work / "reports").glob("method_compilation_profile_*.csv")
        with report.open(encoding="utf-8", newline="") as stream:
            for row in csv.DictReader(stream):
                if row["phase"] == "compile":
                    for name in self.probes:
                        if row["source"].endswith(f"/{name}.jar"):
                            outcomes[name][row["outcome"]] += int(row["tasks"])
        for name, counts in outcomes.items():
            print(f"{mode} {name} {dict(counts)}", flush=True)
        for seed in SEEDS:
            expected = subprocess.check_output([self.tools / "java", *self.java_options, "-cp", self.paths, "Runner", seed], cwd=work, timeout=60)
            actual = subprocess.check_output([image, seed], cwd=work, timeout=60)
            if actual != expected:
                raise RuntimeError(f"{mode} mismatch for {seed}, expected {expected!r}, got {actual!r}")
        return outcomes

    def expect(self, outcomes, action, misses=()):
        failures = []
        for name, counts in outcomes.items():
            if name in self.uncached:
                expected = ("code_no_entry",)
            elif name in misses:
                expected = ("code_graph",)
            elif name == "testiface" and action != "record":
                # Interface slots and profile hints can change with the reachable types.
                # A verification miss must not appear in the filtered archive.
                expected = (f"code_{action}", "code_graph")
                if action == "verify" and counts["code_graph"]:
                    self.uncached.add(name)
            elif name in ("cast", "exact", "testiface", "lookup", "nullable", "equal", "literal"):
                expected = (f"code_{action}",)
            elif name in ("dispatch", "iface"):
                expected = (f"code_{action}", f"code_post_inline_{action}")
            else:
                expected = (f"code_post_inline_{action}",)
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                failures.append(f"{name} expected {expected}, got {dict(counts)}")
        if failures:
            raise RuntimeError("\n".join(failures))

    def check(self, capture_only=False):
        self.setup()
        raw = self.root / "raw.bin"
        verified = self.root / "verified.bin"
        read = f"-J-Dsvm.roteCode.read={verified}"
        self.expect(self.build("capture", f"-J-Dsvm.roteCode.write={raw}"), "record")
        if capture_only:
            return
        self.expect(self.build("verify", f"-J-Dsvm.roteCode.read={raw}", "-J-Dsvm.roteCode.verify=true",
                               f"-J-Dsvm.roteCode.write={verified}"), "verify")
        self.application(17)
        self.expect(self.build("reuse", read), "reused")
        self.changed(read)

    def changed(self, read):
        # Both indirect calls gain a target without changing the indexed JARs.
        self.application(17, third=True)
        self.expect(self.build("third", read), "reused", misses=("dispatch", "iface"))
        # Restore the original targets, then change only the JAR that supplied types and factories.
        self.application(17)
        with zipfile.ZipFile(self.root / "model.jar", "a") as jar:
            jar.writestr("revision", b"2")
        (self.root / "model-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, "model.jar")
        # The getClass callers depend only on JDK classes.
        self.expect(self.build("repacked", read), "reused", misses=self.probes.keys() - {"lookup", "nullable"})


def main(fixture=Fixture, description=__doc__):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("home", type=Path)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap")
    parser.add_argument("--gc", help="Select a garbage collector supported by the tested SDK")
    parser.add_argument("--slow-monitors", action="store_true", help="Disable monitor fast paths for this probe")
    parser.add_argument("--open-hubs", action="store_true", help="Use open-world hub layout for interface checks and dispatch")
    parser.add_argument("--work-dir", type=Path, help="Keep intermediate files in a new subdirectory here")
    parser.add_argument("--capture-only", action="store_true", help="Check recording and JVM output only")
    options = parser.parse_args()
    if options.work_dir:
        options.work_dir.mkdir(parents=True, exist_ok=True)
        root = Path(tempfile.mkdtemp(prefix="rote-object-", dir=options.work_dir.resolve()))
        print(f"Keeping object probe in {root}", flush=True)
        fixture(options, root).check(options.capture_only)
    else:
        with tempfile.TemporaryDirectory(prefix="rote-object-") as temp:
            fixture(options, Path(temp).resolve()).check(options.capture_only)


if __name__ == "__main__":
    main()
