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

To opt in to experimental host compilation before the first guest call, annotate a Bytecode DSL root with `@GenerateAOT` and set `enableQuickening = false` in `@GenerateBytecode`.
Use boxed values and leave yielding, tag instrumentation, and tail call handlers disabled.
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
A return value of `false` means the runtime could not install code for every target.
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
