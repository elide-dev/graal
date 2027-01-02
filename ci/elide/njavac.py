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
    unlock = options.index("-H:+UnlockExperimentalVMOptions") + 1
    options[unlock:unlock] = ["-H:-UseCompressedReferences", "-H:+ReportExceptionStackTraces"]
    trace_footprint = os.getenv("TERMINUS_TRACE_FOOTPRINT")
    if trace_footprint == "phases":
        # Per-phase counters allocate substantially. Keep them out of the task-only measurement.
        options.insert(unlock, "-H:MemUseTrackers=")
    # The source JDK ships the SDK beside the JDK modules, outside lib/modules.
    modules = [
        "jvmci/word.jar", "jvmci/collections.jar",
        "svm/builder/espresso_svm.jar", "svm/builder/graal_options.jar", "truffle/truffle-compiler.jar",
    ]
    # Keep the support JARs private to the isolated VM. Let Shenandoah grow with demand.
    args = generator_args(run, home / "bin/native-image", [
        "-Dorg.graalvm.nativeimage.vmaccess.name=espresso", "--parallelism=16", "-march=haswell",
        # The SDK contributes C type annotations and must be scanned as an image module.
        "--module-path", str(home / "lib/jvmci/nativeimage.jar"),
        "-J-Xmx16g", "-J-Xms2g", "--color=never", *options,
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
    support = os.pathsep.join(str(guest / "lib" / jar) for jar in modules)
    engine_options = (f"-Dpolyglot.java.Properties.jdk.module.upgrade.path={upgrade}",
                      f"-Dsvm.modulesupport.guestSupportPath={support}", "-XX:+PrintGC",
                      # Reuse low regions. Leave room above the active target for unusually
                      # large live sets without fixing the committed heap at its maximum.
                      "-XX:ShenandoahActiveHeapTarget=8g", "-XX:+ShenandoahPreferLowRegions",
                      # Avoid tracing the live heap to trim memory during short gaps between build phases.
                      "-XX:ShenandoahUncommitDelay=30000", "-XX:+ShenandoahImageHeapPageFilter",
                      "-Dsvm.diagnostics.traceHostedSuites=true",
                      # Limit Truffle's competition with the 16 analysis and compilation workers in this process.
                      "-Dpolyglot.engine.Mode=latency", "-Dpolyglot.engine.CompilerThreads=3",
                      # Allow repeatedly invalidated guest methods to collect a fresh profile.
                      "-Dpolyglot.engine.FirstTierMinProgress=65536")
    if trace_footprint in ("1", "phases"):
        engine_options += ("-XX:+VerboseGC", "-Dsvm.diagnostics.traceCompilationFootprint=true")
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
