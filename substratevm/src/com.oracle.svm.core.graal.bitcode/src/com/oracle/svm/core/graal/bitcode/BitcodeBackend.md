# Bitcode Backend for Native Image

The bitcode backend compiles a native executable through LLVM, like the [LLVM backend](../../../../../../../../com.oracle.svm.core.graal.llvm/src/com/oracle/svm/core/graal/llvm/LLVMBackend.md).
It generates the same bitcode, but it uses LLVM's C API in the image builder instead of the bytedeco LLVM bindings, and it can link, optimize and compile without LLVM's command-line tools.

The backend reaches LLVM through `libLLVM-C`, a shared library that exports LLVM's C API.
The Java binding for it (`dev.elide.toolchain.llvm.LLVMFFM`) uses the Foreign Function and Memory API.
Both come from [elide-toolchain](https://github.com/elide-dev/toolchain): the library ships in the toolchain's Linux bundles, and the binding is a release asset of the toolchain.

## Usage

Pass `--tool:bitcode-backend` to `native-image` and point the builder at the toolchain's `bin` directory:
```shell
native-image -J-Dllvm.bin.dir=<toolchain>/bin --tool:bitcode-backend -cp . Hello
```

The bitcode backend builds on the LLVM backend's code, so a GraalVM distribution that has the bitcode backend also has the LLVM backend (`--tool:llvm-backend`).
The two backends are independent at build time: the bitcode backend never loads the bytedeco bindings.

## Requirements

* Linux on AMD64. The AArch64 target is set up but not yet tested.
* elide-toolchain with LLVM 23 or later. The builder loads `lib/libLLVM-C.so` next to the toolchain's `bin` directory.
* With `-H:-BitcodeInProcessLLVM`, the toolchain's `llvm-link`, `opt` and `llc`. The in-process default does not need them.
* `ld.lld` for the final link of the compiled batches, as with the LLVM backend.

## How a Build Works

Like the LLVM backend, the bitcode backend emits one bitcode module per method (`f0.bc`, `f1.bc`, etc.) and compiles them in batches.
With the default `-H:+BitcodeInProcessLLVM`, each batch is linked, optimized and compiled to an object file (`b0.o`, `b1.o`, etc.) in one LLVM context in the image builder, without intermediate bitcode files.
The pass pipeline and code generator options are the same ones the LLVM backend passes to `opt` and `llc`.
Batches compile in parallel, each in its own LLVM context.

The two `llc` options that are not LLVM library options are expressed in the IR before code generation:
* `--frame-pointer=all` becomes the `frame-pointer` function attribute.
* `--trap-unreachable` becomes a call to `llvm.trap` before each `unreachable` instruction.

The compiled batches are then linked into `llvm.o`, as with the LLVM backend.

## Options

* `-H:BitcodeLLVMLibrary=<path>`: the `libLLVM-C` shared library to load. Defaults to `lib/libLLVM-C.so` next to `llvm.bin.dir`.
* `-H:+BitcodeInProcessLLVM` (default): link, optimize and compile batches in-process. `-H:-BitcodeInProcessLLVM` runs the toolchain's `llvm-link`, `opt` and `llc` instead.

These LLVM backend options also apply to the bitcode backend:
* `-H:LLVMOptimizationPipeline=<passes>`: an LLVM pass pipeline that runs before statepoints are inserted. It is unsafe for most pipelines, because LLVM may turn GC pointers into integers before the GC can see them.
* `-H:LLVMLateOptimizationPipeline=<passes>`: an LLVM pass pipeline that runs after statepoints are inserted. The bitcode backend defaults to `default<O2>`; `-H:LLVMLateOptimizationPipeline=` (empty) runs no late pipeline.
* `-H:LLVMMaxFunctionsPerBatch=`, `-H:DumpLLVMStackMap=`, `-H:IncludeLLVMDebugInfo=` and `-H:CustomLD=`: see the [LLVM backend](../../../../../../../../com.oracle.svm.core.graal.llvm/src/com/oracle/svm/core/graal/llvm/LLVMBackend.md).

## Limitations

* `-H:+UseLLVMDataSection` is not supported.
* The Shenandoah garbage collector (`--gc=shenandoah`) is not supported, as with the LLVM backend: its barriers are LIR operations.
* The Foreign Function and Memory API is not supported in the built image, as with the LLVM backend.
* In-process, an LLVM fatal error (for example, a pass that fails verification) ends the image build with LLVM's error message, instead of failing one tool run. Use `-H:-BitcodeInProcessLLVM` to reproduce such a failure with the command-line tools.
