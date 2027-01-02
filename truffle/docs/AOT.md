---
layout: docs
toc_group: truffle
link_title: Truffle AOT Compilation
permalink: /graalvm-as-a-platform/language-implementation-framework/AOT/
---
# Truffle AOT Tutorial

Many statically compiled languages, like C are designed to be compilable without prior execution.
By default, Truffle first interprets code before it is compiled.
In order to improve warmup speed of static languages AOT compilation can be supported.
The following tutorial describes how to support Truffle AOT in your language, how to trigger and test it.

## Language Support

In order for languages to support AOT compilation the language needs to implement the [RootNode.prepareForAOT()](https://www.graalvm.org/truffle/javadoc/com/oracle/truffle/api/nodes/RootNode.html#prepareForAOT--) method.
The language implementation can indicate support for AOT by returning a non `null` value in this method.
The goal for implementing a root node for AOT is to prepare all the AST nodes such that they no longer deoptimize when they are compiled without prior execution.

Typical actions performed in an implementation of this method are:

* Initialize local variable types in the FrameDescriptor of the root node. If a language uses local variables and their types are known, then this information must be provided to the FrameDescriptor. This step can often be done already during parsing.
* Compute the expected execution signature of a root node and return it. This step requires the parser to infer expected types
for arguments and return values.
* Prepare specializing nodes with profiles that do not invalidate on first execution. Truffle DSL supports preparation of specializing nodes for AOT. See the example AOT language for details.

### Trigger AOT compilation

AOT compilation can be triggered and tested by using the `--engine.CompileAOTOnCreate=true` option.
This will trigger AOT compilation for every created call target with a root node that supports AOT compilation.
A root node supports AOT compilation if it returns a non null value in [RootNode.prepareForAOT()](https://www.graalvm.org/truffle/javadoc/com/oracle/truffle/api/nodes/RootNode.html#prepareForAOT--).
Note that enabling this flag will also disable background compilation which makes it not suitable for production usage.

### Example Usage

Use the following documented and executable Truffle language as inspiration for AOT support:
[AOT Tutorial](https://github.com/oracle/graal/blob/master/truffle/src/com.oracle.truffle.api.dsl.test/src/com/oracle/truffle/api/dsl/test/examples/AOTTutorial.java)

The example is executable as mx unittest using `mx unittest AOTTutorial`.

## Preparing Bytecode DSL Roots on GraalVM

To opt in, annotate a Bytecode DSL root with `@GenerateAOT`.
You can enable tail call handlers. You can also enable tag instrumentation and prepare roots with source information alone.
Preparation declines roots with materialized tags. Attaching a probe invalidates compiled code that depends on the absence of tags.
Leave built-in yielding disabled.
You can declare custom `@Yield` operations. Select only functions that do not emit them.
If you select a suspending function, preparation reports the operation and its bytecode index before publishing the prepared node.
You can enable the uncached interpreter for ordinary execution.

Finish linking before you request compilation.
If you link after creating the call targets, leave automatic compilation on creation disabled.
This fork exposes the experimental `TruffleRuntime.compileAOT` method for this purpose.
For example, if `entry` calls `sum`, pass both linked `RootCallTarget` instances before either executes.

```java
boolean installed = Truffle.getRuntime().compileAOT(entry, sum);
```

Include all members of recursive groups in the same request.
The runtime visits each target once by identity in the order you supply.
It prepares every target before submitting any compilation, then waits even when background compilation is enabled.
The request does not execute guest code to discover callees.
Keep exclusive ownership of the targets until the request returns.
You can retry after fixing an unresolved link.
After all compilations finish, the runtime checks each target for valid compiled code.
If a target lost an assumption while another compilation was pending, the request returns `false` when it finds the invalidated target.
Even after a successful request, replacing a linked function can invalidate compiled callers before the first call.
Ordinary calls remain available.

The generated root prepares a cached interpreter with a generic signature.
Branches with no observations keep both outcomes reachable.
The generated code initializes operation caches from metadata such as constant operands.
Cache initializers run during preparation, so keep them free of guest effects.
For caches that need guest arguments, provide a generic replacement or explicitly exclude the specialization from AOT.

For a direct call, capture the target and its version assumption together in one immutable binding.
Cache the binding from a constant link operand, check its assumption in the specialization, and create a direct call node from that binding.
Invalidate the old assumption when you replace the target.
If a link cannot resolve, throw from the initializer.
The root reports the instruction and keeps its previous interpreter so you can finish linking and retry.
Preparation is per root, so a failure does not roll back other roots.

The compiler test `BytecodeDSLPreparationTest` demonstrates the linked call, a counted loop, and target replacement.

### Optional representation facts

A root can implement `BytecodeAOT.Provider` to describe the values its language accepts.
Use the locals and instructions supplied to the callback.
For example, a language that guarantees integer loop counters can request primitive storage for each counter.

```java
@Override
public void prepareBytecode(BytecodeAOT facts) {
    for (var local : facts.locals()) {
        if ("counter".equals(local.getName())) {
            facts.local(local, FrameSlotKind.Int);
        }
    }
}
```

Enable the corresponding `boxingEliminationTypes` in `@GenerateBytecode`.
Use `facts.operand(instruction, index, kind)` to describe a dynamic input.
The planner matches producer and consumer representations in bytecode order and selects them backwards from uses.
A conditional merge needs compatible producers on both paths.
Stores to a logical local use the same representation on entry and on the loop backedge.
Missing or unsupported representations can stay boxed.
A type change uses the interpreter's normal widening path.

Use `facts.condition(branch, value)` only for a proven condition.
If a fact depends on a binding, pass its version assumption as the last argument to `local`, `operand`, or `condition`.
Invalidate the assumption before changing the binding.
Compiled code depends on the assumption and the next entry discards the stale plan.
For a likelihood estimate, use `facts.probability(branch, 0.9)`.
Both outcomes remain reachable.
Conflicting facts fail preparation before publication.

### Bytecode roots in a native executable

The generated shadow has an independent frame descriptor, instruction array, operation children, local tags, profiles and caches.
It stays outside the live root's split-clone list.
The roots share read-only parse metadata and constant operands, including links with explicit invalidation.
Keep guest receivers, threads, active frames and context-specific values out of constants and cache initializers.
The runtime checks for shared adoptable nodes before preparing the copy.
A failed link or unsupported operation leaves the live root available for ordinary execution.
Use `-H:+TruffleAOTPrintSummary` to inspect the reason for a skipped root.

Run these commands from the `substratevm` suite for the linked fixture.
Each run starts a fresh process with runtime compilation disabled.
The control builds a separate executable with the image tier disabled.

```shell
mx build --build-logs=silent
mx truffle-linked-aot-tests -Ob
mx truffle-linked-aot-tests --control -Ob
```

## AOT Tier

The AOT tier compiles AOT-prepared *shadow* copies of shared call targets at Native Image build time.
A shadow is a clone of a call target's root node that is prepared and compiled before the target has ever run, while the live root node stays untouched.
At run time the AOT-compiled shadow code runs from the very first call, so an application skips the interpreter for that call target.
The runtime counts calls and loop iterations against `engine.AOTTierThreshold` and, once the threshold is reached, unlinks the AOT code and hands the call target over to the interpreter, which then warms up towards the just-in-time (JIT) compiler as usual.
The threshold is checked only when the call target is called, and AOT code has no on-stack replacement (OSR), so a single long-running activation stays in the AOT code until it returns.

For example, an engine option controls when the hand-over happens:

```shell
--engine.AOTTierThreshold=5000
```

### Preparing a Language for the AOT Tier

A root needs an independent copy and an implementation of [RootNode.prepareForAOT()](https://www.graalvm.org/truffle/javadoc/com/oracle/truffle/api/nodes/RootNode.html#prepareForAOT--).
The default `cloneForAOT()` calls `cloneUninitialized()` if supported, or clones the tree if `isCloningAllowed()` returns `true`.
The Bytecode DSL generates its own implementation for `@GenerateAOT` roots.

Override `cloneForAOT()` if the default copy would share mutable speculative state with the live root.
For example, a root whose only child is a function body can use `copyWithFrameDescriptor()` to isolate frame slot kinds.
The helper makes a shallow copy, so replace every adoptable child before returning it.

```java
@Override
protected RootNode cloneForAOT() {
    FunctionRootNode copy = (FunctionRootNode) copyWithFrameDescriptor();
    copy.body = NodeUtil.cloneNode(body);
    return copy;
}
```

Returning `null` from `cloneForAOT()` opts the root node out of the AOT tier.
The runtime calls `cloneForAOT()` only for a call target that has never executed.

The runtime checks the copy, and leaves a root node out of the AOT tier, unchanged, in the following cases:

* `cloneForAOT()` or `prepareForAOT()` throws an exception. The build summary reports the exception.
* The copy is the live root node, or shares an adoptable node with it. Nodes that are never adopted, for example uncached nodes, may be shared.
* `prepareForAOT()` changed the kind of a frame slot of, or added a slot to, a `FrameDescriptor` that the copy shares with the live root node. The runtime restores the slot kinds.

### Profiles in the Shadow

The shadow is compiled without ever running, so a profile that is still in its uninitialized state when it is compiled would fold into an invalidating deoptimization the first time compiled code takes the profiled path, for example on the first guest exception, permanently unlinking the AOT code.
To avoid this, the runtime starts some of the shadow's profiles in their generic state:

* The argument, return, and exception profiles of the shadow's call target, and the exception profiles of the call nodes in its AST, start generic. So the argument and return types of the `ExecutionSignature` that `prepareForAOT()` returns are not trusted by the shadow's compiled code.
* Every `com.oracle.truffle.api.profiles.Profile` instance referenced from a non-inlined `NodeCloneable` field of a node in the shadow's AST is replaced by a disabled copy, so a profile instance shared with the live AST, or with any other AST, is not changed.

Any other speculative state of the shadow, for example an inlined profile or a `CompilationFinal` field that is otherwise initialized only on first execution, is the responsibility of `prepareForAOT()`.
Truffle DSL already disables the profiles of cached values when it prepares a node for AOT.
If such state is still uninitialized when the shadow's compiled code first reaches it, the code deoptimizes and the target's AOT code is unlinked permanently, once.
The result of that call is still correct; the call target simply moves to the interpreter, and from there warms up to the JIT compiler like an ordinary call target.

The live abstract syntax tree (AST) is never prepared for AOT at build time.
AOT preparation state is sticky, and preparing the live AST would lower its JIT peak performance once it eventually warms up.

### Frames of AOT Code

In frames of AOT code, `FrameInstance.getCallTarget()`, `Node.getRootNode()`, and `TruffleStackTraceElement.getTarget()` return the shadow, not the live call target.
Like a split call target, the shadow is a different object with equal source sections.
A language that compares call targets or root nodes by identity, for example to find its own frames in a stack walk, must compare them in a way that also matches the shadow.

See [Truffle Build-Time Compilation](../../docs/reference-manual/native-image/TruffleBuildTimeCompilation.md) for the build options, registering sources for pre-initialization, and diagnostics.
