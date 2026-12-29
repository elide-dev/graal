---
layout: ni-docs
toc_group: how-to-guides
link_title: Build a Statically Linked or Mostly-Statically Linked Native Executable
permalink: /reference-manual/native-image/guides/build-static-executables/
redirect_from: /reference-manual/native-image/StaticImages/
---

# Build a Statically Linked or Mostly-Statically Linked Native Executable

GraalVM Native Image by default builds dynamically linked binaries: at build time it first loads your application classes and interfaces, and then hooks them together in a process of dynamic linking.

However, you can create a statically linked or mostly-statically linked native executable, depending on your needs.

**A static native executable** is a statically linked binary that you can use without any additional library dependencies.
A static native executable is easy to distribute and deploy on a slim or distroless container (a scratch container).
You can create a static native executable by statically linking it against [musl-libc](https://musl.libc.org/), a lightweight, fast and simple `libc` implementation.
Statically linking against `glibc` is not supported and will trigger an error at build time.

**A mostly-static native executable** is a binary that links all the shared libraries on which the native executable relies (`zlib`, JDK-shared static libraries) except the standard C library, `libc`. This is an alternative option to statically linking everything. Also, depending on the user's code, it may link `libstdc+` and `libgcc`.
This approach is useful for deployment on a distroless container image.

This guide shows how you can take advantage of Native Image linking options including fully dynamic, fully static, and mostly-static (except `libc`) to generate an executable ideal for your deployment scenario.

## Prerequisites and Preparation

- Linux x64 operating system
- GraalVM distribution for Java 17 or higher
- A 64-bit `musl` toolchain, `make`, and `configure`
- The latest `zlib` library

The easiest way to install GraalVM is with [SDKMAN!](https://sdkman.io/jdks#graal).
For other installation options, visit the [Downloads section](https://www.graalvm.org/downloads/).

To create statically linked applications with Native Image, you need a `musl` toolchain that includes the `zlib` library.
Download the recommended musl toolchain: [musl-toolchain-1.2.5-oracle-00001-linux-amd64.tar.gz](https://gds.oracle.com/download/bfs/archive/musl-toolchain-1.2.5-oracle-00001-linux-amd64.tar.gz).

Download the archive, extract it, and add the toolchain's `bin` directory to your system path:
```shell
curl -SLO https://gds.oracle.com/download/bfs/archive/musl-toolchain-1.2.5-oracle-00001-linux-amd64.tar.gz
tar xzf musl-toolchain-1.2.5-oracle-00001-linux-amd64.tar.gz
export PATH="$(pwd)/musl-toolchain/bin:$PATH"
```

With the requirements set up, create the demo.

## Build a Static Native Executable

1. Save the following source code in a file named _EnvMap.java_:
    ```java
    import java.util.Map;

    public class EnvMap {
        public static void main (String[] args) {
            var filter = args.length > 0 ? args[0] : "";
            Map<String, String> env = System.getenv();
            for (String envName : env.keySet()) {
                if(envName.contains(filter)) {
                    System.out.format("%s=%s%n",
                                    envName,
                                    env.get(envName));
                }
            }
        }
    }
    ```
    This application iterates over your environment variables and prints out the ones that contain the `String` of characters passed as a command line argument.

2. Compile the application:
    ```shell
    javac EnvMap.java
    ```

3. Build a static native executable by running this command:
    ```shell
    native-image --static --libc=musl EnvMap
    ```
    This produces a native executable with statically linked system libraries.
    Run it with `./envmap`.

    You can confirm the application is fully statically linked using the `ldd` command:
    ```shell
    ldd envmap
    ```
    The output should be "not a dynamic executable".

## Build a Cosmopolitan Native Executable (Experimental)

The Elide build supports Cosmopolitan 5.1.0 on Linux x64.
This target uses headless JDK static libraries and produces a single-architecture Actually Portable Executable (APE).
This build omits the desktop modules and does not implement Linux `epoll`, `eventfd`, `inotify`, or multicast socket operations.
By default, `Selector.open()` uses the JDK's `poll` implementation on this target.
Native Image preserves providers selected at build time through the `java.nio.channels.spi.SelectorProvider` system property or a service configuration.
Use the Elide toolchain 2026.12.5 with its Cosmo add-on.
Set `ELIDE_TOOLCHAIN_HOME` to the installed toolchain.
If you have the Elide Linux x64 distribution with Cosmo support, you can skip the source build.
Set `GRAALVM_HOME` to the extracted distribution and put the add-on's compiler on your path.

```shell
export PATH="$ELIDE_TOOLCHAIN_HOME/libexec/cosmocc/bin:$PATH"
```

Use the _EnvMap.java_ example above.
The `--libc=cosmo` option selects static linking automatically.
The builder appends `.com` to the output name unless it already ends in `.com` or `.exe`.
The companion _.com.dbg_ file contains ELF debugging information.
You can run the executable through the supplied loader on systems that do not execute APE files directly.

```shell
"$GRAALVM_HOME/bin/javac" EnvMap.java
"$GRAALVM_HOME/bin/native-image" --libc=cosmo -march=compatibility EnvMap
ape-x86_64.elf ./envmap.com PATH
```

The default collector is Serial GC.
Add `--gc=shenandoah` to select Shenandoah when the distribution includes the Cosmo collector archives.
Truffle JIT compilation keeps compiler and deoptimization data in the executable because the APE linker places separate ELF sections in the debug file.

On Linux, `System.load` uses `cosmo_dlopen` for host shared libraries.
The first load requires a host `cc` on `PATH` and a writable temporary directory to prepare the host loader.
A host library must resolve its dependencies independently of the statically linked executable.
Truffle NFI can call host functions and pass callbacks.
Native Image prepares each Cosmo callback in its own writable mapping, then switches the mapping to read-only and executable before exposing it to the host.
The host C library maintains its own `errno`.
Applications that use this feature depend on the host libraries they load.

### Package a Cosmopolitan Executable with Quarkus

For a Quarkus 3.33.5.1 Maven project on Linux x64, set `JAVA_HOME` to the GraalVM distribution and put the Cosmo add-on on your path as shown above.
Use the following options for the portable build only.

```shell
export JAVA_HOME="$GRAALVM_HOME"
export PATH="$JAVA_HOME/bin:$PATH"
mvn -B -DskipTests -Dquarkus.native.enabled=true \
    -Dquarkus.native.container-build=false \
    -Dquarkus.native.graalvm-home="$JAVA_HOME" \
    -Dquarkus.native.additional-build-args=--libc=cosmo,-march=compatibility \
    -Dquarkus.package.runner-suffix=-runner.com \
    -Dquarkus.native.debug.enabled=true package
```

The runner suffix makes Maven look for the same _.com_ file that Native Image produces.
Enabling debug information prevents Quarkus from running the Linux `objcopy --strip-debug` command on the APE file.
Allow additional build time and disk space for the separate _.com.dbg_ file.
Deploy the _target/\*-runner.com_ executable alone.
For example, if the project name is `simple` and the version is `1`, run `ape-x86_64.elf ./target/simple-1-runner.com`.

### Build Native Image with Cosmopolitan Support from Source

If you build GraalVM from source, use the matching LabsJDK 25.7, the full JDK source tree with the Cosmo patches, and the matching collector source tree named _substratevm-gcs_ next to _graal_.
Set `JAVA_HOME` to the boot JDK, `JDK_SRC` to the full JDK source tree, and `BUILD_DIR` to an absolute path outside the source trees.
Use a separate build directory for each toolchain.
Run these commands from the root of _graal_.

```shell
export PATH="$ELIDE_TOOLCHAIN_HOME/libexec/cosmocc/bin:$PATH"
export COSMO_STATIC_JDK_LIBS="$BUILD_DIR/jdk-archives"
export MX_ALT_OUTPUT_ROOT="$BUILD_DIR/mx"
"$JDK_SRC/make/scripts/build-cosmo-static-libs.sh" \
    "$JAVA_HOME" "$ELIDE_TOOLCHAIN_HOME" "$BUILD_DIR/jdk" "$COSMO_STATIC_JDK_LIBS"
export COMPONENTS=cmp,gvm,ni,nic,nil,sdkni,svm,svmt,svmsl,tflc,tflsm,svmgc
export NATIVE_IMAGES=false
cd vm
mx --env ni-ce --dynamicimports=substratevm-gcs build --build-logs=silent
export GRAALVM_HOME="$(mx --env ni-ce --dynamicimports=substratevm-gcs graalvm-home)"
cd ..
```

To check the build, run both probes from the root of _graal_.
Repeat without `--gc=shenandoah` to check Serial GC.

```shell
ci/elide/check-cosmo.sh "$GRAALVM_HOME" --gc=shenandoah
ci/elide/check-cosmo-jit.sh "$GRAALVM_HOME" --gc=shenandoah
```

## Build a Mostly-Static Native Executable

With GraalVM Native Image you can build a mostly-static native executable that statically links everything except `libc`.
Statically linking all your libraries except `libc` ensures your application has all the libraries it needs to run on any Linux `libc`-based distribution.

To build a mostly-static native executable, use this command:
```shell
native-image --static-nolibc [other arguments] <Class>
```

To build a mostly-static native executable for the above `EnvMap` demo, run:
```shell
native-image --static-nolibc EnvMap
```

This produces a native executable that statically links all involved libraries (including JDK-shared static libraries) except for `libc`.
This includes `zlib`.
Also, depending on the user's code, it may link `libstdc+` and `libgcc`.
One way to check what dynamic libraries your application depends on is to run `ldd` with the native executable, for example, `ldd envmap`.

### Frequently Asked Questions

#### When should I use a static or mostly-static native executable?

A mostly-static native executable statically links its native libraries except the standard C library (`libc`), specifically `glibc`.
Use it when you deploy to a `glibc`-based Linux distribution or distroless container image and want to avoid dependencies on additional shared libraries.
Examples of `glibc`-based environments include Debian, Ubuntu, Red Hat Enterprise Linux, Oracle Linux, Fedora, Amazon Linux, and SUSE Linux Enterprise.
A distroless container image based on Debian is also a `glibc`-based environment.

A fully static native executable uses `musl` and can run without library dependencies, including in a `scratch` container image.
Use a fully static executable when you need that deployment flexibility.
Alpine Linux uses `musl` instead of `glibc`.

#### What is the recommended base container image for deploying a static or mostly-static native executable?

A fully static native executable gives you the most flexibility to choose a base container image&mdash;it can even run on a `scratch` image.
A mostly-static native executable requires a container image that provides `libc`, specifically `glibc`, but has no additional requirements.
In both cases, choosing the base container image generally depends on your native executable's specific requirements.

### Related Documentation

* [Tiny Java Containers](https://github.com/graalvm/graalvm-demos/tree/master/native-image/tiny-java-containers) demo shows how a simple Java application and a simple web server can be compiled to produce very small Docker container images using various lightweight base images.
* [From JIT to Native: Efficient Java Containers with GraalVM and Spring Boot](https://github.com/graalvm/workshops/tree/main/native-image/spring-boot-webserver) workshop demonstrates how to build efficient, size-optimized native applications, and deploy them in various containers.
