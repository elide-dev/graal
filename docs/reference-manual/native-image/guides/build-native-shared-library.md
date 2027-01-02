---
layout: ni-docs
toc_group: how-to-guides
link_title: Build a Native Shared Library
permalink: /reference-manual/native-image/guides/build-native-shared-library/
---

# Build a Native Shared Library

To build a native shared library, pass the command-line option `--shared` to the `native-image` tool, as follows:
```shell
native-image <class name> --shared
```

To build a native shared library from a JAR file, use the following syntax:
```shell
native-image -jar <jarfile> --shared
```

The resulting native shared library will have the `main()` method of the given Java class as its entrypoint method.

If your library does not include a `main()` method, use the `-o` command-line option to specify the library name, as follows:
```shell
native-image --shared -o <libraryname> <class name>
native-image --shared -jar <jarfile> -o <libraryname>
```

GraalVM makes it easy to use C to call into a native shared library.
There are two primary mechanisms for calling a method (function) embedded in a native shared library: the [Native Image C API](../C-API.md) and the [JNI Invocation API](https://docs.oracle.com/en/java/javase/25/docs/specs/jni/invocation.html).

This guide describes how to use the **Native Image C API**.
It consists of the following steps:
1. Create and compile a Java class library containing at least one entrypoint method.
2. Use the `native-image` tool to create a shared library from the Java class library.
3. Create and compile a C application that calls that entrypoint method in the shared library.

### Tips and Tricks

The shared library must have at least one entrypoint method.
By default, only a method named `main()`, originating from a `public static void main()` method, is identified as an entrypoint and callable from a C application.

To export any other Java method:

* Declare the method as static.
* Annotate the method with `@CEntryPoint` (`org.graalvm.nativeimage.c.function.CEntryPoint`).
* Make one of the method's parameters of type `IsolateThread` or `Isolate`, for example, the first parameter (`org.graalvm.nativeimage.IsolateThread`) in the method below. This parameter provides the current thread's execution context for the call.
* Restrict your parameter and return types to non-object types. These are Java primitive types including pointers, from the `org.graalvm.nativeimage.c.type` package.
* Provide a unique name for the method. If you give two exposed methods the same name, the `native-image` builder will fail with the `duplicate symbol` message. If you do not specify the name in the annotation, you must provide the `-o <libraryName>` option at build time.

Below is an example of the entrypoint method:
```java
@CEntryPoint(name = "function_name")
static int add(IsolateThread thread, int a, int b) {
    return a + b;
}
```

When the `native-image` tool builds a native shared library, it also generates a C header file.
The header file contains declarations for the [Native Image C API](../C-API.md) (which enables you to create isolates and attach threads from C code) as well as declarations for each entrypoint in the shared library.
This is the C header declaration for the example above:
```c
int add(graal_isolatethread_t* thread, int a, int b);
```

A native shared library can have an unlimited number of entrypoints, for example to implement callbacks or APIs.

### Run a Demo

In the following example, you create a small Java class library (containing one class), use `native-image` to create a shared library from the class library, and then create a small C application that uses that shared library.
The C application takes a String as an argument, passes it to the shared library, and prints environment variables that contain the argument.

### Prerequisite
Make sure you have installed a GraalVM JDK.
The easiest way to get started is with [SDKMAN!](https://sdkman.io/jdks#graal).
For other installation options, visit the [Downloads section](https://www.graalvm.org/downloads/).

1. Save the following Java code to a file named _LibEnvMap.java_:
    ```java
    import java.util.Map;
    import org.graalvm.nativeimage.IsolateThread;
    import org.graalvm.nativeimage.c.function.CEntryPoint;
    import org.graalvm.nativeimage.c.type.CCharPointer;
    import org.graalvm.nativeimage.c.type.CTypeConversion;

    public class LibEnvMap {
        //NOTE: this class has no main() method

        @CEntryPoint(name = "filter_env")
        private static int filterEnv(IsolateThread thread, CCharPointer cFilter) {
            String filter = CTypeConversion.toJavaString(cFilter);
            Map<String, String> env = System.getenv();
            int count = 0;
            for (String envName : env.keySet()) {
                if(!envName.contains(filter)) continue;
                System.out.format("%s=%s%n",
                                envName,
                                env.get(envName));
                count++;
            }
            return count;
        }
    }
    ```
    Notice how the method `filterEnv()` is identified as an entrypoint using the `@CEntryPoint` annotation and the method is given a name as a argument to the annotation.

2. Compile the Java code and build a native shared library, as follows:
    ```shell
    javac LibEnvMap.java
    ```
    ```shell
    native-image -o libenvmap --shared
    ```

    It produces the following artifacts:
    ```
    Produced artifacts:
    /demo/graal_isolate.h (header)
    /demo/graal_isolate_dynamic.h (header)
    /demo/libenvmap.dylib (shared_lib)
    /demo/libenvmap.h (header)
    /demo/libenvmap_dynamic.h (header)
    ```

    If you work with C or C++, use these header files directly. For other languages, such as Java, use the function declarations in the headers to set up your foreign call bindings.

3. Create a C application, _main.c_, in the same directory containing the following code:
    ```c
    #include <stdio.h>
    #include <stdlib.h>

    #include "libenvmap.h"

    int main(int argc, char **argv) {
    if (argc != 2) {
        fprintf(stderr, "Usage: %s <filter>\n", argv[0]);
        exit(1);
    }

    graal_isolate_t *isolate = NULL;
    graal_isolatethread_t *thread = NULL;

    if (graal_create_isolate(NULL, &isolate, &thread) != 0) {
        fprintf(stderr, "initialization error\n");
        return 1;
    }

    printf("Number of entries: %d\n", filter_env(thread, argv[1]));

    graal_tear_down_isolate(thread);
    }
    ```

    The statement `#include "libenvmap.h"` loads the native shared library.

4. Compile _main.c_ using the `clang` compiler available on your system:
    ```shell
    clang -I ./ -L ./ -l envmap -Wl,-rpath ./ -o main main.c
    ```
    It creates an executable file `main`.

5. Run the C application by passing a string as an argument. For example:
    ```shell
    ./main USER
    ```
    It correctly prints out the name and value of the matching environment variable(s).

The advantage of using the Native Image C API is that you can determine what your API will look like.
The restriction is that your parameter and return types must be non-object types.
If you want to manage Java objects from C, you should consider [JNI Invocation API](../JNI.md).

## Build a Static Library

Use `--static-lib` to link the same C entry points into a native application at build time.
For example, from the directory containing the compiled classes and _main.c_ above, run these commands on Linux:

```shell
native-image --static-lib -cp . -o libenvmap
cc -I. main.c libenvmap.a -o envmap -ldl -lm -pthread -lrt -lz
./envmap PATH
```

On macOS, use the same Native Image command and link the C application with the Foundation framework.

```shell
cc -I. main.c libenvmap.a -o envmap -ldl -pthread -lz -framework Foundation
```

On Windows, run the following commands in a Visual Studio x64 Native Tools command prompt.

```bat
native-image --static-lib -cp . -o libenvmap
cl /MD /I. main.c libenvmap.lib /Fe:envmap.exe /link /FILEALIGN:4096 /NODEFAULTLIB:LIBCMT advapi32.lib ws2_32.lib secur32.lib iphlpapi.lib userenv.lib mswsock.lib shell32.lib ole32.lib version.lib
```

You can omit the Java main class when you supply the output name with `-o`.
For example, `-o calc` produces _calc.h_ and _libcalc.a_ on Linux and macOS, or _calc.h_ and _libcalc.lib_ on Windows.
The builder preserves an existing `lib` prefix and platform archive suffix.

The archive contains the generated object files and members of the static libraries selected during the build.
The final link belongs to your application.
Supply the system libraries listed in the build output and any additional linker options your application needs.
On Windows, use the MSVC linker with `/FILEALIGN:4096` to align the image heap.
Keep the generated headers for compiling your C code.
You can discard the archive after linking.

The `--static` and `--static-nolibc` options select executable output and cannot be combined with `--static-lib`.
To build a fully static executable directly, see [Build a Statically Linked or Mostly-Statically Linked Native Executable](build-static-and-mostly-static-executable.md).

## Build Both Libraries in One Invocation

Combine `--shared` and `--static-lib` in either order to run analysis and compilation once.
Native Image uses the same position-independent objects and C headers for both libraries.
You can omit the main class when you specify the output name.

```shell
native-image --shared --static-lib -cp . -o engine
```

| Platform | Shared library | Static archive | Import library |
| --- | --- | --- | --- |
| Linux | _engine.so_ | _libengine.a_ | None |
| macOS | _engine.dylib_ | _libengine.a_ | None |
| Windows | _engine.dll_ | _libengine.lib_ | _engine.lib_ |

On Windows, if the two `.lib` names would collide, Native Image appends `.dll.lib` to the requested name for the import library.
For example, `-o libengine` produces _libengine.dll_, _libengine.dll.lib_, and the static archive _libengine.lib_.
Link your application against the archive to run it independently of the shared library.

Both outputs must support the same configuration.
For example, if a JNI dependency needs a shim library, use static JNI linkage or build only the shared library.
The build artifacts manifest lists both outputs under `shared_libraries` and `static_libraries`.

## Build a Reusable Layer With Both Libraries

On Linux, add `--static-lib` to an experimental layer build to create a static archive alongside the shared library.
The builder compiles the layer once and includes both libraries in the _.nil_ file.
Omit `--static-lib` to keep the default shared-only output.

For example, use the following commands with a dependency in _dep.jar_ and an application in _app.jar_.
Replace `example` with the dependency package and `Main` with your main class.

```shell
native-image -H:+UnlockExperimentalVMOptions --static-lib -o libdep \
    -H:LayerCreate=libdep.nil,module=java.base,package=example -cp dep.jar
native-image -H:+UnlockExperimentalVMOptions -H:LayerUse=libdep.nil \
    -H:+LayerStaticLink -o app -cp dep.jar:app.jar Main
```

The second command links the archive from _libdep.nil_ into the executable.
You can distribute the executable without _libdep.so_.
System libraries and other native dependencies can still use dynamic linking.
Omit `-H:+LayerStaticLink` to use the shared library from the same build.
If you use multiple dependency layers, build every layer with `--static-lib` before requesting static linking in the final image.

### Use Truffle in the Application Layer

By default, keep the Truffle Language Implementation Framework, guest languages, and their generated classes in the final application layer.
For just-in-time (JIT) compilation, enable runtime compilation support when you build the dependency layer.
Use the same garbage collector and compiler settings for both builds.
The experimental SimpleLanguage example uses Serial GC, `-H:-SupportCompileInIsolates`, and `-H:-BytecodeInterpreterTailCallThreading`.
See _substratevm/src/native-image-tests/sl-layer/run.sh_ in the source tree for the complete build commands and the required features.
Run the script with `static` to test both link modes against the same dependency layer.

### Experiment With a Truffle Interpreter Layer

On Linux x64, you can share the Truffle interpreter across guest language executables.
This experimental configuration uses three layers and selects guest languages at build time.
It does not support JIT compilation or loading new languages into a running executable.

1. Build a Java base layer with `-H:LayerCreate=libbase.nil,module=java.base`.
2. Add the Truffle API, the Polyglot API, and their dependencies to the class path.
   Build the interpreter with `-H:LayerUse=libbase.nil`, `-H:LayerCreate=libruntime.nil,package=org.graalvm.polyglot,package=com.oracle.truffle.api.source`, and `-H:+LayerTruffleInterpreter`.
   Omit guest languages and the optimizing runtime.
3. For each executable, extend the same class path with the guest language and application classes.
   Use `-H:LayerUse=libruntime.nil` and omit `-H:+LayerTruffleInterpreter`.

Keep the _.nil_ archives for building images.
At run time, make _libbase.so_ and _libruntime.so_ available to both executables.

From the repository root, run `bazelisk test //graal/layers:reuse` to test SimpleLanguage and GraalWasm against a single interpreter archive.
Run `bazelisk test //graal/layers:all --test_output=all` to include the Java control and both application-layer builds.
The test logs report the executable and shared library sizes in bytes.
To include GraalJS, set `GRAALJS_SOURCE` to the root of a compatible GraalJS checkout before running either command.
Use the GraalJS revision listed in _vm/mx.vm/suite.py_.
The launcher builds the selected guest languages from source and pins the layer rules only for these targets.

## Related Documentation

* [Embedding Truffle Languages](https://nirvdrum.com/2022/05/09/truffle-language-embedding.html)-- a blog post by Kevin Menard where he compares both mechanisms for exposing Java methods.
* [Interoperability with Native Code](../InteropWithNativeCode.md)
* [Java Native Interface (JNI) in Native Image](../JNI.md)
* [Native Image C API](../C-API.md)
