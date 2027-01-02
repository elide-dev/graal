# Project Terminus

Project Terminus is the effort to make Native Image self-hosted.
The goal is for Native Image to build a native executable of itself, so the resulting `native-image` builder can run without an underlying host JVM such as HotSpot.

The public tracking issue is [Project Terminus: Self-hosting Native Image](https://github.com/oracle/graal/issues/12236).
Reference epic: `GR-66203`.

Related documents:

- [Project Terminus Terminology](terminus-terminology.md)
- [Project Terminus Migration Guide](terminus-migration.md)

## Goals

- Build Native Image as a native executable that does not require a host JVM.
- Preserve compatibility for the public Native Image API in the `org.graalvm.nativeimage` packages of the [GraalVM SDK](https://www.graalvm.org/sdk/javadoc/index.html).
- Strengthen the boundary between code and state used by the image builder and code and state that belongs to the application being built.

## Motivation

Native Image currently runs as a JVM process while it builds a native executable.
The native executable contains ahead-of-time compiled machine code and an image heap derived from objects that exist during image build.

When the builder runs on HotSpot, build-time objects and application objects can share the same JVM heap.
That makes it harder to reason about whether state belongs only to the builder, only to the generated executable, or to both.
For example, application initialization at build time can capture host-specific state that is not valid when the generated executable runs.

Self-hosting Native Image also reduces the dependency on HotSpot as the execution environment for the builder.
That opens the door to running the builder in environments where porting or supporting HotSpot is not desirable.

## Build Time and Run Time

Differentiating and defining the terms "build time" and "run time" is vital for a deep and clear understanding of Terminus.
A detailed [Project Terminus Terminology](terminus-terminology.md) diagram helps separate those terms.

- Build time is the execution of Native Image that processes classes and JAR files to build a native executable.
- Run time is the execution of the generated native executable.

The current implementation historically mixes build-time and run-time state because the builder uses the HotSpot heap as the source heap for image heap construction.
Project Terminus separates those concerns by using technically separate contexts.

## Host and Guest Contexts

Project Terminus introduces separate contexts with separate heaps:

- The host context contains the Native Image builder classes and data structures used to perform ahead-of-time compilation.
- The guest context contains application classes and application initialization state.

The default host context is HotSpot.
On Linux AMD64, Elide also supports an experimental [compiled generator](#check-services-and-resources-on-elide) that hosts the compiler in a native executable.

The target guest context is an Espresso context.
An Espresso-backed guest context lets the host query guest types, methods, fields, constants, and data through JVMCI and related access APIs without loading every application type as a host `Class<?>`.

## Guest Classes

The guest context contains the code and metadata that belongs to the application being built.
That includes:

- Application classes.
- JDK classes referenced by the application.
- Native Image run-time classes needed by the generated executable.

Native Image run-time classes can be reached from features, substitutions, invocation plugins, and other image-building mechanisms.
Under Project Terminus, hosted code should not assume that every guest type has a corresponding host `Class<?>`.

## Reflection and JVMCI

Native Image has historically used a mixture of core reflection and JVMCI to inspect classes, methods, and fields.
Core reflection depends on loading types as `Class<?>` objects through standard class loading.
That is a poor fit for a closed-world image build where application types are owned by the guest context.

Project Terminus moves hosted code toward JVMCI and [`VMAccess`](../../compiler/src/jdk.graal.compiler.vmaccess/src/jdk/graal/compiler/vmaccess/VMAccess.java)-based APIs when it needs to inspect or manipulate guest-owned program elements.
For example:

- Use `ResolvedJavaType` instead of `Class<?>` for guest types.
- Use `ResolvedJavaMethod` instead of `Method` for guest methods.
- Use `ResolvedJavaField` instead of `Field` for guest fields.
- Use `GuestAccess` and `VMAccess` when interacting with the selected guest context.

Class literals can still be useful as refactoring-safe names for known hosted classes.
They should not be used as a general substitute for guest type identity.

For API-level migration guidance, see [Project Terminus Migration Guide](terminus-migration.md).

## Class Loading Boundary

Class loader based isolation is not sufficient for Project Terminus.
Some core JDK classes must be defined by the boot class loader, so ordinary class loader boundaries cannot fully isolate builder state from guest state.
Project Terminus instead relies on a stronger context boundary with separate heaps.

## Feature Execution Model

Native Image supports public external features through the [`Feature`](https://github.com/oracle/graal/blob/master/sdk/src/org.graalvm.nativeimage/src/org/graalvm/nativeimage/hosted/Feature.java) API.
External features use the public Native Image API and can currently rely on core reflection.

Native Image also has internal features through [`InternalFeature`](https://github.com/oracle/graal/blob/master/substratevm/src/com.oracle.svm.core/src/com/oracle/svm/core/feature/InternalFeature.java).
Internal features can use JVMCI and Native Image internals.

Project Terminus requires feature code to respect the host and guest boundary:

- User-facing feature behavior must remain compatible with the public Native Image API.
- Code that works with guest-owned classes, methods, fields, modules, or objects should use guest-aware APIs.
- Internal feature code must be audited so guest build-time work and host build-time work run in the appropriate context.

## Current Design Direction

The current public design direction is:

- Load application classes and Native Image run-time classes into an Espresso context.
- Keep separate copies of JDK classes where necessary, one in the host context and one in the Espresso guest context.
- Run closed-world analysis on Espresso-loaded guest types.
- Avoid assuming that an arbitrary `AnalysisType` can be converted to a `java.lang.Class`.
- Run user features in the guest context while exposing the required host services through interoperation.
- Move hosted code from core reflection to JVMCI, `GuestAccess`, and `VMAccess` for guest-owned state.
- Build the image heap from guest heap data and host-owned image-building data structures without blurring ownership.

## VMAccess

JVMCI does not cover every operation needed to manage a guest context.
Project Terminus also needs APIs for operations such as creating a guest context, invoking guest methods, accessing guest constants, and exposing selected compiler services.

The `VMAccess` API provides this broader contract.
`GuestAccess` is the Native Image entry point that delegates to the configured `VMAccess` implementation.

The host implementation preserves the pre-Terminus style of running against a host JVM and is useful as a transition path.
The Espresso implementation is the target path for a fully isolated guest context.

## Test the Isolated Builder

The experimental Terminus configuration runs the `native-image` builder on HotSpot and uses Espresso for the guest.
The standard configuration continues to use the host VM for both contexts.

From the _substratevm_ directory, build the distribution and run the Terminus gate.

```shell
mx --env terminus build --build-logs=silent --targets=GRAALVM
mx --env terminus gate --tags terminus
```

The gate selects the Espresso implementation of `VMAccess` with `-Dorg.graalvm.nativeimage.vmaccess.name=espresso` and enables assertions in the builder.
It builds a named module from the guest module path and checks its C type information.
The resulting executable verifies that Espresso initialized the application and that the image heap preserves object identity and references.
Two guest class loaders with the same name define copies of the same class.
The executable checks that their types and unnamed modules remain distinct.
It checks that interned strings retain their identity and that equal, non-interned copies stay distinct.
It uses a field handle created at build time to update an annotated field and checks that the builder's JDK exports remain private.
It also looks up several aliases for one type, including an alias that injects a field, and checks that all aliases refer to the same class.
The guest can build an executable that supports continuations even when Espresso itself uses a platform thread for each virtual thread.
A virtual thread checks that the runtime rejects a call to `StackValue.get` while the same operation works on a platform thread.
A platform thread with a small stack triggers `StackOverflowError` twice and checks that it can resume after each error.
The gate also checks that the compiler and guest agree on the thread-local slots used for stack checks and allocation.
It also checks a cached thread management bean and queries the operating system for the available processors.
When image generation ends, the gate checks that a shutdown hook installed by the guest feature ran exactly once.

The application creates proxies from a literal array of interfaces and an empty array initialized at build time.
Native Image infers both registrations from the arguments to `Proxy.newProxyInstance`.
With exact reachability metadata enabled, the application checks that conditional registrations for reflection, proxies, serialization, and module resources take effect only after their trigger class initializes.
A resource bundle loaded by the guest feature must be available in the application module and remain inaccessible through `java.base`.
It looks up a class, constructor, method, and field registered in the module's _reachability-metadata.json_ file.
A call to `RuntimeReflection` during analysis registers the name of a missing class.
The executable distinguishes a missing class from a class with a missing superclass and checks the linkage error for a method with a missing dependency.
It also verifies that deserialization calls the constructor of the non-serializable superclass.

A guest feature registers foreign functions during registration and setup.
At run time, the executable links a downcall and uses it to invoke both a lambda created at build time and a method bound to an application object.
It also invokes a static callback registered through the module's _reachability-metadata.json_ file.
Finally, it uses `Linker.defaultLookup()` to find and call `abs` in the platform C library.
Only the test module receives the requested native access grant.
The executable checks array copies into native memory and shared arena closure.

On Linux AMD64, the gate also builds a shared library from classes compiled without debugging information.
It checks both versions of the generated C headers and links a C program against the library.
The C program creates an isolate, exchanges an object handle with Java, and calls an entry point declared in an application-defined header.
The guest executes the application's `CHeader.Header` callbacks and reads the entry point's type annotations.

The gate then builds and runs a Hello World executable and checks its output against a message supplied at run time.

To try the isolated builder on your own application, use the distribution you built above.
The following command assumes that _classes_ contains a compiled main class named `Main`.

```shell
graalvm=$(mx --env terminus graalvm-home)
"$graalvm/bin/native-image" -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
    -cp classes -o app Main
./app
```

Keep the distribution intact when you move it.
The isolated guest loads runtime bytecodes from _lib/svm/builder/guest/svm-snippets.jar_.

Use `-Dname=value` to make an application property available to user features and classes initialized at build time.
Use `-J-Dname=value` for a property that only the builder JVM should receive.
The isolated guest has its own JVM properties.

Use `-g` to include debugging information for the compiled application.
On Linux AMD64, you can run the GDB test from the _substratevm_ directory with GDB installed.

```shell
mx --env terminus build --build-logs=silent --targets=com.oracle.svm.test.debug
mx --env terminus debuginfotest -Dorg.graalvm.nativeimage.vmaccess.name=espresso
```

Java Flight Recorder (JFR) requires build-time instrumentation of event classes.
Espresso does not support this instrumentation.
Use the standard configuration to profile the builder with JFR or to enable JFR in the executable.
For heap dumps with the isolated guest, specify `--enable-monitoring=heapdump` without enabling JFR.

To test a change to shared code, also build the same application with the default configuration.
See the [migration guide](terminus-migration.md) for guidance on separating guest state from builder state.

### Use the Isolated Builder in Elide 25.7

The Linux AMD64 Elide Community Edition archive includes the Espresso provider in _lib/svm/builder/espresso_.
The `native-image` launcher adds these modules to the builder module path when you select Espresso.
The application does not need them on its module path.
Keep the separate _lib/svm/builder/guest/svm-snippets.jar_ file in place.

For a Cosmopolitan executable, add `--libc=cosmo` to the isolated build command and use the Elide toolchain with its Cosmopolitan add-on.
The default address space reservation is 1 GiB.
You can override it at build time with a nonzero value such as `-R:ReservedAddressSpaceSize=536870912`.

To check a local archive, set `ELIDE_TOOLCHAIN_HOME` and run the following command from the repository root.

```shell
ci/elide/check-terminus.sh /path/to/graalvm-ce-linux-amd64.tar.gz
```

The test verifies that Espresso initialized the application before running the glibc and Cosmopolitan executables.
On Linux AMD64, the test also builds glibc executables with `--gc=shenandoah` in `generational` and `adaptive-svm` modes.
It verifies the embedded image heap reference slots and checks that objects stored in those slots survive garbage collection.
The Cosmopolitan builds exercise the default and overridden address space reservations.

### Check Services and Resources on Elide

The isolated builder discovers application services from _META-INF/services_ on the class path and from `provides` declarations on the module path.
Excluding a provider with `-H:ServiceLoaderFeatureExcludeServiceProviders` keeps the other providers for the same service available.
The exclusion also applies when a resource glob includes the original service file.
Use [reachability metadata](../../docs/reference-manual/native-image/ReachabilityMetadata.md#resources) to include resources whose names you compute at run time.

To embed a custom trust store, pass `-Djavax.net.ssl.trustStore=/path/to/store` to `native-image`.
Espresso reads the store during image generation.
You can select a different store at run time by passing the property to the executable.

The builder reads security properties and Java Cryptography Extension (JCE) providers from the application VM.
It uses the guest JDK to verify providers, including providers you select with `-H:AdditionalSecurityProviders`.
You can inspect the verification results in the security services report with `-H:+TraceSecurityServices`.

On Linux AMD64, set `JAVA_HOME` to the Elide 25.7 Community Edition JDK built with the Terminus configuration.
Run these checks from the repository root to compare the compiled generator with the JVM-hosted builder.

```shell
python3 ci/elide/check-terminus-builder.py --without-hotspot --trust --foreign --libraries "$JAVA_HOME"
python3 ci/elide/check-terminus-builder.py --hosted --trust --foreign --libraries "$JAVA_HOME"
```

The first check uses the full JDK to compile the test inputs, bootstrap the generator, and obtain the driver arguments.
It runs the compiled generator against a temporary copy of the JDK that omits _bin/java_, _bin/javac_, and _lib/server_.
The generator uses Espresso in interpreter mode, the Serial garbage collector, and the native C toolchain.
The installed `native-image` launcher keeps its usual behavior.
The second check runs the generator on HotSpot with the same Espresso guest configuration.

Each check removes the input JARs and build-time trust store before running the executables.
The checks cover service discovery, resource ordering across JARs, named module resources, properties and class-based resource bundles, and SunJCE lookup.
The class path application checks one trusted issuer in the embedded store and two in the run-time override.

### Check Native Libraries and Foreign Calls on Elide

Use `--libraries` to build the same C entry points with `--static-lib`, `--shared`, and both options together.
The check compiles a C client against the generated headers and links it separately with each library.
The client creates an isolate, calls the exported functions, and tears down the isolate.
For the static library, a guest feature registers a built-in JNI method in `beforeAnalysis`.
The client supplies a hidden implementation at link time, so the call can succeed only if the builder receives the symbol name before analysis.

Use `--foreign` to test the Foreign Function and Memory API.
The test calls the C library, invokes Java callbacks from worker threads, and checks that closing a shared arena prevents further access.
It compares the results of interface calls, reflective calls, and native callbacks.

To include the pinned Myna loader test, run the full check from the _substratevm_ directory.

```shell
mx --env terminus terminus-builder
```

Use `--hosted` to run the same checks with the JVM-hosted generator.
The Myna test loads a shared library and checks dynamic calls, variadic arguments, and `errno` capture.
A worker thread uses a Myna call site to invoke a Java callback through an FFM upcall stub in a shared arena.
The test also checks that the build-time package export requested by the generated bindings stays private at run time.

The compiled generator and the application must use the same `RelativeCodePointers` setting.
The checks enable relative code pointers for both.
The generator computes method offsets after it assigns the application code layout.
C entry points and foreign call stubs still use absolute addresses.

### Check Open-World Dispatch on Elide

Use the dispatch check to test the open hub layout independently of run-time class loading.
It compiles two implementations of an interface and checks virtual calls, interface calls, exact types, and multidimensional interface arrays.

```shell
python3 ci/elide/check-terminus-builder.py --hosted --open-world "$JAVA_HOME"
python3 ci/elide/check-terminus-builder.py --without-hotspot --open-world "$JAVA_HOME"
```

The application and compiled generator must agree on the type world, hub layout, and class loader settings.
The open-world test links 128 FFM upcall slots into the generator because the isolate teardown listener can reach the upcall table.
The application keeps its own upcall configuration.
The compiled generator and the application must also agree on `-H:RuntimeClassLoading`.
The open-world dispatch check leaves this option disabled.

### Build and Measure the Native Builder with Bazel

On Linux AMD64, run these commands from the repository root with GCC and the zlib development headers installed.
The bootstrap and benchmark run on the machine that invokes Bazel.
Use a dedicated machine with 16 CPUs and enough memory for the 64 GiB generator heap and native allocations.

```shell
unset MX_ALT_OUTPUT_ROOT
bazelisk test @graal//ci/elide:terminus_test
bazelisk build --config=download @graal//ci/elide:terminus_builder
bazelisk test --nocache_test_results --test_output=streamed @graal//ci/elide:njavac
```

If you use remote execution, you can keep JAR and JDK assembly on the bootstrap machine by passing `--strategy=MxJar=local --strategy=MxArchiveLayout=local --strategy=SvmAssembly=local --strategy=TerminusHome=local` to both the build and the benchmark.

The first build uses the JDK-based Native Image driver to compile the builder with `-O3`, compressed references, and Truffle compilation.
The builder uses Shenandoah in [`adaptive-svm` mode](../../docs/reference-manual/native-image/MemoryManagement.md#limiting-the-active-heap) with an image heap reference map.
Ristretto runs in the generated compiler.
Bazel keeps the executable and its resources together.
Repeat the last command to measure another run with the same builder.

The driver expands the command line before measurement.
The timed process uses the native builder and a copy of the JDK without the Java launchers and HotSpot.
The benchmark starts the builder with a 2 GiB heap, an 8 GiB active heap target, and a 16 GiB maximum.
It requests [image heap page filtering](../../docs/reference-manual/native-image/MemoryManagement.md#filtering-image-heap-pages-on-linux) and waits 30 seconds before trimming idle regions to avoid collections during short gaps between build phases.
Scheduled stop-the-world collections appear as `Pause Adaptive GC` in the builder log.
Earlier collector builds reported these as `Pause Degenerated GC (Outside of Cycle)` even when allocation succeeded.
The builder uses Truffle latency mode with three compiler threads to limit first-tier compilation work and skip second-tier compilation during image generation.
The builder compiles `njavac` with `-Ob`, Serial GC, run-time class loading, and Ristretto.
The test records elapsed time, user and system CPU time, peak resident memory, and minor and major page faults in _njavac.json_ in the Bazel test outputs.
It also saves the Truffle compilation trace.
After measurement, the test uses the full JDK to package an annotation processor, checks that the generated compiler discovers it and installs Ristretto code, and runs the compiled client.

### Check Run-Time Class Loading with Native `javac` on Elide

Use a native `javac` executable to test Crema. By default, the generated executable runs with just-in-time (JIT) compilation disabled.
All checks use the same compiler modules and preservation options.
The image preserves `java.lang.invoke` for the processor's string concatenation and `java.nio.file` for its file lookups.
The reference check uses the shared VM, and the hosted check runs the builder on HotSpot with an isolated Espresso guest.
The `--without-hotspot` check uses the full JDK to bootstrap a native generator and expand the driver arguments.
It then runs the generator with a JDK copy that omits _bin/java_, _bin/javac_, and _lib/server_.
Both the generator and the compiler use `-H:+RuntimeClassLoading`, which enables guest JVMCI.

The `javac` check enables Truffle compilation in the native generator's Espresso context by default.
Use `--no-builder-jit` with `--without-hotspot` to interpret guest Java code.
With the JIT enabled, the check requires a completed Truffle compilation of a guest `java.lang` method.
Truffle can stop compiling a call target that repeatedly deoptimizes and continue executing it in the interpreter.
The check reports these bailouts and fails on other compilation failures.
The generator uses the same runtime plugin filter as Ristretto to keep bootstrap analysis objects out of the executable.
It creates a separate plugin registry for the application.
When compiling code for the running VM, the backend uses the generator's static fields, offsets, and register layout.
When compiling the application, it uses the target image's layout.
The generator's JIT keeps the CPU features selected at bootstrap.
Enabling additional host features would change the architecture that some compiler queries use when selecting application intrinsics.
This restriction applies only to the native generator.

Use `--ristretto` to request runtime compilation in the generated `javac`.
This option is independent of `--builder-jit`.
The processor computes the value used in the generated source by calling `probe.Generate.next(int)` 42 times.
The check uses blocking compilation, sets the invocation threshold to 10, and requires a code installation record for that method.
It then runs the compiled client to verify the result.

The reference build verifies Ristretto code installation in the shared VM.
The native generator and its application must agree on `GraalJITCompileAtRuntime`.
The isolated checks disable inlining of AOT methods into runtime-compiled code because Crema builds interpreter metadata in the guest.
They do not support requests to preserve AOT method bodies for Ristretto.

During analysis, the builder selects the methods and fields to include for each reachable type.
The guest creates the interpreter metadata using its own class mirrors and symbols.
The builder maps analysis types, methods, and fields to guest objects through `JavaConstant` handles.
`DynamicHubInitializer` publishes the guest type on the hub companion and asks the image heap scanner to revisit the companion field and declared methods.
The builder tracks each compiled entry point separately so that the image writer can resolve its address or code offset.
Before compilation, the builder supplies the dispatch table layout and the guest prepares calling conventions for its interpreter methods.
The guest shares unresolved types and method signatures within a single image build.
After analysis, the isolated builder publishes the application's boot layer in the guest.
The generator keeps its own boot layer so that classes it defines during compilation see the same `java.base` module as `Object`.
The guest takes its initial system properties from the target image configuration.
It computes lazy values such as `user.dir` when the executable runs.

```shell
python3 ci/elide/terminus_javac.py --reference "$JAVA_HOME"
python3 ci/elide/terminus_javac.py --reference --ristretto "$JAVA_HOME"
python3 ci/elide/terminus_javac.py --hosted "$JAVA_HOME"
python3 ci/elide/terminus_javac.py --without-hotspot "$JAVA_HOME"
python3 ci/elide/terminus_javac.py --without-hotspot --no-builder-jit "$JAVA_HOME"
```

After image generation, the check compiles an annotation processor and packages its service descriptor in a new JAR.
It runs the native compiler with the stripped JDK from a separate working directory to check relative processor and output paths.
The compiler must discover the processor on the processor path.
The processor resolves its JAR from the working directory and generates a source file required by the client.
The processor checks that its `java.compiler` module is the one in the runtime boot layer and that the layer excludes Espresso's build-time VM access module.
The full JDK runs the compiled client without the processor JAR.

#### Test Truffle Compilation in the Application

The Truffle runtime in the builder executes Espresso during image generation.
The Truffle runtime in the generated executable compiles the application’s call targets.
You can test these independently.

Run the same compilation probe with the shared builder, the hosted builder with an isolated application VM, and the native builder.

```shell
python3 ci/elide/check-terminus-truffle.py "$JAVA_HOME" --guest-jit --reference
python3 ci/elide/check-terminus-truffle.py "$JAVA_HOME" --guest-jit
python3 ci/elide/check-terminus-truffle.py "$JAVA_HOME" --guest-jit --native-builder
```

The probe checks that the executable uses `SubstrateTruffleRuntime`.
It tests `CompilerDirectives.inCompiledCode()` inside a root node and checks the results for two inputs.
The second input produces a boxed value outside the default `Integer` cache.
A negative input transfers execution to the interpreter and invalidates the compiled code.
The probe then requires the same call target to compile again.
A successful run prints `Truffle compiled, deoptimized and recompiled`.
The probe disables Ristretto and separate compilation isolates.
Omit `--guest-jit` to test the interpreter.
Use `--language-processor` with the path to _truffle-dsl-processor.jar_ to test registration and evaluation of a language in interpreter mode.

The isolated compiler path is experimental.
The builder prepares graphs and resolves methods against the application’s analysis universe.
The application VM creates the compiler and its runtime metadata.
It uses an entry point with an `Object[]` argument for compiled call targets.
Typed entry adapters and auxiliary engine caches remain outside this path.

#### Ristretto in an Isolated Application VM

Use the following commands to exercise the experimental Ristretto path in an isolated application VM.

```shell
python3 ci/elide/terminus_javac.py --hosted --ristretto "$JAVA_HOME"
python3 ci/elide/terminus_javac.py --without-hotspot --ristretto "$JAVA_HOME"
```

Use `NATIVE_IMAGE_OPTIONS` to control the heap for both bootstrap and native image generation.
The native generator honors `-J-Xms`, `-J-Xmx`, and `-J-Xmn`.
For example, `NATIVE_IMAGE_OPTIONS="-J-Xmx24g -J-Xms8g -J-Xmn4g"` sets a 24 GiB heap limit and a 4 GiB young generation limit.
These options leave the runtime heap settings of the generated `javac` unchanged.

The application VM owns its `RuntimeCompilationSupport` singleton.
On AMD64 with the Serial or Epsilon garbage collector, `GuestRuntimeConfiguration` creates the compiler providers and backends in that VM.
The builder specifies the order of the optimization phases selected by the features.
The guest assembles the first-tier and top-tier optimization suites and the low-level intermediate representation (LIR) suites using its own compiler classes.
Compiler substitutions route diagnostic output through the Native Image log so that the application heap does not retain the JVMCI runtime used during the build.

In a shared VM, `GraalGraphObjectReplacer` replaces analysis objects as the builder scans the image heap.
In an isolated VM, `GuestCompilerMetadata` keeps JVMCI handles to the application's types, methods, and fields.
The builder uses these handles to supply field locations and method dispatch information after compilation and code offsets after heap layout.

The native generator can produce `njavac` with Ristretto enabled and the processor can generate and compile the client.
The client can also succeed when the compiler falls back to interpretation.
The check therefore prints compiler exceptions and requires a `[Ristretto CodeMap]` entry for `probe.Generate.next(int)`.
On Linux AMD64, the native generator has passed this check with the Serial garbage collector and a target JDK without HotSpot.
The test uses the reference JDK to compile the processor JAR and to run the generated client.
The native `njavac` executable loads the processor and compiles the client.

The application VM reconstructs the snippet object table, delayed invocation plugins, and foreign calls from the builder’s graph data.
The builder selects lowering rules for stack overflow checks, safepoints, method lookup, calls, bytecode exceptions, boxing, allocation, and type checks.
The application VM binds those rules to its own methods, field locations, and snippet receivers.
The type checks use the hub layout selected for the application.
The Serial garbage collector supplies its write barriers when it uses a remembered set.
Ristretto registers a lowering rule for on-stack replacement (OSR) so a running interpreter loop can enter compiled code.
The compiler preserves the indices in the encoded graphs while resolving the referenced objects in the application VM.
An unsupported graph value stops image generation and reports its type.

### Check Ristretto Code Installation on Elide

Use the HotSpot-hosted CE builder to check the compiler code shared by Truffle and Ristretto on Linux AMD64.
This separate check builds a launcher with Ristretto enabled, then compiles a new module and loads it with Crema at run time.
With strict runtime Java option parsing enabled, a startup hook in the application VM resolves modules on the runtime module path.
The check requires the payload class to belong to the new module in the boot layer.
It verifies the result of the computation and requires installed code for `probe.Payload.compute(int)`, the constructor, and `sum()`.
The loop in `run()` executes in one invocation.
The check requires an OSR installation for the loop with a nonnegative bytecode index.

```shell
bash ci/elide/check-terminus-ristretto.sh "$JAVA_HOME"
```

Add `--isolated` before the JDK path to run the same code installation check with Espresso as the application VM.
The isolated check uses the same shared arena, foreign function, and relative code pointer options as the annotation processor check.

### Record a Heap-Blob Profile on Elide

Elide can record which [compressed heap blobs](../../docs/reference-manual/native-image/BuildOutput.md#glossary-compressed-heap-blobs) the executable reads.
The isolated builder creates the recorder and its shutdown hook in the guest.
Run the program with a representative workload and let it exit normally so that it writes the profile.

```shell
"$graalvm/bin/native-image" -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
    -H:+UnlockExperimentalVMOptions -H:+HeapBlobProfiling -H:-UnlockExperimentalVMOptions \
    -cp classes -o app Main
./app -XX:RecordHeapBlobProfile=reads.profile
"$graalvm/bin/native-image" -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
    -H:+UnlockExperimentalVMOptions -H:HeapBlobProfile=reads.profile -H:-UnlockExperimentalVMOptions \
    -cp classes -o app Main
```

Use the same classes and compression settings for both builds.
The second build leaves matching resources and metadata uncompressed to avoid decompression on startup.

## POSIX Library Loading with Myna

Both the standard and isolated configurations use [Myna](https://github.com/elide-dev/myna) to generate the POSIX dynamic loader bindings.
The declarations are in [PosixLoader.seam](../src/com.oracle.svm.guest.staging.core.posix/bindings/PosixLoader.seam) and [GlibcLoader.seam](../src/com.oracle.svm.guest.staging.core.posix/bindings/GlibcLoader.seam).
Change these declarations when updating the bindings.
The `SVM_MYNA` entry in _mx.substratevm/suite.py_ pins the generator to a Git commit and a SHA-512 digest.
During the GraalVM build, `mx` compiles the generator and packages the POSIX Java bindings and C context directives in _lib/svm/svm-guest-staging.jar_.
On Elide, [CosmoLoader.seam](../src/com.oracle.svm.core.posix/bindings/CosmoLoader.seam) also generates the five Cosmopolitan bindings in _lib/svm/builder/svm.jar_.
These bindings use the host loader and its calling convention trampoline when you build with `--libc=cosmo`.
Both the Myna binding for `cosmo_dlopen` and `JVM_LoadLibrary` use [CosmoDlfcn.c](../src/com.oracle.svm.native.jvm.posix/src/CosmoDlfcn.c).
On Linux the first load can change the address the kernel uses to signal thread termination.
This entry point restores that address so a thread waiting in `pthread_join` can finish even when the first load fails.
The installed distribution works without a Myna checkout or the generator.

The `Dlfcn` API keeps the platform constants and structure layout from `dlfcn.h`.
Its generated calls use full native transitions because loader operations can take locks and invoke library constructors.
The bootstrap lookup `Dlfcn.NoTransitions.dlsym` is reserved for uninterruptible code that runs before Java thread state is available.

### Test the Loader and Foreign Calls

On Linux AMD64 with glibc, run the following commands from the _substratevm_ directory after building the distribution.

```shell
mx --env terminus terminus-myna
mx --env terminus terminus-myna --host
```

The first command uses the isolated guest.
The second uses the default configuration.
Both use the same pinned generator and fixtures as the GraalVM build.

To run selected tests, list their names after the command, for example `mx --env terminus terminus-myna posix loader`.

- `posix` tests the installed loader bindings for `dlopen`, `dlclose`, `dlsym`, `dlerror`, `dladdr`, `dlmopen`, and `dlinfo`. It checks lookup errors and opens the same library in a separate glibc namespace. It also verifies the native transitions for the Cosmopolitan bindings.
- `loader` uses dynamic calls to `dlopen`, `dlsym`, and `dlclose`. It checks variadic calls, arguments passed on the stack, and preservation of `errno`.
- `binding` tests library lifetime and borrowed buffers with shared and confined arenas.
- `generic` exercises callbacks from native threads and checks that the executable omits unused receiver-bound stubs.
- `callbacks` tests receiver-bound callbacks and the JNI binding.

The tests require a C compiler and the usual Native Image build tools.
The callback tests also use `ar` and `nm`.
The `binding` test compiles a Rust fixture with a `rustc` version that supports the 2024 edition.
Each test runs a JVM reference program and checks the native executable.
The image build fails the test if the generated feature uses the deprecated registration API.

### Test the Cosmopolitan Loader on Elide

On Linux AMD64, use the Elide toolchain with the Cosmopolitan add-on and the matching static JDK archives.
Set `ELIDE_TOOLCHAIN_HOME` to the toolchain root and `COSMO_STATIC_JDK_LIBS` to the directory containing the archives.
Run these commands from the _substratevm_ directory.

```shell
export PATH="$ELIDE_TOOLCHAIN_HOME/libexec/cosmocc/bin:$PATH"
export MULTITARGET=linux-amd64-glibc,linux-amd64-cosmo
mx --env terminus build --build-logs=silent --targets=GRAALVM
graalvm=$(mx --env terminus graalvm-home)
../ci/elide/check-cosmo.sh "$graalvm"
../ci/elide/check-cosmo.sh "$graalvm" -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
    -H:+UnlockExperimentalVMOptions -H:+RunMainInNewThread -H:-UnlockExperimentalVMOptions
```

The probe first tries an invalid library, then loads a JNI library and calls an exported method.
It also exercises clocks, socket selectors, and garbage collection.
The second command runs the application's main method on a new thread to check that the launcher can join it.
