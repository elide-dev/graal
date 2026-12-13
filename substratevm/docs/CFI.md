# Control Flow Integrity

Control-flow integrity (CFI) ties the actual control flow of a program to the control flow intended by the programmer.
It enforces the control-flow graph when a code pointer is intentionally or unintentionally compromised.
CFI can harden trusted code against control-flow hijacking attacks or restrict the execution of untrusted code.

Forward-edge CFI applies to indirect calls and jumps.
Backward-edge CFI applies to function returns.
Forward-edge CFI can also apply to returns by converting them into indirect branches.

An equivalence class is the set of valid targets for an indirect control-flow transfer.
The size and number of equivalence classes determine CFI granularity.
Coarse-grained CFI has a small number of large equivalence classes, whereas fine-grained CFI has many classes with fewer entries.

## Software CFI

Native Image implements coarse-grained software CFI with one equivalence class that contains every indirect branch and return target.
The implementation is available on AMD64.
It marks targets with the `endbr64` instruction, which acts as a `nop` when hardware CFI is not enabled.

Before an indirect branch, `AMD64SoftwareCFISubstrateMacroAssembler.validateBranchTarget(Register, boolean)` compares the instruction at the target with `endbr64` and traps if they differ.
For returns, `SubstrateAMD64Backend` emits an `AMD64CFIReturnOp`.
This operation replaces `ret` with a `pop` and `jmp` sequence so the assembler can validate the target before branching.

The assembler emits `endbr64` at function entry points and at basic blocks marked as indirect branch targets.
It also wraps calls with a `PostCallAction` that inserts `endbr64` at each return target.

Native libraries are not necessarily built with software CFI and may not contain `endbr64` markers.
Use the `SW_NONATIVE` CFI mode to skip checks for transitions to and from native code.

## Hardware CFI

Native Image implements backward-edge CFI on AArch64 using pointer authentication codes (PAC).
The method prologue signs the return address in the link register with `paciasp`.
After restoring the original stack pointer, the method epilogue authenticates the return address with `autiasp`.
Authentication failure corrupts the address so that the subsequent return deliberately faults.

### Shadow stacks on Linux AMD64

On Linux AMD64, `-H:CFI=HW` builds an image for Intel CET user shadow stacks (SHSTK).
With a shadow stack, the CPU keeps a second copy of every return address in memory that ordinary stores cannot write, and a `ret` whose address differs from the copy raises a control protection fault (`SIGSEGV` with `si_code` `SEGV_CPERR`).
Indirect branch tracking (IBT) is not used.

The image object carries `GNU_PROPERTY_X86_FEATURE_1_AND = SHSTK` in `.note.gnu.property`.
The linker keeps that property only if every linked object has it, so all static libraries linked into the image must be built with `-fcf-protection=return` (or `full`).
After linking, `ShadowStackFeature` reads the property of the image and fails the build if it is missing, listing the objects and archive members that lack it.
`NONE` and `SW` images are never marked: software CFI returns with `pop` and `jmp`, which a shadow stack does not allow.

The image does not enable the shadow stack itself; the C library does at startup if the executable and every library it loads are marked.
glibc 2.39 and later only does so when asked with `GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK`.
Without an active shadow stack, the image behaves exactly like a `NONE` image, so the same image runs on any machine.

Runtime options control activation:
* `-XX:+ShadowStack`: if no shadow stack is active and the CPU and kernel support one (the `user_shstk` CPU flag), the executable re-executes itself once with `SHSTK` added to the `glibc.cpu.hwcaps` tunable, keeping other tunables. If that is not possible, it prints a warning and continues without a shadow stack.
* `-XX:+RequireShadowStack`: the same, but the process exits with an error if the shadow stack is still not active.

Both can be set at build time with `-R:+ShadowStack` or `-R:+RequireShadowStack`.
Re-executing is needed because glibc locks the shadow stack features at startup, so a running process cannot enable them.
A shared library cannot re-execute its host process; start the host with `GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK` instead.
Crash reports show the state (`Shadow stack (-H:CFI=HW): active`, `inactive`, or `unsupported by the kernel`), and a control protection fault is reported as such.
`grep x86_Thread_features /proc/<pid>/status` shows `shstk` when the shadow stack is active.

All code that Native Image generates returns with `ret` to the address its caller pushed, with one exception: exception dispatch jumps to the handler without returning through the frames in between.
Before that jump, `ExceptionUnwind` pops the shadow stack entries of the skipped frames (`incsspq`), and `AMD64FarReturnOp` jumps instead of returning.
It finds the shadow stack entry of the throwing frame by searching up from the current shadow stack pointer, and checks every further entry against the return address in the corresponding frame.

Deoptimization, and with it runtime compilation and Truffle, is supported.
`-H:CFI=HW` implies `-H:-DeoptPatchReturnAddresses` (AMD64 only): deoptimizable code clears a slot at `sp[0]` in its prologue and checks it after every call with a frame state, and deoptimization marks that slot instead of writing a return address.
When the check finds a mark, the code jumps to the deoptimization stub, which replaces the frame with one or more target frames (one per inlined method).
The stub does not return into the innermost target frame: it pops its own shadow stack entries, pushes one entry for the trampoline `S` per remaining target frame with a `call`, and jumps to the innermost frame.
Each target frame except the innermost returns to its caller through `S`, so every `ret` matches its shadow stack entry.
The real return addresses are kept in a per-thread deoptimization return stack (`DeoptReturnStack`), keyed by the stack pointer of the frame returned into.
`S` takes the address from there and jumps to it only if it is a deoptimization entry point in image code; anything else is a fatal error.
Returns through `S` are therefore checked against the set of deoptimization entry points, not against the exact address: an attacker who can write the deoptimization return stack while materialized frames are live can redirect such a return to another deoptimization entry point, but nowhere else.
The same code runs without a shadow stack, so `-H:-DeoptPatchReturnAddresses` can be tested on any machine.
Continuations whose frames return through `S` are pinned.

Runtime class loading (Crema) and Ristretto are supported.
Ristretto code can deoptimize to the interpreter instead of to image code: then the deoptimization stub does not build target frames, but calls into the interpreter deoptimization entry stub, which jumps to the interpreter entry point with the stack pointer of the caller of the deoptimized frame and its return address in place.
Before that jump, the stub pops the shadow stack entries of the calls since the deoptimization stub was entered, so that the entry of the return into the caller is on top, the same way as the deoptimization exit stub.

Continuations, and with them virtual threads, are supported (`ContinuationShadowStack`).
Yielding copies frames to the heap and resuming copies them back, possibly on another carrier thread, but their return addresses are also on the shadow stack, which user code cannot write.
So each continuation runs on its own small shadow stack, a slot of `-XX:ContinuationShadowStackSize` bytes (default 1 KiB, 128 entries: virtual threads of a typical server park with about 40-55 entries, at most 72 measured), whose entries stay in place while it is frozen:
* Slots are carved out of 2 MiB `map_shadow_stack` mappings (one memory mapping per 2048 slots, so that a million virtual threads stay far below the default `vm.max_map_count` of 65530), with a limit of `-XX:ContinuationShadowStackMaxMappings` mappings.
  The kernel creates a restore token only at the top of a mapping; the tokens of the other slots are created in batches of 64 by mapping scratch shadow stack pages directly below the mapping and walking their token up into the slot with `incsspq`, with signals blocked. Empty mappings are unmapped (four are kept).
* The first mount switches to the free slot with `rstorssp` and `saveprevssp`, which leaves a token on the carrier's shadow stack. A yield switches back to that token, which leaves a token below the frozen entries; resuming switches to it on whatever carrier runs the continuation, checks that the top entry is the return address of the resumed frame, and pops it. Completion leaves the slot empty with a token at its top again, so it can be reused at once. The slot of a continuation that becomes unreachable while frozen is freed by a `Cleaner`, which walks the frozen entries away first.
* Every frame of interruptible code uses at least 16 bytes of stack and exactly one 8-byte shadow stack entry, so on mount the stack overflow boundary is raised to `sp - 2 * (free slot bytes - reserve)`, and the prologue checks are replaced by the in-body check (`StackOverflowCheckImpl`), whose slow path can return. When it fails on a slot, the boundary is first recomputed from the actual shadow stack pointer. A lower boundary holds only for the method that hit it and its callees (after they return, their callers could call methods with smaller frames), so that method then returns through the barrier `B` described below, which restores the boundary of its caller without switching segments (a *bound record*). If the slot is really full, the method that hit the limit is *chained* to the next, larger segment and continues there: its return goes through a barrier `B` that switches back to the previous segment (the address of `B` is pushed with a real `call`, and stack walks translate it with the chain record of the method). The chain is: slot, then a *large* segment of `-XX:ContinuationShadowStackLargeSize` bytes (default 64 KiB, carved out of 16 MiB mappings like slots, sharing their mapping limit), then a *huge* segment of `-XX:ContinuationShadowStackHugeSize` bytes (default half the carrier's stack size; one mapping each, at most `-XX:ContinuationShadowStackMaxHugeMappings`), and finally the shadow stack of the carrier thread.
  Large and huge segments belong to the continuation while methods are chained to them, so it can still yield: the chain records (at most 24 per thread, of which bound records may take 16) are saved with the frozen frames, `B` is replaced by the real return address in the frozen copy, and both are restored when it resumes, together with the stack overflow boundary of the frozen frames (one computed from the stack pointer at the resume would be too low once frames larger than the minimum return). The slow path cannot allocate, so each carrier keeps a spare large and huge segment, refilled before a mount. Only a method chained to the thread's shadow stack (large and huge segments exhausted, or an unmounted spare missing) pins the continuation until it returns. Exception dispatch performs the same switches as `B` when it unwinds past chained methods.
* Native calls with a thread state transition and VM operations (garbage collections) run on the shadow stack of the thread, not on the slot.
* Starting a virtual thread when no slot can be allocated (all `-XX:ContinuationShadowStackMaxMappings` mappings in use) throws an `OutOfMemoryError` from `Thread.start`, and the thread terminates. It does not fall back to running pinned on the carrier: a pinned virtual thread that parks blocks its carrier, so with enough of them all carriers block and the scheduler starves (measured: a hang with 1 or 2 mappings and 20000 parked threads). Continuations used directly (not by a virtual thread) still run pinned on the carrier without a slot.
* Uninterruptible VM code, native calls without a transition, and signal handlers do not check the boundary: they must fit into the reserve of `-XX:ContinuationShadowStackReserve` bytes (default 512 bytes, 64 entries) at the bottom of each segment. If they do not, they overflow into the neighboring slot, which corrupts its entries; its next return then faults with `SEGV_CPERR` (a crash, not a control-flow hijack). See the audit below.

#### Audit of the continuation shadow stack reserve

Measured on Linux 7.0 with glibc 2.43 and an active shadow stack (`ContinuationShadowStackTest.reserveAudit`, `DeoptMaterializationTest.deoptFitsIntoReserve`): each action runs in a virtual thread on a fresh slot, whose memory is zero when it is mapped (earlier slots stay in use, so none is reused), and afterwards the lowest non-zero word of the slot is the deepest entry ever written. *Depth* is counted from the Java frame that starts the action, so it includes checked frames and is an upper bound for the unchecked part. *At the bound* actions run with the slot full (recursion that is chained to the next segment, repeated for one second), where the in-body check leaves exactly the reserve: there the *reserve used* is the reserve minus the distance of the deepest entry from the bottom of the slot.

| Path | Where | Measured (entries of 8 bytes) | Result |
|------|-------|-------------------------------|--------|
| Stack overflow slow path and chaining | `ContinuationShadowStack.stackLimitSlowPath` (stub calling convention, uninterruptible) | at the bound: 8 entries of the reserve used | Fits. |
| Safepoint slow path | `Safepoint` slow path from a poll in a loop, while another thread collects garbage | 9 in total; at the bound together with the stack overflow slow path: 8 entries of the reserve used | Fits. Blocking at the safepoint is a native call with a transition and runs off the slot. |
| Garbage collection, VM operations, native calls with a transition | | 0 | Off the slot: they run on the shadow stack of the thread. |
| Native calls without a transition (`clock_gettime`, `memmove`) and leaf code | `System.nanoTime`, `System.arraycopy` | 10 in total | Fits. |
| Exception dispatch | `ExceptionUnwind` (the unwinder is uninterruptible; creating the exception is checked) | 23 in total | Fits. |
| JFR execution sampling (`SIGPROF`) | `PosixSubstrateSigprofHandler.dispatch`, an uninterruptible stack walk, plus 2 entries the kernel pushes for the signal frame | at the bound, sampled every millisecond for one second: 18 entries of the reserve used | Fits. |
| Segmentation fault handler | `PosixSubstrateSegfaultHandler.dispatch` | by inspection: the kernel's 2 entries plus at most 4 calls before the switch (`MemoryProtectionProvider` if present, `tryEnterIsolate`) | Moved off the slot: the handler switches to the shadow stack of the thread before it prints the crash report (`ContinuationShadowStack.leaveSegmentForFatalError`), which is far deeper than the reserve. It never returns, so it does not switch back. Tested with a fault in a virtual thread. |
| Deoptimization stubs (eager and lazy entry, exit stub) and the deoptimization return trampoline helper | `Deoptimizer.eagerDeoptStub`, `lazyDeoptStub*`, `rewriteStackStub`, `DeoptReturnStack.trampolineTarget` | eager: 19 in total, lazy: 19 to 24 in total (5 of them the frames of the test without deoptimization), materializing 4 frames of which 3 return through the trampoline. At the bound, before the stubs moved off the slot: lazy 158 entries of the reserve used (more than the then default reserve of 1 KiB: the neighboring slot was corrupted). Now 10 entries, the same as the stack walk of the test without a deoptimization | Moved off the slot: the entry stubs construct the deoptimized frame and its content on the shadow stack of the thread (`Deoptimizer.prepareLazyDeoptOffSlot`, `prepareEagerDeoptOffSlot`); only the stack rewriting (`rewriteStackStub`) and the trampoline helper run on the slot. Deoptimization also works when the deoptimized frame is chained to the next segment, or below a chained frame (eager and lazy, returns and exceptions through the barrier). |
| Other `@Uninterruptible` code (thread state transitions, monitor and park fast paths, allocation slow paths up to their transition) | | included in the paths above | They are called from checked frames, and either return quickly or reach a transition, after which the code runs off the slot. |
| Foreign signal handlers | handlers that native libraries (JNI, Panama) install for signals that can arrive while a continuation runs | not bounded | Documented limitation: a signal handler runs on the shadow stack that the interrupted code used, and the kernel has no alternate shadow stack (like `sigaltstack`). A handler deeper than the reserve corrupts a neighboring slot (a later `SEGV_CPERR` crash). Increase `-XX:ContinuationShadowStackReserve` for such libraries (the reserve lowers the depth that fits into a slot before chaining, not correctness). |

`-XX:ContinuationShadowStackReserve` can be raised up to half of `-XX:ContinuationShadowStackSize`. The diagnostic option `-XX:ContinuationShadowStackCheckReserve=<bytes>` (off by default; costs a load and a branch in the slow paths only) verifies at every stack overflow and safepoint slow path that the code that called it stays that many bytes above the bottom of its segment, and fails with a fatal error naming the shadow stack pointer and the segment otherwise; set it to the reserve to check that checked code called from checked code never enters the reserve. Checked code that unchecked code calls at the bound runs in the reserve legitimately (for example the allocation in the stack walk that fills in the stack trace of an exception thrown at the bound: it checks the bound and chains from there if needed), so a canary of the full reserve fires there; the tests use the reserve minus 256 bytes for the reserve audit. With the default of 512 bytes, the largest measured use (18 entries, 144 bytes) leaves a margin of 3.5x.

The following features are not supported with `-H:CFI=HW` yet; the build fails if they are enabled (see `ShadowStackLimitations`):
* Layered images: every layer would need the same marking and check.

Other control transfers were audited and keep calls and returns paired:

| Path | Where | Result |
|------|-------|--------|
| PLT/GOT calls (`-H:+EnablePLTGOT`) | `AMD64PLTStubGenerator`, `AMD64MethodAddressResolutionDispatcher`, `AMD64ExitMethodAddressResolutionOp` | Stubs only jump; the resolver leaves its frame and tail-jumps to the resolved method. Supported. |
| Foreign function upcalls and downcalls | `AbiUtils` (upcall trampoline), downcall stubs compiled by Graal | The trampoline jumps to the upcall stub; stubs use `call` and `ret`. |
| Tail calls | `AMD64ReturnOp` with a tail call target | Leave the frame, then jump: the caller's return address stays in place. |
| JNI trampolines | `SubstrateAMD64Backend.createJNITrampolineMethod` | Jump through a register. |
| Return address writes | `FrameAccess.writeReturnAddress` | Only called by `Deoptimizer` with return address patching, which `-H:CFI=HW` turns off. Without it, only the deoptimization stubs write their own return address. `WriteReturnAddressNode` has no callers. |
| Deoptimization | `Deoptimizer`, `DeoptExitStubContext`, `DeoptReturnStack` | Entered by a jump from the post-call check; the exit stub pops its shadow stack entries, pushes `S` with `call`, and jumps to the innermost target frame. Target frames return through `S`, which validates the real return address. |
| Interpreter stubs (Crema) | `AMD64InterpreterStubs`: enter stub and its trampolines, leave stub, JNI and foreign function upcall stubs, native downcall stub | Ordinary calls and returns; the enter and vtable trampolines only jump. The leave stub's frame size word at `sp[0]` is not a deoptimization slot (interpreter stubs never get one). |
| Bytecode handler dispatch (Crema) | `AMD64ReturnOp` with a tail call target | Tail jumps, as above. |
| Interpreter deoptimization entry (Ristretto) | `Deoptimizer`, `RistrettoDeoptimizedInterpreterFrame`, `InterpreterEntryPointStubFrameContext` | Reached through calls from the deoptimization stub; the stub writes back the return address into the caller of the deoptimized frame, pops the shadow stack entries down to the one recorded in the deoptimization stub (`DeoptReturnStack.exitShadowStackPointerTL`), and jumps to the interpreter entry point. The return address must not be `S` (checked). |
| On-stack replacement and exceptions (Ristretto) | `RistrettoOSRSupport`, `ExceptionUnwind` | OSR enters compiled code with a call; exceptions out of and into interpreted frames use ordinary exception dispatch. |
| Stack pointer writes and far returns | `WriteStackPointerNode`, `KnownIntrinsics.farReturn` | Used by continuations (each far return pops the entries of the frames it skips, or switches shadow stacks, see above), the chaining of deep continuation frames, and exception dispatch (handled as described above). |
| Isolate and thread entry and exit | `CEntryPointSnippets`, `PosixPlatformThreads` | Ordinary calls and returns; threads end by returning from their start routine, never with `pthread_exit` or `longjmp`. |
| Signal handlers | `PosixSubstrateSegfaultHandler`, `PosixSubstrateSigprofHandler` | Read the signal context and never change the instruction pointer. The kernel saves and checks the shadow stack around handlers. |
| Stack overflow | `StackOverflowCheckImpl` | Checked in method bodies with continuations (in prologues otherwise); throws through ordinary exception dispatch. |

#### Measured shadow stack behavior

Recorded for the planned support of deoptimization and continuations (elide-dev/graal#337), on an AMD Zen 5 CPU with Linux 7.0 and glibc 2.43 (`GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK`):
* A `call` to the next instruction (`call +0`) does not push onto the shadow stack; a `call` with a non-zero displacement pushes 8 bytes. Code that must push an entry uses a non-zero displacement.
* `map_shadow_stack` with `SHADOW_STACK_SET_TOKEN` succeeds for a mapping directly below an existing shadow stack, and adjacent shadow stack mappings merge into one VMA.
* `rstorssp` on a restore token followed by `saveprevssp` switches to the new shadow stack and leaves a restore token for the old one. A consumed token cannot be used again (`SEGV_CPERR`), and `saveprevssp` or `rstorssp` on a word that is not a token faults.
* Walking a shadow stack with `incsspq` commits its pages. A signal handler uses 32 bytes of the current shadow stack.
