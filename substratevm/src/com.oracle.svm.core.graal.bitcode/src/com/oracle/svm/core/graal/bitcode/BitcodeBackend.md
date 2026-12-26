# Bitcode Backend for Native Image

The bitcode backend compiles a native executable through LLVM, like the [LLVM backend](../../../../../../../../com.oracle.svm.core.graal.llvm/src/com/oracle/svm/core/graal/llvm/LLVMBackend.md).
It uses LLVM's C API in the image builder to generate bitcode, link modules, optimize them, and emit machine code.
The builder still uses external tools to combine object files and strip stack maps.

The backend reaches LLVM through `libLLVM-C`, a shared library that exports LLVM's C API.
The Java binding for it (`dev.elide.toolchain.llvm.LLVMFFM`) uses the Foreign Function and Memory API.
Both come from [elide-toolchain](https://github.com/elide-dev/toolchain): the library ships in the toolchain's Linux bundles, and the binding is a release asset of the toolchain.

## Usage

Install the matching LLVM backend add-on in your GraalVM home.
Set `TOOLCHAIN` to your elide-toolchain directory and select the bitcode backend when building your application.

```shell
native-image "-J-Dllvm.bin.dir=$TOOLCHAIN/bin" --tool:bitcode-backend -cp . Hello
```

The bitcode backend uses the LLVM backend's _svm-llvm.jar_ for lowering, stack maps, and exception handling.
It does not load the bytedeco bindings.
Your application uses the normal Native Image output format.
The object cache and `libLLVM-C` are build-time inputs and add no companion library to the executable.

## Requirements

* Use elide-toolchain with LLVM 23 or later, including `llvm-config` and `llvm-objcopy`.
* On Linux, the builder loads _lib/libLLVM-C.so_ and uses `ld.lld` to combine object files.
  The in-process backend supports AMD64 and AArch64.
* The experimental macOS AArch64 path requires _lib/libLLVM-C.dylib_, `llvm-mc`, and Apple's linker with relocatable output support.
  Supply a compatible library with `-H:BitcodeLLVMLibrary=<path>` if your toolchain lacks the dynamic library.
  The add-on uses the shared LLVM backend code on this platform and omits the original bytedeco backend.
* With `-H:-BitcodeInProcessLLVM`, provide `llvm-link`, `opt`, and `llc` as well.
* Windows AMD64 supports the experimental [scalar path with runtime class loading](#runtime-class-loading-and-compilation).
  Supply `llc.exe` from LLVM 23 or later.
  The full bitcode backend remains disabled on Windows pending native exception handling and runtime validation.

## Reusing Machine Code

The LLVM object cache is disabled by default.
Pass `-J-Dsvm.llvmCache=true` to enable it for one build.
When enabled, the in-process backend looks for reusable relocatable objects in _lib/svm/rote/llvm-v1_ under the GraalVM home, then in the local build cache.
It writes new entries to _graalvm/native-image/llvm-v1_ under `XDG_CACHE_HOME`, which defaults to _~/.cache_.
You can select a different cache root with `-J-Dsvm.rote.cacheDir=<directory>`.
Use a private directory that only trusted builders can write to.
The builder never loads cached machine code from application dependencies.

The cache matches the ordered bitcode bytes of every method in a batch.
It also checks the target triple, resolved processor features, runtime feature checks, LLVM version, pass pipeline, code generation options, and exact backend library and JAR contents.
A missing entry or a checksum mismatch causes the builder to recompile that batch.
These checks detect accidental corruption.
They do not authenticate a writable cache.
On every hit the builder reads the object's stack maps, reconstructs reference maps with the current build's debug information, resolves symbols, and performs the usual final link.

Use `-J-Dsvm.llvmCache.trace=true` to report batch counts, total hits, hits from the SDK, and the number of methods reused.
Use `-J-Dsvm.llvmCache=false` to disable both reading and writing LLVM objects.
The external tools path bypasses the object cache.

### Seeding a Distribution

Run _ci/elide/check-bitcode-cache.py_ from the repository root with `SDK` pointing to a writable, staged GraalVM home with the add-on installed.
The following commands install two optimization profiles side by side.

```shell
python3 ci/elide/check-bitcode-cache.py --sdk "$SDK" --llvm-bin "$TOOLCHAIN/bin" --install -O b
python3 ci/elide/check-bitcode-cache.py --sdk "$SDK" --llvm-bin "$TOOLCHAIN/bin" --install -O 2
```

The check builds a small Java application, installs its cache entries, and builds a modified application with an empty local cache and a different worker count.
It verifies partial reuse and runs both executables in separate directories to test exception handling and garbage collection.
Omit `--install` to test local reuse without changing the SDK.

## How a Build Works

The bitcode backend emits one bitcode module per method and groups the modules in method layout order.
It assigns each statepoint a stable method identifier and an ordinal within that method.
The in-process default uses method symbols to choose batch boundaries so adding a method usually changes only nearby batches.
On a cache miss the builder writes each input module, then links, optimizes, and compiles the batch in a single LLVM context.
The pass pipeline and code generator options are the same ones the LLVM backend passes to `opt` and `llc`.
Batches compile in parallel, each in its own LLVM context.

The two `llc` options that are not LLVM library options are expressed in the IR before code generation:
* `--frame-pointer=all` becomes the `frame-pointer` function attribute.
* `--trap-unreachable` becomes a call to `llvm.trap` before each `unreachable` instruction.

The compiled batches are then linked into `llvm.o`, as with the LLVM backend.

## Options

* `-H:BitcodeLLVMLibrary=<path>` selects the platform's `libLLVM-C` shared library.
  The default location is the _lib_ directory next to `llvm.bin.dir`.
* `-H:+BitcodeInProcessLLVM` enables in-process compilation by default.
  `-H:-BitcodeInProcessLLVM` runs the toolchain's `llvm-link`, `opt`, and `llc`.

These LLVM backend options also apply to the bitcode backend:
* `-H:LLVMOptimizationPipeline=<passes>`: an LLVM pass pipeline that runs before statepoints are inserted. It is unsafe for most pipelines, because LLVM may turn GC pointers into integers before the GC can see them.
* `-H:LLVMLateOptimizationPipeline=<passes>`: an LLVM pass pipeline that runs after statepoints are inserted. The bitcode backend defaults to `default<O2>`; `-H:LLVMLateOptimizationPipeline=` (empty) runs no late pipeline.
* `-H:LLVMMaxFunctionsPerBatch=`, `-H:DumpLLVMStackMap=`, `-H:IncludeLLVMDebugInfo=` and `-H:CustomLD=`: see the [LLVM backend](../../../../../../../../com.oracle.svm.core.graal.llvm/src/com/oracle/svm/core/graal/llvm/LLVMBackend.md).

## Limitations

* `-H:+UseLLVMDataSection` is not supported.
* With `--gc=shenandoah`, the bitcode generator uses uninterruptible barrier calls for strong and non-strong loads, SATB, reference CAS and generational card marking.
  The separate `--tool:llvm-backend` lacks these barriers.
  Run `ci/elide/check-bitcode-shenandoah.py` against a distribution with the bitcode add-on to exercise evacuation, compressed and wide references, and generational mode.
* The Foreign Function and Memory API is not supported in the built image, as with the LLVM backend.
* In-process, an LLVM fatal error (for example, a pass that fails verification) ends the image build with LLVM's error message, instead of failing one tool run. Use `-H:-BitcodeInProcessLLVM` to reproduce such a failure with the command-line tools.

## Runtime Class Loading and Compilation

Crema uses a hybrid path when you combine `--tool:bitcode-backend` with `-H:+RuntimeClassLoading`.
Add `-H:+GraalJITCompileAtRuntime` for Ristretto runtime compilation.

```shell
native-image -J-Dllvm.bin.dir=<toolchain>/bin -H:+UnlockExperimentalVMOptions \
  --tool:bitcode-backend -H:+RuntimeClassLoading -H:+GraalJITCompileAtRuntime \
  -H:-UnlockExperimentalVMOptions -cp . Hello
```

Graal's low-level intermediate representation (LIR) backend owns the stack frames, Java calling convention, interpreter stubs, safepoints, exception handling and runtime compilation.
This preserves the stack slot needed for deoptimization.
The hosted compiler asks LLVM's `llc` for register-only code after Graal has optimized and inlined the application.
This experimental path handles selected integer calculations in static methods with one to three arguments and a single return.
The arguments and result must all be `int` or all be `long`.
Unsupported expressions and LLVM output that needs a spill, branch, relocation, or additional register use ordinary Graal code generation.
The builder reports the number of selected expressions.
Use `-J-Dsvm.bitcode.traceScalar=true` to list the methods.

On Linux and macOS, supply `llvm-config` and `llc` from the same LLVM 23 or later toolchain.
On Windows AMD64, the builder queries `llc.exe --version` directly.
The scalar compiler reserves an unused first LLVM argument in RCX to line up the next three registers with Java's RDX, R8 and R9.
It rejects code that depends on the unused argument or changes another general-purpose register besides RAX.
The hybrid path uses the normal Native Image code cache.
The full bitcode backend's in-process library options and relocatable object cache do not apply to this path.
The executable needs no LLVM library at run time.

From the Graal repository root, run the integration test with an SDK containing the bitcode tool.

```shell
python3 ci/elide/check-bitcode-runtime.py <graalvm-home> --llvm-bin <toolchain>/bin
```

The test checks the selected LLVM method, loads a class from bytes outside the image class path, verifies that Ristretto installed compiled code for it, and compares the result with the JVM.
It exercises calls with stack arguments and exceptions crossing the call boundary.
Use `--cross-abi-only` to check mappings and rejection of unsupported instructions with a local `llc` that targets x86-64 and AArch64.
That check runs without building a native executable, so use the integration test on each target before relying on it.
