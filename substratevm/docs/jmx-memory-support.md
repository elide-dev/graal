# JMX memory and GC MXBeans on Native Image (Shenandoah, Serial)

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

## G1 (not in this fork)

Upstream also adds G1 GC beans and heap pools (GR-15504). They need new `svm_g1gc_*` functions in the G1
library. EE images link Oracle's G1 library, whose interface (250502) does not have them, so this fork
does not register them: G1 still has no GC beans and only the code cache pools. Its G1 library builds the
HotSpot memory pools internally because the shared serviceability code requires them, but does not export
them.

## Serial and Epsilon (added)

- **New non-heap pools**, each managed by `image heap manager` or `metaspace manager`:
  - `image heap (read-only)` and `image heap (writable)`, summed over all image layers. They report init = used = committed = max.
  - `auxiliary image heap`, on Linux and Darwin. It is 0 unless an auxiliary image is loaded.
  - `metaspace` (with `-H:+RuntimeClassLoading`). It reports the metaspace chunk bytes, init 0 and max = the reserved size.
- **`MemoryMXBean.getNonHeapMemoryUsage()`:** used and committed now include these pools. Before, they were the code cache total only. Init and max stay undefined (−1).
- **Unchanged:** heap usage, the heap pools, the GC beans (`getLastGcInfo()` is still `null`) and `Runtime`.

## Code cache (all GCs, fixed)

- **Peak reset:** `resetPeakUsage()` of the two `runtime code cache` pools set the peak to 0. It now sets the peak to the current usage, as the `MemoryPoolMXBean` specification requires.
- **Size accounting:** this fork already records the accounted sizes per `CodeInfo` and recounts them
  after installation (`RuntimeCodeInfoMemory.updateSizeCounters`), so upstream's equivalent change is not
  taken.

## Not supported yet

- **Usage and collection-usage thresholds:** all pools report them as unsupported.
- **GC notifications** and **buffer pools**.
- **Generational Shenandoah:** its heap pools keep HotSpot's semantics (committed is the used regions of each generation, and each pool's max is the heap max). The pools therefore don't add up to the heap usage.
- **`GcInfo` coverage:** it covers the pools of the GC library (heap, image heap and metaspace), but not the Java-only code cache pools.

## Tests

- **`com.oracle.svm.test.junit.nativeimage.jmx.GCMXBeanTest`** (substratevm, `native-unittest`) covers:
  - bean layout, collection count and time, pool usage, peak and reset, and the last GC info;
  - the non-heap pools;
  - the consistency of the `MemoryMXBean` with the pools and with `Runtime`;
  - basic non-zero values and collection counts that increase after `System.gc()`.

  The tests are skipped with G1 (see above).
