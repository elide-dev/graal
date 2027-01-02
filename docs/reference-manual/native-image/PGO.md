---
layout: docs
toc_group: pgo
link_title: Profile-Guided Optimization
permalink: /reference-manual/native-image/optimizations-and-performance/PGO/
---

# Profile-Guided Optimization

## What is Profile-Guided Optimization?

One advantage that a just-in-time (JIT) compiler has over an ahead-of-time (AOT) compiler is its ability to analyze the run-time behavior of an application.
For example, HotSpot keeps track of how many times each branch of an `if` statement is executed.
This information, called a "profile", is passed to a tier-2 JIT compiler (such as Graal).
The tier-2 JIT compiler then assumes that the `if` statement will continue to behave in the same manner, and uses the information from the profile to optimize that statement.

An AOT compiler typically does not have profiling information, and is usually limited to a static view of the code.
This means that, barring heuristics, an AOT compiler sees each branch of every `if` statement as equally likely to occur at run time; each method is as likely to be invoked as any other; and each loop repeats the same number of times.
This puts an AOT compiler at a disadvantage&mdash;without profiling information, it is difficult to generate machine code of the same quality as a JIT compiler.

Profile-Guided Optimization (PGO) is a technique that brings profile information to an AOT compiler to improve the quality of its output in terms of performance and size.

> Note: PGO is not available in GraalVM Community Edition.

### What Is a _Profile_?

A profile is a summarized log of how many times certain events occurred during an application's run time.
The events are chosen according to which information can be useful for the compiler to make better decisions.
Examples include:
- How many times was this method called?
- How many times did this `if` statement take the `true` branch? How many times did it take the `false` branch?
- How many times did this method allocate an object?
- How many times was a `String` value passed to a particular `instanceof` check?

## How Do I Obtain a Profile of My Application?

When running an application on a JVM with a JIT compiler, the profiling of the application is handled by the runtime environment, with no extra steps needed from a developer.
However, creating a profile adds execution time and memory usage overheads to the performance of the application that is being profiled.
This causes warmup issues: the application will reach predictable peak performance only after sufficient time has passed for the application code to be profiled and JIT-compiled.
For long-running applications, this overhead usually pays for itself, yielding a performance boost later.
On the other hand, for short-lived applications and applications that need to start with predictable performance as soon as possible, this is counterproductive.

Gathering a profile for an AOT-compiled application is more involved, and requires extra steps by the developer, but introduces no overhead in the final application.
A profile must be gathered by observing the application while it is running.
This is commonly achieved by compiling the application in a special mode that inserts *instrumentation code* into the application binary.
The instrumentation code increments counters for the events that are of interest to the profile.
A binary that includes instrumentation code is then called an *instrumented binary*, and the process of adding these counters is called *instrumentation*.

Naturally, an instrumented binary of the application is not as performant as a default binary due to the overhead of the instrumentation code, so it is not recommended to run it in production.
But, running synthetic representative workloads on the instrumented binary provides a representative profile of the application's behavior.
When building an optimized application, the AOT compiler has both a static view and a dynamic profile of the application.
Thus, the optimized application performs better than the default AOT-compiled application.

## How Does a Profile "Guide" Optimization?

During compilation, a compiler has to make decisions about optimizations.
For example, in the following method, the function-inlining optimization needs to decide which call sites to inline, and which not.

```java
private int run(String[] args) {
    if (args.length < 3) {
        return handleNotEnoughArguments(args);
    } else {
        return doActualWork(args);
    }
}
```

For illustrative purposes, imagine that the inlining optimization has a limit on how much code can be generated, and can hence only inline one of the calls.
Looking only at the static view of the code being compiled, both the `doActualWork()` and `handleNotEnoughArguments()` invocations look pretty much indistinguishable.
Without any heuristics, the phase would have to guess which is the better choice to inline.
However, making the incorrect choice can lead to code that is less efficient.
Assume that `run()` is most commonly called with the right number of arguments at run time, then inlining `handleNotEnoughArguments` would increase the code size of the compilation unit without giving any performance benefit since the call to `doActualWork()`
needs to still be made most of the time.

Having a run-time profile of the application can give the compiler data to differentiate between the calls.
For example, if the run-time profile recorded the `if` condition as being `false` 100 times and `true` 3 times, then it should inline `doActualWork()`. 
This is the essence of PGO - using information from the profile to give the compiler grounding in data when making certain decisions.
The actual decisions and the actual events the profile records vary from phase to phase, but the preceding example illustrates the general idea.

Notice that PGO expects a representative workload to be run on the instrumented binary of the application.
Providing a counter-productive profile (a profile that records the exact opposite of the actual runtime behavior of the application) will be counter-productive.
For the above example, this would be running the instrumented binary with a workload that invokes the `run()` method with too few arguments, while the actual application does not.
This would lead to the inlining phase choosing to inline `handleNotEnoughArguments` reducing the performance of the optimized binary.

Hence, the goal is to gather profiles on workload that match the production workloads as much as possible.
The gold standard for this is to run the exact same workloads you expect to run in production on the instrumented binary.

For a more detailed usage overview, go to [Basic Usage of Profile-Guided Optimization](PGO-Basic-Usage.md) documentation.

### Inspect the Image Heap Layout

For a standalone image, use the experimental option `-H:ImageHeapLayoutReport=heap.tsv` to write one row per image heap object.
The report includes the byte offset relative to the image heap, object size, partition, relocation and patching information, and class record names.
The page column uses the configured image page size.
To analyze residency on a machine with a different page size, use the byte offsets and the image heap address.
The rank column records each object's position within its partition before any profile-guided reordering.
The builder also reports profile coverage when profile data is available.
The report can be large and includes application class names.

To group frequently accessed class records, create a UTF-8 file containing one binary class name and its byte size from the report per line.
Separate the two fields with a tab and omit the header.
Use unique names from a representative workload.
For example, to try the ordering and inspect the result, run the following command.

```shell
native-image -H:+UnlockExperimentalVMOptions -H:ImageHeapClassProfile=classes.tsv -H:ImageHeapLayoutReport=ordered.tsv -H:-UnlockExperimentalVMOptions -jar application.jar
```

The builder applies the usual sorting strategy first.
It exchanges only equally sized class records in the same partition and primary ordering group.
Missing, ambiguous, hidden, and size-mismatched records are ignored.
The selected column indicates matches, including records that already occupied suitable slots.
Measure startup time, page faults, and memory usage on other workloads before adopting a profile.

### Plan Object Placement Across Sizes

Use the experimental `-H:ImageHeapObjectProfile=plan.tsv` option to group objects of different sizes within the same heap partition and collector ordering group.
Keep the application, build options, collector, and toolchain fixed across runs.
Use either an object profile or a class profile for a given build.

1. Generate a baseline executable with `-H:ImageHeapLayoutReport=heap.tsv`.
2. Collect one memory access trace per workload from that executable.
   Convert addresses to byte offsets from the start of the mapped image heap.
   Each trace row contains six whitespace-separated decimal integers giving the offset, byte length, read count, write count, first access sequence number, and last access sequence number.
   Count a read-modify-write as both a read and a write.
3. Run the planner from the Graal repository with Python 3.10 or later.

```shell
python3 ci/elide/heap-layout.py heap.tsv startup.tsv serving.tsv --output plan.tsv --evidence activity.tsv
native-image -H:+UnlockExperimentalVMOptions -H:ImageHeapObjectProfile=plan.tsv -H:ImageHeapLayoutReport=ordered.tsv -H:-UnlockExperimentalVMOptions -jar application.jar
```

The planner attributes accesses that span multiple objects to each affected byte range.
It groups objects by workload overlap, writes, and first-use phase, then ranks them by the fraction of bytes used and access frequency.
Workload numbers in the activity report start at zero in command-line order.

By default, the plan has four tab-separated fields per row giving the partition name, hexadecimal layout fingerprint, object ID, and priority.
Lower numbers come first.
The builder keeps the original relative order for equal priorities and unprofiled objects within each group.
It reports how many entries matched and leaves a partition unchanged if its fingerprint changed or a requested ID is out of range.
Objects added after sorting have ID `-1` and cannot be moved.

IDs refer to the order before profile-guided placement.
For supported map entries the builder assigns IDs in key order to account for changes in collision chains.
The fingerprint checks object shapes and selected stable values.
It cannot detect every change in application data or distinguish all objects with identical shapes.
Compare reports from independent builds and measure the resulting page accesses and heap size on held-out workloads.

#### Reusing Priorities Across Independent Builds

If unrelated changes invalidate a partition, generate a plan with independently checked object groups.
Use a report that includes the `domain` column.

```shell
python3 ci/elide/heap-layout.py heap.tsv startup.tsv serving.tsv --object-groups --output groups.tsv
native-image -H:+UnlockExperimentalVMOptions -H:ImageHeapObjectProfile=groups.tsv -H:ImageHeapLayoutReport=ordered.tsv -H:-UnlockExperimentalVMOptions -jar application.jar
```

The planner adds a fingerprint, object count, and zero-based index for both the group and a smaller neighborhood within it.
The fingerprint uses the object type and size, supported values such as strings and class names, and up to three links in the chain that brought the object into the heap.
Within each partition, the builder matches groups independently.
If a group changes size, the builder discards its original indices and compares neighborhoods using up to 16 neighboring fingerprints on each side in original ID order.
Only neighborhoods with the same fingerprint and count can supply priorities in that group.
It orders group members by their original object IDs and applies priorities within the existing collector and layout constraints.

A group can contain several indistinguishable objects.
Their relative order can change even when the group size stays the same.
Use the reported coverage and measurements on held-out workloads to check whether the priorities still improve locality.
Keep the default format if you need the entire partition to match before applying any priorities.

#### Estimating Cache Reuse and Planning Startup Reads

Use `--cache-aware` to rank objects by accesses per estimated 64-byte line within each workload group, write category, and startup phase.
The planner groups similar reuse frequencies and then compares the first access time in each workload.
This heuristic uses object size and access counts. It does not model cache sets or measure hardware misses.
Compare it with the default ordering on held-out workloads.

For an Elide Linux executable, request a second file with `--prefault-hints`.
It records the touched byte ranges relative to each object, keyed by the unique priority assigned by the planner.

```shell
python3 ci/elide/heap-layout.py heap.tsv js.tsv python.tsv --object-groups --cache-aware --prefault-hints hints.tsv --output plan.tsv
```

Build with `-H:ImageHeapObjectProfile=plan.tsv` and `-H:ImageHeapLayoutReport=ordered.tsv` as above.
The final report includes the matched priority for each object, or `-1` if no object priority applied.
After linking and stripping the executable, generate its sidecar from the matching report and hints.

```shell
python3 ci/elide/heap-prefault.py ordered.tsv hints.tsv dist/elide --output dist/elide.prefault
```

The tool rebases the byte ranges onto the final object offsets and skips unmatched priorities.
It checks each matched object's partition, size, and domain.
By default it selects up to 128 shared 64 KiB windows and favors windows first touched early in every workload.
Use `--budget` to change the limit. Repeat `--workload` with zero-based IDs to intersect a subset of the training traces.
For example, `--workload 0` selects the JavaScript workload in this example.
The tool emits a single Elide version 2 profile. The launcher loads the sidecar next to the executable and replays offsets in address order when its resource checks permit.

To fill unused budget after linking, collect heap-relative training traces on the final executable.
Pass one `--calibrate` argument per trace using the same six-column format as the placement traces.

```shell
python3 ci/elide/heap-prefault.py ordered.tsv hints.tsv dist/elide --workload 0 --calibrate final-startup.tsv --calibrate final-objects.tsv --output dist/elide.prefault
```

Calibration keeps the planned windows and adds only windows read in every calibration trace.
It orders the additional candidates by first access relative to each trace duration and breaks ties by address.
Use traces from the exact executable being profiled. Range checks cannot detect another executable with a similar layout.
Keep separate workloads for evaluating coverage and launch time.

Generated heap hints request reads only.
To retain existing text offsets, pass `--text-profile` with a profile recorded on this exact executable.
This replaces previous heap reads and writes. Keep the original profile for comparison.
Regenerate the sidecar with each build because the runtime checks executable size and equal sizes can have different layouts.

### Further Reading

* [Basic Usage of Profile-Guided Optimization](PGO-Basic-Usage.md)
* [Inspecting a Profile in a Build Report](PGO-Build-Report.md)
* [Creating LCOV Coverage Reports](PGO-LCOV.md)
* [Merging Profiles from Multiple Sources](PGO-Merging-Profiles.md)
* [Tracking Profile Quality Over Time](PGO-Profile-Quality.md)
* [The _iprof_ File Format](PGO-IprofFileFormat.md)
* [The _iprof_ JSON Schema](assets/iprof-v1.1.0.schema.json)
* [Frequently Asked Questions](PGO-FAQ.md)
