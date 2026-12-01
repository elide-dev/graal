# JMX memory and GC MXBeans on Native Image (Shenandoah, G1, Serial)

## Shenandoah (new)

- **Garbage collectors:** `Shenandoah Cycles` (concurrent, degenerated and full cycles) and `Shenandoah Pauses` (stop-the-world pauses). They report:
  - collection count and accumulated time;
  - their memory pools;
  - `getLastGcInfo()`: id, start, end and duration, per-pool usage before and after the GC, and `GcThreadCount`.
- **Heap pools:** `Shenandoah`, or `Shenandoah Young Gen` and `Shenandoah Old Gen` in generational mode.
  - They report current usage, peak usage (with reset) and usage after the last GC.
  - Names and pool/manager relations are the same as in HotSpot.
- **Non-heap pools:**
  - `image heap (closed)` and `image heap (open)`, managed by `image heap manager`. Their values are constant: init = committed = max = the region bytes.
  - `metaspace`, managed by `metaspace manager`, only with `-H:+RuntimeClassLoading`. Init is 0 and max is the reserved metaspace size.
- **`MemoryMXBean`:**
  - Heap usage is the Java heap only (without image heap and metaspace). It is consistent with the heap pools and with `Runtime.totalMemory()`, `freeMemory()` and `maxMemory()`.
  - Non-heap usage is the sum of all non-heap pools.
- **Implementation:** the values come from HotSpot's `TraceMemoryManagerStats`, `GCMemoryManager` and `MemoryPool` code in the GC library.
- **Fixed:** `Runtime.freeMemory()` was larger than `Runtime.totalMemory()`, because the image heap size was not subtracted.

## G1 (new)

- **Garbage collectors:** `G1 Young Generation`, `G1 Old Generation` and `G1 Concurrent GC`, with count, time and `getLastGcInfo()`. Before, G1 had no GC beans (GR-15504).
- **Heap pools:** `G1 Eden Space`, `G1 Survivor Space` and `G1 Old Gen`. They have HotSpot's pool/manager relations, e.g. `G1 Concurrent GC` only manages `G1 Old Gen`.
- **Non-heap pools:** the same image heap and metaspace pools and managers as for Shenandoah.
- **`MemoryMXBean`:**
  - Heap usage now comes from G1's monitoring support, as in HotSpot. It has a defined init value, and its used value is updated per region.
  - `G1 Old Gen` no longer contains the image heap and the metaspace.

## Serial and Epsilon (added)

- **New non-heap pools**, each managed by `image heap manager` or `metaspace manager`:
  - `image heap (read-only)` and `image heap (writable)`, summed over all image layers. They report init = used = committed = max.
  - `auxiliary image heap`, on Linux and Darwin. It is 0 unless an auxiliary image is loaded.
  - `metaspace` (with `-H:+RuntimeClassLoading`). It reports the metaspace chunk bytes, init 0 and max = the reserved size.
- **`MemoryMXBean.getNonHeapMemoryUsage()`:** used and committed now include these pools. Before, they were the code cache total only. Init and max stay undefined (−1).
- **Unchanged:** heap usage, the heap pools, the GC beans (`getLastGcInfo()` is still `null`) and `Runtime`.

## Code cache (all GCs, fixed)

- **Peak reset:** `resetPeakUsage()` of the two `runtime code cache` pools set the peak to 0. It now sets the peak to the current usage, as the `MemoryPoolMXBean` specification requires.
- **Size accounting:**
  - With non-isolated runtime compilation, the sizes of a `CodeInfo` were counted at its allocation and subtracted with their final values when it was freed. Native GCs always compile this way, and Serial does with `-H:-SupportCompileInIsolates`.
  - As a result, "code and data" stayed near 0 and became negative after code unloading. Then `getUsage()` and `MemoryMXBean.getNonHeapMemoryUsage()` threw `IllegalArgumentException`.
  - The accounted sizes are now stored per `CodeInfo` and updated before the code is installed.

## Not supported yet

- **Usage and collection-usage thresholds:** all pools report them as unsupported.
- **GC notifications** and **buffer pools**.
- **Generational Shenandoah:** its heap pools keep HotSpot's semantics (committed is the used regions of each generation, and each pool's max is the heap max). The pools therefore don't add up to the heap usage.
- **`GcInfo` coverage:** it covers the pools of the GC library (heap, image heap and metaspace), but not the Java-only code cache pools.

## Tests

- **`com.oracle.svm.test.jmx.GCMXBeanTest`** (substratevm) covers:
  - bean layout, collection count and time, pool usage, peak and reset, and the last GC info;
  - the non-heap pools;
  - the consistency of the `MemoryMXBean` with the pools and with `Runtime`.

  It runs in `battery/run_gc_unittests.sh`, and with runtime class loading via `TESTS=com.oracle.svm.test.jmx.GCMXBeanTest bash battery/run_crema_unittests.sh`.
- **`com.oracle.truffle.sl.test.SLCodeCacheMXBeanTest`** (truffle, needs `--macro:truffle`) covers:
  - the code cache manager and pool layout;
  - pool growth when SL functions are compiled at run time, and shrinkage when the GC unloads the code;
  - peak retention and reset.
