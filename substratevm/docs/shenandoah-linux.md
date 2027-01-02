# Building Shenandoah on Linux

This development branch integrates Shenandoah with Native Image on Linux/AMD64 and Linux/AArch64.
Generational Shenandoah uses the same native library as the other Shenandoah modes, but requires different barriers in the generated executable.
Select the mode at build time with `-H:ShenandoahGCMode=generational`.
The default mode is `satb`.

## Prerequisites

Use a Linux environment matching your target architecture, with Python 3, Git, a C++ compiler, GNU Make, Ninja, and zlib development headers installed.
Use the `mx` version specified by _common.json_ or a compatible newer version.
Fetch the branch's Labs JDK from the GraalVM repository root:

```shell
mx -p substratevm -y fetch-jdk --jdk-id labsjdk-ce-latest
```

Set `JAVA_HOME` to the path printed by that command.
The companion _labs-openjdk_ checkout contains reduced HotSpot GC sources, not the JDK used to run the build.

Keep the two repositories as siblings:

```text
workspace/
  graal/          # simonis/GR-70306-upstream
  labs-openjdk/   # simonis/GR-77360-GenShen
```

## Build Native Image and the GC Libraries

From _graal/substratevm_, run:

```shell
mx --dynamicimports substratevm-gcs --components=ni,nju,svmgc -c 4 build --build-logs=silent
```

The dynamic import discovers the `substratevm-gcs` suite in the sibling checkout.
The `svmgc` component includes the native GC libraries in the resulting distribution.
The `nju` component supplies native unit test support.
Run build and checkstyle commands sequentially in this workspace.

For a standalone C++ compilation check, run this command from _labs-openjdk_:

```shell
mx -c 4 build --build-logs=silent --dependencies hotspot
```

By default, this builds product static libraries for G1 and Shenandoah, with compressed and uncompressed references.
The current build uses `mx` and Ninja; the older Makefile instructions do not apply.
Custom targets include `build_genshen_debug_ur_so` and `build_genshen_product_ur_a`, selected through `SVM_GC_TARGETS`.
Leave that variable unset for the distribution build above so all required product libraries are available.

## Build an Executable

Compile your application with the selected JDK, then run this command from _graal/substratevm_:

```shell
mx --dynamicimports substratevm-gcs --components=ni,nju,svmgc native-image \
  --gc=shenandoah -H:+UnlockExperimentalVMOptions \
  -H:ShenandoahGCMode=generational -H:-UnlockExperimentalVMOptions \
  -cp /absolute/path/to/classes -o /absolute/path/to/application Main
```

Replace the class path, output path, and main class with your application's values.
Use the same dynamic imports and components for build and execution commands so `mx` selects the same distribution.
The packaged product libraries are static archives, so this configuration does not require `LD_LIBRARY_PATH`.

## Test Truffle Runtime Compilation

After building the Truffle test projects, run the following command from _graal/substratevm_ with the same dynamic imports and components used for your distribution:

```shell
mx shenandoah-truffle-test -H:CLibraryPath=/absolute/path/to/native-gc-libraries
```

The test builds a Shenandoah executable, runs a SimpleLanguage guest with synchronous compilation, and verifies that guest code was compiled.
It also executes compiled functions across forced collections to check runtime code roots.
Use companion collector libraries that include runtime code registration, relocation, and unloading support; older libraries contain unimplemented entry points for these operations.
On AMD64, it also verifies that enabling `MemoryMaskingAndFencing` is rejected without changing the option value.
Shenandoah does not support this mitigation or isolated compilation.
The test command disables isolated compilation and the unimplemented Shenandoah performance counters explicitly.

## Test Runtime Class Loading

Build with matching native collector interface version `250700` and enable `-H:+RuntimeClassLoading`.
Use `-H:MaxMetaspaceSize=<size>m` to bound the permanent metadata reservation.
Garbage collection scans outgoing metadata references, but does not unload classes.

Run these targeted tests from _graal/substratevm_ using the same dynamic imports and components as your build:

```shell
mx shenandoah-metaspace-test
mx shenandoah-ristretto-test
mx shenandoah-code-roots-test
```

The tests cover concurrent class definition, metadata allocation and exhaustion, runtime compilation, and compiled code roots under collection.
The existing `shenandoah-truffle-test` command also checks Truffle compilation and option validation.

To exercise runtime-loaded methods on parked virtual threads with `adaptive-svm`, enable both continuation options and lazy deoptimization.

```shell
mx shenandoah-ristretto-test -H:+UnlockExperimentalVMOptions \
  -H:ShenandoahGCMode=adaptive-svm -H:+LazyDeoptimization \
  -H:+VMContinuationsWithRuntimeCompilation -H:+VMContinuations -H:-UnlockExperimentalVMOptions
```

The test parks eight virtual threads inside a callback from the runtime-loaded method.
A ninth virtual thread must finish on the single carrier before the test requests garbage collection.
After the parked threads resume, the test checks each marker's value and identity.
Explicitly enabling `VMContinuations` makes the image build fail if the configuration cannot unmount virtual threads.

## Current Limitations

- On Linux/AMD64, disabling compressed references with `-H:-UseCompressedReferences` can trigger an existing JNI trampoline startup failure, also reproducible with serial GC.
  Use the default compressed-reference configuration.

- The native GC supports one isolate per process.
- Runtime class loading requires matching Java and native collector interface version `250700`.
  Metaspace is bounded and permanent; class unloading is not supported.

- Shenandoah performance counters are not implemented.
  If you include JVMStat monitoring, disable those counters with `-XX:-UsePerfData` at run time.

Build the Java sources and native collector libraries from matching revisions.
The 25.7 interface version alone does not check that a library includes the experimental `adaptive-svm` entry points.
For Bazel builds, set `RULES_MX_SUITE_LABS_OPENJDK` to the Labs OpenJDK checkout at the revision pinned by `LABS_OPENJDK_REF` in the Elide release workflow.
