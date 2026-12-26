#!/usr/bin/env python3
"""Exercise Native Image compilation reuse for identity hashes of live objects.

Pass --gc serial to also check rejection of an incompatible identity hash layout.
"""

import runpy
import subprocess
from pathlib import Path


objects = runpy.run_path(str(Path(__file__).with_name("check-rote-object-code.py")))

MODEL = """package model;

public final class Model {
    public static final class Token {
        private int payload;
        public Token(int value) { payload = value; }
        public long value() { return payload; }
    }
}
"""

PROBES = {
    "identity": "int run(Object value) { return System.identityHashCode(value); }",
    "arrays": "int run(int[] value) { return System.identityHashCode(value); }",
    "typed": "int run(Model.Token value) { return System.identityHashCode(value); }",
    "ordinary": "int run(Model.Token value) { return value.hashCode(); }",
    # Generated Truffle dispatch joins getClass() with a cached receiver class.
    "receiver": """int run(Object value, Class<?> cached) {
        return System.identityHashCode(cached == null ? value.getClass() : cached);
    }""",
    "unrolled": """int run(int value) {
        for (int i = 0; i < 2; i++) {
            value ^= System.identityHashCode(i == 0 ? String.class : int[].class);
        }
        return value;
    }""",
}

RUNNER = """import java.util.concurrent.Phaser;
import model.Model;

public final class Runner {
    private static void check(int actual, int expected) {
        if (actual != expected) throw new AssertionError("inconsistent identity hash");
    }

    public static void main(String[] args) throws InterruptedException {
        int seed = Integer.parseInt(args[0]) + REVISION;
        check(identity.Probe.run(null), 0);
        check(arrays.Probe.run(null), 0);
        try {
            ordinary.Probe.run(null);
            throw new AssertionError("hashCode accepted a null receiver");
        } catch (NullPointerException expected) {
            // Object.hashCode requires a receiver even though identityHashCode accepts null.
        }

        // Race the first hash installation on an object with the default hashCode.
        Model.Token token = new Model.Token(seed);
        Phaser start = new Phaser(2);
        int[] hashes = new int[2];
        Thread first = Thread.startVirtualThread(() -> {
            start.arriveAndAwaitAdvance();
            hashes[0] = typed.Probe.run(token);
        });
        Thread second = Thread.startVirtualThread(() -> {
            start.arriveAndAwaitAdvance();
            hashes[1] = ordinary.Probe.run(token);
        });
        first.join();
        second.join();
        int expected = System.identityHashCode(token);
        check(hashes[0], expected);
        check(hashes[1], expected);

        int[] array = new int[seed & 31];
        Object alias = array;
        int arrayHash = arrays.Probe.run(array);
        check(identity.Probe.run(alias), arrayHash);
        // String overrides hashCode. The generic probe must still compute identity.
        String text = new String(args[0]);
        int textHash = identity.Probe.run(text);
        check(textHash, System.identityHashCode(text));
        int stringClass = System.identityHashCode(String.class);
        int arrayClass = System.identityHashCode(int[].class);
        check(receiver.Probe.run(text, null), stringClass);
        check(receiver.Probe.run(text, int[].class), arrayClass);
        check(receiver.Probe.run(alias, null), arrayClass);
        check(unrolled.Probe.run(seed), seed ^ stringClass ^ arrayClass);
        System.gc();
        check(typed.Probe.run(token), expected);
        check(ordinary.Probe.run(token), expected);
        check(System.identityHashCode(alias), arrayHash);
        check(arrays.Probe.run(array), arrayHash);
        check(identity.Probe.run(text), textHash);
        // Only deterministic output is compared between JVM and native processes.
        System.out.println(token.value());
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
                # Full unrolling exposes both class literals after the checkpoint.
                expected = ("code_identity_fold",) if action == "record" else ("code_no_entry",)
            elif changed and name in ("typed", "ordinary"):
                expected = ("code_graph",)
            else:
                expected = (f"code_{action}", f"code_post_inline_{action}")
            if sum(counts.values()) != 1 or not any(counts[key] for key in expected):
                raise RuntimeError(f"{name} expected {expected}, got {dict(counts)}")

    def reject_incompatible_layout(self, read):
        # Serial defaults to optional slots with compressed, shifted references.
        # An explicit archive with a different target must fail before compilation.
        work = self.root / "fixed-slots"
        work.mkdir()
        print("Checking Rote archive rejection with fixed identity hash slots", flush=True)
        flags = ["-H:+UnlockExperimentalVMOptions", "-H:-OptionalIdentityHashCodes", "-H:-UnlockExperimentalVMOptions"]
        run = subprocess.run([self.tools / "native-image", *self.flags, read, *flags, "-cp", self.paths, "-o", work / "runner", "Runner"],
                             cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        (work / "build.log").write_text(run.stdout, encoding="utf-8")
        if run.returncode == 0 or "Rote target mismatch" not in run.stdout:
            raise RuntimeError(f"Expected a Rote target mismatch with fixed identity hash slots\n{run.stdout}")

    def changed(self, read):
        if "--gc=serial" in self.flags:
            self.reject_incompatible_layout(read)
        # Change the payload layout while retaining the public ABI and every caller JAR.
        updated = MODEL.replace("int payload", "long payload").replace("payload = value", "payload = (1L << 40) + value")
        (self.root / "Model.java").write_text(updated, encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "classes", "Model.java")
        self.jdk("jar", "cf", "model.jar", "-C", "classes", "model")
        (self.root / "model-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, "model.jar")
        self.expect(self.build("changed", read), "reused", changed=True)


if __name__ == "__main__":
    objects["main"](Fixture, __doc__)
