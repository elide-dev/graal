#!/usr/bin/env python3
"""Check the bitcode barrier paths using concurrent mutators and a small Shenandoah heap."""

import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile


SOURCE = """import java.util.concurrent.atomic.AtomicReference;
import java.lang.ref.PhantomReference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
public class Evacuate {
    static Object[] roots = new Object[4096];
    static AtomicReference<Object> atomic = new AtomicReference<>();
    static volatile Object live;
    static volatile boolean done;
    static volatile int scanned;

    static final class Element {
        final int id;
        final byte[] body;
        Element(int i) { id = i; body = new byte[1024]; body[0] = (byte)i; }
        void verify(int index) {
            if ((id & 4095) != index || (byte)id != body[0]) throw new AssertionError(id);
        }
    }

    public static void main(String[] args) throws Exception {
        Object base = new Object();
        live = base;
        WeakReference<Object> weak = new WeakReference<>(base);
        PhantomReference<Object> phantom = new PhantomReference<>(base, new ReferenceQueue<>());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            int i = 0;
            while (!done) {
                int slot = ++i & 4095;
                Object element = roots[slot];
                if (element != null) ((Element)element).verify(slot);
                scanned = i;
            }
        });
        reader.setUncaughtExceptionHandler((thread, error) -> failure.set(error));
        reader.setDaemon(true);
        reader.start();
        for (int i = 0; i < 350000; i++) {
            Element e = new Element(i);
            roots[i & 4095] = e;
            Object old = atomic.get();
            if (!atomic.compareAndSet(old, e) || atomic.getAndSet(null) != e) throw new AssertionError("atomic");
            if ((i & 65535) == 0) System.gc();
            if (!phantom.refersTo(base) || weak.get() != base || live != base) throw new AssertionError("reference");
        }
        done = true;
        reader.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        if (scanned == 0) throw new AssertionError();
        for (int i = 0; i < roots.length; i++) ((Element)roots[i]).verify(i);
        System.out.println("evacuation passed");
    }
}
"""


def check(sdk, llvm_bin, root, profile, flags):
    builder = sdk / "bin/native-image"
    subprocess.run([builder, "--tool:bitcode-backend", f"-J-Dllvm.bin.dir={llvm_bin}",
                    f"-J-Dsvm.rote.cacheDir={root / 'cache'}", "--gc=shenandoah", "-Ob",
                    "--parallelism=2", "-J-XX:ActiveProcessorCount=2",
                    "-H:+UnlockExperimentalVMOptions", *flags, "-H:-UnlockExperimentalVMOptions",
                    "-cp", ".", "-o", profile, "Evacuate"], check=True, cwd=root)
    isolated = root / ("run-" + profile)
    isolated.mkdir()
    binary = isolated / profile
    shutil.copy2(root / profile, binary)
    result = subprocess.run([binary, "-Xmx48m", "-XX:+PrintGC"], cwd=isolated, timeout=120,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    if result.returncode or any(text not in result.stdout for text in ("Using Shenandoah", "evacuation passed", "Concurrent evacuation")):
        print(result.stdout, flush=True)
        raise RuntimeError(f"Missing successful Shenandoah evacuation with {profile}")
    print(f"Verified {profile} with {result.stdout.count('Concurrent evacuation')} evacuations", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--llvm-bin", type=Path, required=True)
    args = parser.parse_args()
    home = args.sdk.resolve(strict=True)
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        (work / "Evacuate.java").write_text(SOURCE)
        subprocess.run([home / "bin/javac", "Evacuate.java"], cwd=work, check=True)
        for name, flags in (("normal", []), ("generational", ["-H:ShenandoahGCMode=generational"]),
                            ("wide", ["-H:-UseCompressedReferences"])):
            check(home, args.llvm_bin.resolve(strict=True), work, name, flags)


if __name__ == "__main__":
    main()
