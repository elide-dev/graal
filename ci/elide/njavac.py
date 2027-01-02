"""Measure a native Terminus javac build, then exercise its runtime-loaded processor."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from terminus_builder import generator_args
from terminus_javac import check_processor, generate_with_jit, javac_options
from terminus_jdk import copy_without_hotspot


def main(home, image, work, results):
    def run(*cmd, **kwargs):
        return subprocess.run(cmd, cwd=work, text=True, check=True, **kwargs)

    options = javac_options(ristretto=True)
    options.insert(options.index("-H:+UnlockExperimentalVMOptions") + 1, "-H:-UseCompressedReferences")
    # The source JDK ships the SDK beside the JDK modules, outside lib/modules.
    modules = [
        "jvmci/word.jar", "jvmci/collections.jar", "jvmci/nativeimage.jar",
        "svm/builder/espresso_svm.jar", "svm/builder/graal_options.jar", "truffle/truffle-compiler.jar",
    ]
    module_path = os.pathsep.join(str(home / "lib" / jar) for jar in modules)
    # Shenandoah requests huge pages only for the initial heap. This build fills the entire heap during analysis.
    args = generator_args(run, home / "bin/native-image", [
        "-Dorg.graalvm.nativeimage.vmaccess.name=espresso", "--parallelism=16", "-march=haswell",
        "--module-path", module_path, "-J-Xmx64g", "-J-Xms64g", "--color=never", *options,
    ])
    guest = work / "jdk"
    copy_without_hotspot(home, guest)
    shutil.copy(image / "builder", work / "builder")
    if (image / "resources").is_dir():
        shutil.copytree(image / "resources", work / "resources")

    def measure(*cmd, **kwargs):
        # Measure just this child. Driver expansion, staging and processor checks use other processes.
        start = time.monotonic()
        with subprocess.Popen(cmd, cwd=work, **kwargs) as child:
            _, status, usage = os.wait4(child.pid, 0)
            child.returncode = os.waitstatus_to_exitcode(status)
        metrics = dict(wall_seconds=time.monotonic() - start, user_seconds=usage.ru_utime,
                       system_seconds=usage.ru_stime, peak_rss_kib=usage.ru_maxrss,
                       minor_page_faults=usage.ru_minflt, major_page_faults=usage.ru_majflt, exit_code=child.returncode)
        report = json.dumps(metrics, sort_keys=True)
        print("Terminus njavac", report, flush=True)
        (results / "njavac.json").write_text(report + "\n")
        if child.returncode:
            raise subprocess.CalledProcessError(child.returncode, cmd)

    # Override the two placeholder modules in the source JDK only in Espresso.
    upgrade = os.pathsep.join(str(guest / "lib/jvmci" / jar) for jar in ("graal.jar", "graal-management.jar"))
    engine_options = (f"-Dpolyglot.java.Properties.jdk.module.upgrade.path={upgrade}",
                      "-XX:ShenandoahGCHeuristics=static", "-XX:+ShenandoahInitialHeapTHP", "-XX:+PrintGC",
                      # Limit Truffle's competition with the 16 analysis and compilation workers in this process.
                      "-Dpolyglot.engine.Mode=latency", "-Dpolyglot.engine.CompilerThreads=3",
                      # Allow repeatedly invalidated guest methods to collect a fresh profile.
                      "-Dpolyglot.engine.FirstTierMinProgress=65536")
    try:
        generate_with_jit(measure, home, guest, args, work, engine_options=engine_options)
    finally:
        trace = work / "compilations.log"
        if trace.exists():
            shutil.copy(trace, results)
    invocation = work / "processor"
    invocation.mkdir()
    check_processor(home, work / "njavac", invocation, guest, ristretto=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(),
         Path(os.environ["TEST_TMPDIR"]), Path(os.environ["TEST_UNDECLARED_OUTPUTS_DIR"]))
