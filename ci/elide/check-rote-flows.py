#!/usr/bin/env python3
"""Check replay of library flows against independent application dispatch and JVM results."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent
LIBRARY = """
package lib;
public final class Box {
    public interface Callback { Object apply(Object value); }
    public Object value;
    long level;
    static Object published;
    public Box(Object value, long level) {
        this.value = value;
        this.level = level;
    }
    public static Box allocate(Object value, long level) { return new Box(value, level); }
    public Object invoke(Callback callback) { return callback.apply(value); }
    public static Object dispatch(Callback callback, Object value) { return callback.apply(value); }
    public static Object relay(Object value) { return target(value); }
    public static Object target(Object value) { return value; }
    public Object swap(Object next) {
        Object before = value;
        value = next;
        return before;
    }
    public long publish() { published = value; return level; }
    public static Object published() { return published; }
    public static void fail(RuntimeException e) { throw e; }
}
"""
APP = """
import lib.Box;
public final class Main {
    static class Echo implements Box.Callback {
        public Object apply(Object o) { return o; }
    }
    static class Change implements Box.Callback {
        public Object apply(Object o) {
            if (o == null) throw new IllegalStateException();
            return this;
        }
    }
    public static void main(String[] args) {
        int i = Integer.parseInt(args[0]);
        Box.Callback c = i < 0 ? new Change() : new Echo();
        Box b = Box.allocate(args, (long) i);
        Object v = b.invoke(c);
        if (v != (i < 0 ? c : args) || b.swap(c) != args) throw new AssertionError();
        if (b.publish() != i || Box.published() != c || Box.relay(args) != args) throw new AssertionError();
        try {
            if (Box.dispatch(c, null) != null || i < 0) throw new AssertionError();
        } catch (IllegalStateException e) {
            if (i >= 0) throw e;
        }
        try {
            Box.dispatch(null, v);
            throw new AssertionError();
        } catch (NullPointerException expected) {}
        try {
            Box.fail(new IllegalArgumentException());
            throw new AssertionError();
        } catch (IllegalArgumentException expected) {}
        System.out.println(i + ":" + c.getClass().getSimpleName());
    }
}
"""


def change_flow(pack):
    # Preserve descriptors and digests but name a different dependency in the relay method.
    with zipfile.ZipFile(pack) as archive:
        data = {name: archive.read(name) for name in archive.namelist()}
    manifest = "META-INF/rote/manifest.json"
    name = "META-INF/rote/flows.bin"
    if data[name].count(b"lib/Box.target:") != 1:
        raise AssertionError("Missing symbolic call")
    data[name] = data[name].replace(b"lib/Box.target:", b"lib/Box.absent:")
    info = json.loads(data[manifest])
    info["flows"] = hashlib.sha256(data[name]).hexdigest()
    data[manifest] = json.dumps(info).encode()
    with zipfile.ZipFile(pack, "w") as archive:
        for name, content in data.items():
            archive.writestr(name, content)


def check(sdk, llvm, work):
    tools = sdk / "bin"
    (work / "Box.java").write_text(LIBRARY)
    (work / "Main.java").write_text(APP)
    jar = work / "sample.jar"
    subprocess.run([tools / "javac", "-proc:none", "-d", "classes", "Box.java"], cwd=work, check=True)
    subprocess.run([tools / "jar", "cf", jar, "-C", "classes", "."], cwd=work, check=True)
    subprocess.run([tools / "javac", "-proc:none", "-cp", jar, "-d", "app", "Main.java"], cwd=work, check=True)
    subprocess.run([tools / "java", "-jar", sdk / "lib/svm/rote-javac.jar", jar], check=True)
    runpy.run_path(str(ROOT / "package-rote.py"))["generate"](sdk, llvm, work, [jar], [])
    cp = os.pathsep.join(["app", "sample.jar"])
    seeds = ["-2147483648", "-1", "0", "2147483647"]
    expected = [subprocess.check_output([tools / "java", "-cp", cp, "Main", v], cwd=work) for v in seeds]
    for mode in ["reuse", "warm", "verify", "retained", "changed"]:
        cache = "reuse" if mode in ("warm", "verify") else mode
        args = [tools / "native-image", "-Ob", "--parallelism=6", "-J-XX:ActiveProcessorCount=6", "-J-Xmx6g", "-J-ea", "-J-esa",
                "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true", f"-J-Dsvm.rote.cacheDir={work / cache}",
                "-H:+UnlockExperimentalVMOptions", "-H:NeverInline=lib.Box.*", "-H:-UnlockExperimentalVMOptions"]
        if mode == "verify":
            args.append("-J-Dsvm.graphCache.verify=true")
        elif mode == "retained":
            args.extend(["-H:+UnlockExperimentalVMOptions", "-H:-InlineBeforeAnalysis", "-H:-EscapeAnalysisBeforeAnalysis", "-H:-UnlockExperimentalVMOptions"])
        elif mode == "changed":
            change_flow(work / "sample-rote-methods.jar")
        result = subprocess.run([*args, "-cp", cp, "Main", "probe"], cwd=work, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode:
            raise RuntimeError(result.stdout)
        line, = [s for s in result.stdout.splitlines() if s.startswith("Rote flows ") and "sample.jar " in s]
        print(mode, line, flush=True)
        counts = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", line)}
        local, = [s for s in result.stdout.splitlines() if s.startswith("Rote dependency ") and "sample.jar captured=" in s]
        print(mode, local, flush=True)
        if mode == "reuse" and (not counts["calls"] or "captured=0 " in local):
            raise AssertionError("No captured direct call")
        if mode == "warm" and "skipped=0 " in local:
            raise AssertionError("No warm graph reuse")
        if mode == "retained" and (not counts["calls"] or not counts["allocations"]):
            raise AssertionError("Missing retained allocation or call")
        if counts["rejected"] != int(mode == "changed"):
            raise AssertionError("Incorrect rejection count")
        if mode == "verify":
            if counts["verified"] < 6 or counts["replayed"] or counts["bound"] or "verified=0" in local:
                raise AssertionError("Verification must build fresh graphs")
        elif counts["bound"] < 5 or not counts["replayed"] or not counts["fields"]:
            raise AssertionError("No library flow reuse")
        actual = [subprocess.check_output([work / "probe", v], cwd=work) for v in seeds]
        if actual != expected:
            raise AssertionError(f"Wrong result in {mode}: {actual}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path)
    parser.add_argument("llvm_bin", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        check(args.sdk.resolve(), args.llvm_bin.resolve(), Path(directory))
