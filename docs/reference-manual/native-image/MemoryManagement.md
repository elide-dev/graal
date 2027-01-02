---
layout: docs
toc_group: optimizations-and-performance
link_title: Memory Management
permalink: /reference-manual/native-image/optimizations-and-performance/MemoryManagement/
redirect_from: /reference-manual/native-image/MemoryManagement/
---

# Memory Management

A native image, when being executed, does not run on the Java HotSpot VM but on the runtime system provided with GraalVM.
That runtime includes all necessary components, and one of them is the memory management.

Java objects that a native image allocates at run time reside in the area called "the Java heap".
The Java heap is created when the native image starts up, and may increase or decrease in size while the native image runs.
When the heap becomes full, a garbage collection is triggered to reclaim memory of objects that are no longer used.

For managing the Java heap, Native Image provides different garbage collector (GC) implementations:
* The **Serial GC** is the default GC in GraalVM Native Image.
It is optimized for low memory footprint and small Java heap sizes.
* The **G1 GC** is a multithreaded GC that is optimized to reduce stop-the-world pauses and therefore improve latency, while achieving high throughput.
To enable it, pass the option `--gc=G1` to the `native-image` builder.
Currently, G1 Garbage Collector can be used with Native Image on the Linux AMD64 and AArch64 architectures. (Not available in GraalVM Community Edition.)
* The Elide distribution includes the **Shenandoah GC** on Linux and macOS.
To enable it, pass `--gc=shenandoah` to the `native-image` builder.
* The **Epsilon GC** (available with GraalVM 21.2 or later) is a no-op garbage collector that does not do any garbage collection and therefore never frees any allocated memory.
The primary use case for this GC are very short running applications that only allocate a small amount of memory.
To enable the Epsilon GC, specify the option `--gc=epsilon` at image build time.

## Performance Considerations

The primary metrics for garbage collection are throughput, latency, and footprint:
* *Throughput* is the percentage of total time not spent in garbage collection considered over long periods of time.
* *Latency* is the responsiveness of an application.
Garbage collection pauses negatively affect the responsiveness.
* *Footprint* is the working set of a process, measured in pages and cache lines.

Choosing settings for the Java heap is always a trade-off between these metrics.
For example, a very large young generation may maximize throughput, but does so at the expense of footprint and latency.
Young generation pauses can be minimized by using a small young generation at the expense of throughput.

By default, Native Image automatically determines values for the Java heap settings that are listed below.
The exact values may depend on the system configuration and the used GC.

* The *maximum Java heap size* defines the upper limit for the size of the whole Java heap.
If the Java heap is full and the GC is unable reclaim sufficient memory for a Java object allocation, the allocation will fail with the `OutOfMemoryError`.
Note: The maximum heap size is only the upper limit for the Java heap and not necessarily the upper limit for the total amount of consumed memory, as Native Image places some data such as thread stacks, just-in-time compiled code (for Truffle runtime compilation), and internal data structures in memory that is separate from the Java heap.
* The *minimum Java heap size* defines how much memory the GC may always assume as reserved for the Java heap, no matter how little of that memory is actually used.
* The *young generation size* determines the amount of Java memory that can be allocated without triggering a garbage collection.

## Serial Garbage Collector

The *Serial GC* is optimized for low footprint and small Java heap sizes.
If no other GC is specified, the Serial GC will be used implicitly as the default on GraalVM.
It is also possible to explicitly enable the Serial GC by passing the option `--gc=serial` to the native image builder.

```shell
# Build a native image that uses the serial GC with default settings
native-image --gc=serial HelloWorld
```

### Overview

The Serial GC is a single-threaded collector that pauses all application threads throughout its collections.
It divides the Java heap into a young and an old generation.
The collector allocates and reclaims memory in chunks.
Most chunks are the same size; large arrays get their own chunks.
Those chunks are the GC-internal unit for memory allocation and memory reclamation.

The young generation contains recently created objects and is divided into the _eden_ and _survivor_ regions.
New objects are allocated in the eden region, and when this region is full, a young collection is triggered.
Young collections copy objects that are still in use to survivor regions, reclaiming memory in their original region.
After enough collections, surviving objects enter the old generation.
The collection policy triggers full collections to reclaim unused objects in both the young and old generations.
A full collection assigns all chunks of the young generation to the old generation, individually marks those objects that are still in use, and compacts the marked objects in-place.
In chunks that contain pinned objects, both young and full collections mark surviving objects and sweep the remaining memory, without compaction.
Typically, a young collection is much faster than a full collection, however doing full collections is important for keeping the memory footprint low.
The default `Adaptive2` policy adjusts generation sizes and promotion age to balance throughput and memory use.

If no maximum Java heap size is specified, a native image that uses the Serial GC will set its maximum Java heap size to 80% of the physical memory size.
For example, on a machine with 4GB of RAM, the maximum Java heap size will be set to 3.2GB.
If the same image is executed on a machine that has 32GB of RAM, the maximum Java heap size will be set to 25.6GB.
Note that this is just the maximum value.
Depending on the application, the amount of actually used Java heap memory can be much lower.
To override this default behavior, either specify a value for `-XX:MaximumHeapSizePercent` or explicitly set the maximum [Java heap size](#java-heap-size).

### Performance Tuning

For tuning the GC performance and the memory footprint, the following options can be used:
* `-XX:MaximumHeapSizePercent` - the percentage of the physical memory size that is used as the maximum Java heap size if the maximum Java heap size is not specified otherwise.
* `-XX:MaximumYoungGenerationSizePercent` - the maximum size of the young generation as a percentage of the maximum Java heap size.
* `-XX:MaxHeapFree` (since GraalVM 21.3) - maximum total size (in bytes) of free memory chunks that remain reserved for allocations after a collection and are therefore not returned to the operating system.
* `-H:AlignedHeapChunkSize` (can only be specified at image build time) - the size of a heap chunk in bytes.
* `-H:MaxSurvivorSpaces` (since GraalVM 21.1, can only be specified at image build time) - the number of survivor spaces that are used for the young generation, that is, the maximum age at which an object will be promoted to the old generation.
With a value of 0, objects that survive a young collection are directly promoted to the old generation.
* `-H:LargeArrayThreshold` (can only be specified at image build time) - the size at or above which an array will be allocated in its own heap chunk.
Arrays that are considered as large are more expensive to allocate but they are never copied by the GC, which can reduce the GC overhead.

```shell
# Build and execute a native image that uses a maximum heap size of 25% of the physical memory
native-image --gc=serial -R:MaximumHeapSizePercent=25 HelloWorld
./helloworld

# Execute the native image from above but increase the maximum heap size to 75% of the physical memory
./helloworld -XX:MaximumHeapSizePercent=75
```

## G1 Garbage Collector

Oracle GraalVM also provides the Garbage-First (G1) garbage collector, which is based on the G1 GC from the Java HotSpot VM.
Currently, G1 Garbage Collector can be used with Native Image on the Linux AMD64 and AArch64 architectures. (Not available in GraalVM Community Edition.)

To enable it, pass the option `--gc=G1` to the `native-image` builder.
```shell
# Build a native image that uses the G1 GC with default settings
native-image --gc=G1 HelloWorld
```

Note: In GraalVM 20.0, 20.1, and 20.2, the G1 GC was called low-latency GC and could be enabled via the experimental option `-H:+UseLowLatencyGC`.

### Overview

G1 is a generational, incremental, parallel, mostly concurrent, stop-the-world, and evacuating GC.
It aims to provide the best balance between latency and throughput.

Some operations are always performed in stop-the-world pauses to improve throughput.
Other operations that would take more time with the application stopped, such as whole-heap operations like global marking, are performed in parallel and concurrently with the application.
The G1 GC tries to meet set pause-time targets with high probability over a longer time.
However, there is no absolute certainty for a given pause.

G1 partitions the heap into a set of equally sized heap regions, each a contiguous range of virtual memory.
A region is the GC-internal unit for memory allocation and memory reclamation.
At any given time, each of these regions can be empty, or assigned to a particular generation.

If no maximum Java heap size is specified, a native image that uses the G1 GC will set its maximum Java heap size to 25% of the physical memory size.
For example, on a machine with 4GB of RAM, the maximum Java heap size will be set to 1GB.
If the same image is executed on a machine that has 32GB of RAM, the maximum Java heap size will be set to 8GB.
To override this default behavior, either specify a value for `-XX:MaxRAMPercentage` or explicitly set the maximum [Java heap size](#java-heap-size).

### Performance Tuning

The G1 GC is an adaptive garbage collector with defaults that enable it to work efficiently without modification.
However, it can be tuned to the performance needs of a particular application.
Here is a small subset of the options that can be specified when doing performance tuning:

* `-H:G1HeapRegionSize` (can only be specified at image build time) - the size of a G1 region.
* `-XX:MaxRAMPercentage` - the percentage of the physical memory size that is used as the maximum heap size if the maximum heap size is not specified otherwise.
* `-XX:MaxGCPauseMillis` - the goal for the maximum pause time.
* `-XX:ParallelGCThreads` - the maximum number of threads used for parallel work during garbage collection pauses.
* `-XX:ConcGCThreads` - the maximum number of threads used for concurrent work.
* `-XX:InitiatingHeapOccupancyPercent` - the Java heap occupancy threshold that triggers a marking cycle.
* `-XX:G1HeapWastePercent` - the allowed unreclaimed space in the collection set candidates. G1 stops the space-reclamation phase if the free space in the collection set candidates is lower than that.

```shell
# Build and execute a native image that uses the G1 GC with a region size of 2MB and a maximum pause time goal of 100ms
native-image --gc=G1 -H:G1HeapRegionSize=2m -R:MaxGCPauseMillis=100 HelloWorld
./helloworld

# Execute the native image from above and override the maximum pause time goal
./helloworld -XX:MaxGCPauseMillis=50
```

## Shenandoah Startup in the Elide Distribution

If you use the Graal compiler backend with concurrent Shenandoah, keep the default `-H:+UseCalleeSavedRegisters` setting.
The collector's barrier stubs must preserve registers that contain live application values.

Shenandoah delays starting the control thread, the periodic task thread, and the generational regulator until the isolate needs them.
An allocation failure or an explicit collection such as `System.gc()` starts the threads immediately.
Otherwise, when an application thread takes a new heap region, Shenandoah checks whether the isolate has allocated at least 64 MiB or one thirty-second of the soft maximum heap size, whichever is smaller, or has been running for more than one second.
The collector starts evaluating its heuristics when either condition holds.

The one-second check runs on region acquisition.
If your isolate stops allocating before either condition holds, the default five-minute periodic collection cannot run until another region allocation or a direct collection request starts the threads.
The `jvmstat` heap counters retain their initial values until the threads start.

### Choosing a Shenandoah Mode

Choose the mode when you build the executable because the mode determines which barriers the compiler emits.
The default is `satb`.
The Elide distribution also provides two experimental modes that require a matching collector library.

* Use `-H:ShenandoahGCMode=adaptive-svm` to enable concurrent collection with adaptive heap reuse.
  Native Image includes the snapshot-at-the-beginning (SATB) barriers and defers the VM operation and reference handler threads by default.
  Rebuild older executables with a matching collector library to enable concurrent collection.
* Use `-H:ShenandoahGCMode=satb-stw-evac` to mark concurrently and restrict evacuation to pauses.
  The compiler keeps pre-write barriers and barriers for weak and phantom references.

For example, build an executable that supports all four collection policies.

```shell
native-image --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:ShenandoahGCMode=adaptive-svm -H:-UnlockExperimentalVMOptions MyApplication
```

Choose the collection policy when you start the executable or create an isolate.
You cannot switch policies after startup.

* `-XX:ShenandoahCollectionPolicy=concurrent` is the default. Application threads can run during marking, evacuation, and reference updates. Short pauses still occur. Allocation pressure can force a degenerated or full collection.
* `-XX:ShenandoahCollectionPolicy=stw` pauses application threads for the entire collection. The executable retains its SATB barriers.
* `-XX:ShenandoahCollectionPolicy=explicit` collects only on explicit host requests such as `System.gc()`. Request collection before the heap fills. Idle time and allocation failures do not trigger collection. If the heap fills, allocation fails with `OutOfMemoryError`.
* `-XX:ShenandoahCollectionPolicy=off` disables automatic and explicit collections, including `System.gc()`. Unreachable objects occupy heap space until the isolate exits. Allocation fails with `OutOfMemoryError` when the heap cannot satisfy a request. Reserve this option for short, bounded workloads.

With `adaptive-svm`, you can choose a collection heuristic at isolate creation with `-XX:ShenandoahGCHeuristics`.
The controller compares allocation since the previous collection with the estimated size of the retained objects.
The default `adaptive` heuristic can trigger collection when allocation exceeds both that estimate and half the soft maximum heap size, with the latter threshold capped at 192 MiB.
The `compact` heuristic uses one third of the soft maximum heap size, capped at 32 MiB, instead of the half-heap threshold.
Both heuristics exclude the image heap and metaspace from the soft maximum and minimum sizes when making this comparison.
These triggers apply above the minimum heap size and the controller checks them periodically, so they do not set a hard memory limit.
The `static` heuristic skips this allocation trigger and can use substantially more memory.
The concurrent policy also uses the regular SATB heuristics to respond to memory pressure.
The `explicit` and `off` policies disable automatic collection triggers.

### Limiting the Active Heap

With the default `adaptive` heuristic in `adaptive-svm`, try `-XX:ShenandoahActiveHeapTarget=128m` to encourage earlier reuse of mutable heap regions.
This experimental option requires a matching collector library.
Set it at isolate creation, independently of the initial and maximum heap sizes.
The default value of zero preserves the automatic policy.
A nonzero target must be at least one heap region.

The collector counts retained regions toward the target and allows at least that much new allocation between collections.
Above the minimum heap size, a thread requesting a new thread-local allocation buffer can wake the controller and briefly wait for collection.
The target can be exceeded during a burst or when the live set grows.
It does not limit total resident memory.
Measure the effect on pause frequency, throughput, and request latency before reducing the target.

When the heap can grow and shrink, you can also set `-XX:+ShenandoahPreferLowRegions` at isolate creation.
This option requires a nonzero active heap target and is disabled by default.
It directs ordinary allocations toward the low end of the heap after each collection.
When moving surviving objects, the collector also tries to reuse empty, committed regions near that end.
It keeps the usual evacuation reserve and uses the other end when needed.
Reusing the same regions can reduce peak resident memory when evacuation would otherwise draw allocations to the opposite end of the heap.
Measure throughput and fragmentation with the option enabled before adopting it for a service.

### Filtering Image Heap Pages on Linux

To filter image pages during stop-the-world collections in `adaptive-svm`, try `-XX:+ShenandoahImageHeapPageFilter` at isolate creation.
This experimental option is disabled by default.
It requires a matching collector library, a Linux x86-64 executable with compressed references, and support for the AVX-512 image root scan.
The collector uses the Linux `PROCMAP_QUERY` and `PAGEMAP_SCAN` operations on its own process.
Enable it only where the process can open its own maps and pagemap files and use those operations.

After recording the reference layout, the collector can skip ordinary reference slots on pages still backed by the original executable.
It checks the backing again for each stop-the-world root phase.
If the mapping or page check fails, the collector uses the regular scan.
The option can reduce memory traffic during frequent collections.
By itself, this option leaves the initial image scan and the treatment of special objects unchanged.

### Preparing Image Reference Maps at Build Time

On Linux AMD64, use `-H:+ShenandoahImageHeapSlotMap` when building an `adaptive-svm` executable with compressed references to record the reference locations in ordinary image regions.
This experimental option is disabled by default and requires a matching collector library.
The map includes null slots so references installed after startup remain visible to the collector.
The collector reads current values at each scan and uses its normal traversal for regions that need special handling.

The map avoids discovering the layout at the first collection.
It adds one bit per four bytes of open image heap plus eight bytes per region to the executable.
You can combine it with `-XX:+ShenandoahImageHeapPageFilter`.
Use `-XX:+ShenandoahVerify` in diagnostic runs to compare the generated map with a full traversal.

### Requesting Transparent Huge Pages on Linux

For allocation-intensive services built with `adaptive-svm`, you can try `-XX:+ShenandoahInitialHeapTHP` at isolate creation.
This experimental option is disabled by default and requires a matching collector library.
It asks Linux to use transparent huge pages for the initially committed part of the mutable heap.
The request excludes the image heap and metaspace, does not pre-touch memory, and leaves the choice of page size to the kernel.
The collector uses ordinary region commits when it grows the heap or reuses released regions.

To evaluate a large initial mapping while allowing the heap to shrink, set the minimum separately, for example with `-XX:MinHeapSize=8m -XX:InitialHeapSize=192m -Xmx256m`.
Compare the same sizes with the option enabled and disabled.
Check minor faults, peak resident memory, and latency after an idle period.
Large pages can increase resident memory when the application touches only part of each page.

### Deferring Native Image Service Threads

For short applications, build a SATB image with `-H:+ShenandoahDeferServiceThreads` to defer the VM operation and reference handler threads as well.
This experimental option requires the matching Shenandoah library.
It defaults to off in SATB mode and on in `adaptive-svm` mode.
Use `-H:-ShenandoahDeferServiceThreads` to start these threads during initialization in `adaptive-svm` mode.
The first VM operation, explicit GC request, or allocation requiring collector startup starts both threads.
For example, requesting all thread stack traces can start the service threads before the first GC.
In `adaptive-svm` mode, the entire size of each thread-local allocation buffer (TLAB) counts toward the controller startup threshold.
While the controller is deferred, the `adaptive` and `compact` heuristics limit the target size of automatically sized TLABs to 256 KiB so parallel scripts can share a heap region.
The minimum size required for an allocation still takes precedence.
Normal sizing resumes when the controller starts.
You can bypass the startup limit with a nonzero `-XX:TLABSize` or with `-XX:-ResizeTLAB`.
Allocation failure and explicit collection requests can still start the controller earlier.
The first such request pays the thread startup cost, so measure first-request latency as well as process startup.
An isolate that never needs these threads can exit without starting them.
Other collector modes keep their usual startup behavior.

### Growing the Worker Pool

In SATB and `adaptive-svm` modes, the default and compact policies normally start with one worker at the first collection.
The controller doubles the worker pool between collections up to its configured maximum.
An allocation failure, explicit worker counts, or an explicit adaptive policy requests the whole pool at the next collection.
This does not start the controller earlier.
Pre-touching the heap needs workers during initialization.

### Truffle Compilation and Collection Timing

For Truffle applications built with `adaptive-svm`, the controller samples compilation starts, completions, and code installations.
Use a matching collector library that exports both `svm_gc_notify_truffle_compilation` and `svm_gc_notify_truffle_compilation_finished`.
The runtime reports the end of each compilation attempt, including attempts that fail.
The notifications do not start the controller or request a collection.
If the controller observed a compilation start in the last 50 ms, it can start with two workers when the configured limit permits.

After a burst, the controller can release memory earlier if all observed attempts have ended and it observed the last completion less than two seconds ago.
It also requires a code installation in the same sample as the latest start or in a later sample.
It waits for at least 100 ms without another completion or installation and at least 100 ms with less than 1 MiB of allocation.
It can then collect once if the application allocated at least 16 MiB since the previous collection.
For smaller bursts, it can release empty regions without collecting.
With the `stw` policy, automatic worker counts, and the default or compact heuristic, the controller estimates how much data survived the last collection to size this optional pause.
During that pause, the collector can move survivors out of partially occupied regions even when it can already reclaim many empty regions.
It considers this extra work only when the candidate regions contain more garbage than live data and the garbage exceeds the size of one region.
This can lower idle memory use at the cost of a longer pause.
Explicit worker counts still apply.

Low allocation does not guarantee that guest execution has stopped.
Measure latency both during computation and when work resumes.
To keep the usual one-second interval, set `-XX:ShenandoahUncommitDelay=1000` explicitly.
The earlier release also requires a variable heap size, enabled uncommit, and a policy other than `static`.

### Shenandoah Heap Footprint

Set `-H:ShenandoahRegionSize` at image build time to a power of two between 256 KiB and 32 MiB.
The default is 1 MiB.
With a small heap, compare `-H:ShenandoahRegionSize=256k` with the default.
Smaller regions give the collector finer control over which parts of the heap to reclaim, but increase the number of regions it must track.

Use `-XX:ShenandoahEvacReserve` at isolate creation to set the percentage of heap capacity reserved for copying live objects during evacuation.
The default is 5.
The reserve must leave room for application allocations after accounting for the image heap and metaspace.
A smaller reserve leaves more space for application allocations and can increase the risk of evacuation failure.
In `adaptive-svm` mode, each worker limits the size of its private allocation buffer based on the reserve and the configured worker count.
This reduces unused space in partially filled buffers when many workers copy objects in a small heap.
The collector also limits the planned evacuation to the free space available when it selects regions.
Measure pause times and allocation failures with a representative live set before changing this value.
The Java heap limit excludes native allocations, so measure peak resident memory separately when sizing a container.
In this implementation, Native Memory Tracking records Shenandoah heap reservations but does not track the regions the collector commits or releases.
Use the heap memory usage reported by `MemoryMXBean` for committed Java heap size and operating system measurements for resident memory.

In SATB mode, Shenandoah can start a collection early when the heap grows relative to the estimated live data and recent collections have been inexpensive.
This lets the application reuse regions before it touches the entire heap.
Large objects can leave unused space in their last heap region.
When that space exceeds both the free-space reserve and the estimated space occupied by surviving objects, Shenandoah shortens the wait before the next early collection.
Allocation bursts that reach three times the growth target also shorten the wait to one average collection cycle.
The minimum heap check excludes the image heap and metaspace because the collector cannot reclaim them.
For sustained allocation, pass `-XX:ShenandoahGCHeuristics=adaptive` at run time.
This raises the minimum growth target to 256 MiB while retaining the ordinary allocation pressure triggers.
Selecting another heuristic, using generational mode, or setting `-Xms` and `-Xmx` to the same size also disables the extra trigger.

If you select `-XX:ShenandoahGCHeuristics=compact` with a variable heap size, the default allocation threshold is the smaller of 10% of the soft maximum and the estimated retained size with a 64 MiB floor.
This limits how much garbage a short program can accumulate before a large heap triggers its first collection.
A fixed-size heap keeps the percentage threshold.

Except for the Truffle optimization described above, the controller in SATB and `adaptive-svm` modes looks for a one-second interval with less than 1 MiB of new allocation.
It can collect once to reclaim a burst of at least 32 MiB since the last collection, then release empty regions.
For smaller bursts it only releases regions that are already empty.
If the initial heap reaches the maximum but the minimum is smaller, the controller can still release regions down to the minimum.
Adjust the interval in milliseconds with `-XX:ShenandoahUncommitDelay=1000` or disable region release with `-XX:-ShenandoahUncommit`.
These options require a matching Native Image runtime and collector library.

After a successful explicit collection such as `System.gc()`, the control thread can return empty regions to the operating system in either mode.
It preserves the minimum heap size specified by `-Xms`.
The request can take longer when many regions are empty, and later allocations can recommit those regions.

### Using mimalloc on Linux

When you build a Linux executable that links glibc dynamically, use `-H:AdvancedMimalloc=/absolute/path/to/libmimalloc.a` to link a standalone mimalloc archive built with `MI_OVERRIDE=ON`.
This experimental option works with both Serial and Shenandoah.
It puts the archive before the C++ runtime and exports the C allocation functions so that shared libraries and the executable use the same allocator.
Adding the archive with only `-H:NativeLinkerOption` can cause a crash when your application frees a buffer allocated by glibc.
Use one allocator implementation per process and leave `-H:ExportedSymbolsVersion` unset.

If your embedder supplies mimalloc, set `-H:AdvancedMimalloc=external`.
For a Linux static library built with `--static-lib`, the embedder must link the collector and a single allocator implementation, export the C allocation functions, and pass `-Wl,-u,mi_collect` at the final link.
When Native Image links a glibc executable directly, it requests the C exports and `mi_collect` for you.
Supply the allocator and its C allocation functions as linker inputs in this case.

For ThinLTO, use compatible Clang and LLD versions for the native libraries and final link, and pass `-H:NativeLinkerOption=-flto=thin` and `-H:NativeLinkerOption=-Wl,--fat-lto-objects` to consume embedded bitcode.

If your executable links mimalloc and enables idle release, `adaptive-svm` also asks the controller and each existing GC worker to collect its own native allocations after the quiet interval.
Application threads retain responsibility for their own native allocations.
A fixed-size Java heap disables idle release.
Measure how long it takes to resume after idle because the operating system may need to back the released pages again.

If one application thread allocates native buffers and another uses them, measure where you free them.
A dedicated consumer can free each buffer directly after its last use.
If each worker both produces and consumes buffers, compare that approach with returning completed batches to the allocating worker for release.
Bound the return queue, free directly if it fills, and drain outstanding batches before the workers exit.
Measure throughput, CPU time per request, and resident memory after the queue drains.

### Shenandoah Under Allocation Pressure

With the adaptive heuristic in single-generation mode, an allocation failure can force Shenandoah to finish a concurrent phase while application threads pause.
If the default thread counts provide only one concurrent worker and more than one parallel worker, Shenandoah can temporarily use the existing parallel workers for concurrent marking, evacuation, and reference updates.
This can reduce long pauses at the cost of more CPU use during a burst.
Shenandoah returns to one concurrent worker after eight successful concurrent collections.
Another allocation failure during one of these phases restarts the count if the collector switches to a degenerated collection.

To keep the concurrent worker count fixed, set `-XX:ConcGCThreads` or `-XX:ParallelGCThreads` explicitly at run time.

## Memory Management Options

This section describes the most important memory management command-line options that are independent of the used GC.
For all numeric values the suffix `k`, `m`, or `g` can be used for scaling.
Further options to the native image builder can be listed using `native-image --expert-options-all`.

### Java Heap Size

When executing a native image, suitable Java heap settings will be determined automatically based on the system configuration and the used GC.
To override this automatic mechanism and to explicitly set the heap size at run time, the following command-line options can be used:
* `-Xmx` - maximum heap size, in bytes
* `-Xms` - minimum heap size, in bytes
* `-Xmn` - maximum young-generation size, in bytes

It is also possible to preconfigure default heap settings at image build time.
The specified values will then be used as the default values at run time:
* `-R:MaxHeapSize` (since GraalVM 20.0) - maximum heap size, in bytes
* `-R:MinHeapSize` (since GraalVM 20.0) - minimum heap size, in bytes
* `-R:MaxNewSize` (since GraalVM 20.0) - maximum young-generation size, in bytes

```shell
# Build a native image with the default heap settings and override the heap settings at run time
native-image HelloWorld
./helloworld -Xms2m -Xmx10m -Xmn1m

# Build a native image and "bake" heap settings into the image. The specified values will be used at run time
native-image -R:MinHeapSize=2m -R:MaxHeapSize=10m -R:MaxNewSize=1m HelloWorld
./helloworld
```

## Compressed References

GraalVM supports compressed references to Java objects that are 32 bits in size instead of 64 bits.
Compressed references are enabled by default and can have a large impact on the memory footprint.
However, they limit the maximum Java heap size to 32 GB of memory.
If more than 32 GB are needed, compressed references need to be disabled.

* `-H:±UseCompressedReferences` (can only be specified at image build time) - determines if 32-bit references instead of 64-bit references to Java objects are used.

## Native Memory

Native Image may also allocate memory that is separate from the Java heap.
One common use-case is a `java.nio.DirectByteBuffer` that directly references native memory.

* `-XX:MaxDirectMemorySize` - the maximum size of direct buffer allocations.

## Compression of Runtime Compilation Data

When heap blob compression is enabled, the runtime compiler shares inflated graph data between concurrent compilations.
The garbage collector can reclaim each chunk after the last decoder releases it.
A later compilation may inflate that chunk again.

Use `-H:-CompressGraphEncodings` or `-H:-CompressFrameInformation` to keep the corresponding data uncompressed in the image.
This also prevents outlining that data into the `jit` or `deopt` role, respectively.
You can still compress embedded resources and heap dump metadata.

## Outlined Data Sidecars

On Linux and macOS, you can store selected image heap data in separate files next to a native executable.
This option excludes Cosmopolitan targets and requires a non-layered executable built with the low-level intermediate representation (LIR) backend and both `-H:+CompressHeapBlobs` and `-H:+OutlineHeapBlobs` enabled.

For Linux targets, the Native Image driver passes `-H:-OutlinedDataSidecars` by default.
You can override this default with `-H:+OutlinedDataSidecars`.

The following command enables sidecars and heap dumps.

```shell
native-image -H:+UnlockExperimentalVMOptions -H:+OutlinedDataSidecars -H:-UnlockExperimentalVMOptions --enable-monitoring=heapdump MyApp
```

Native Image writes a file named `<executable>.svm_outlined.<role>` for each eligible role.
The `jit` role stores encoded graphs for runtime compilation, `deopt` stores deoptimization-only frames, and `diagnostics` stores heap dump metadata.
A build without runtime compilation may produce only the diagnostics file.
The Linux executable links against OpenSSL's `libcrypto` for SHA-256 verification.
On macOS, verification uses CommonCrypto.

Install the files alongside the executable with the same protection against modification as the executable.
Keep the filename prefix in sync if you rename the executable.
Replace files atomically when updating an installation.
Never overwrite or truncate a mapped file in place.

By default, the runtime maps a role on demand and checks its file length and 32-byte header, including the role and image identifier.
It verifies each stored chunk against a SHA-256 digest in the executable on first use and caches the result.
Writing a heap dump consumes the entire diagnostics payload.
Use `-XX:OutlinedDataVerification=eager,jit=lazy,deopt=lazy` to verify all chunks of other roles when those roles are mapped, while keeping compilation data lazy.
An unused role stays unmapped in both modes.

The separate option `-XX:OutlinedData=jit=require,deopt=require` makes a detected failure in either role fatal.
It does not force early verification.
With the default `optional` policy, a missing file can disable runtime compilation or heap dumps.
Corruption detected during uninterruptible deoptimization is fatal even with the optional policy.

### Resource and Flight Recording Roles

You can also outline cold resources and Java Flight Recorder (JFR) configurations.
On Linux, these options work with either embedded sections or sidecars.
On macOS, enable sidecars.

| Build option | Role | Data |
| --- | --- | --- |
| `-H:+OutlineResourceBlobs` | `resources` | Embedded files with at least 512 bytes in each classpath entry |
| `-H:OutlinedResourcePrefix=lang:languages/` | `lang` | Embedded language data under _languages/_ |
| `-H:OutlinedResourcePrefix=error:errors/` | `error` | Embedded diagnostic messages under _errors/_ |
| `-H:+OutlineJfrConfigurations` | `jfr` | Built-in recording configurations such as _default.jfc_ and _profile.jfc_ when JFR is enabled |

The following example moves selected embedded resources and JFR configurations into sidecars.

```shell
native-image --enable-monitoring=jfr -H:+UnlockExperimentalVMOptions \
  -H:+OutlinedDataSidecars -H:+OutlineJfrConfigurations \
  -H:OutlinedResourcePrefix=lang:languages/ -H:OutlinedResourcePrefix=error:errors/ \
  -H:-UnlockExperimentalVMOptions MyApp
```

Register resources as usual.
A prefix selects the storage of an already registered resource.
Use a resource path without a leading slash and repeat the option for additional prefixes.
The longest matching prefix wins and overrides the size threshold for nonempty files.
You can also specify `resources` as the role for a prefix.
Directories, entries with empty slots, and resources marked hot by a heap blob profile stay in the image.
Each classpath entry has its own frame.
Reading a resource inflates its entries and caches the result.
Reading an unavailable outlined resource throws `IllegalStateException` under the optional policy.

The runtime loads a named JFR preset on first request.
An unavailable optional preset is omitted from the configuration list.
Custom recording files remain usable.
The runtime still generates event descriptors for each recording.
Ordinary stack walks, exception handling, and crash reporting retain their usual frame information.

## Printing Garbage Collections

When executing a native image, the following options can be used to print some information on garbage collection.
Which data is printed in detail depends on the used GC.
* `-XX:+PrintGC` - print basic information for every garbage collection
* `-XX:+VerboseGC` - can be added to print further garbage collection details

```shell
# Execute a native image and print basic garbage collection information
./helloworld -XX:+PrintGC

# Execute a native image and print detailed garbage collection information
./helloworld -XX:+PrintGC -XX:+VerboseGC
```

### Further Reading

* [Optimize Memory Footprint of a Native Executable](guides/optimize-memory-footprint.md)
* [Memory Configuration for Native Image Build](BuildConfiguration.md#memory-configuration-for-native-image-build)