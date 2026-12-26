---
layout: docs
toc_group: tools
link_title: Debug Adapter Protocol
permalink: /tools/dap/
---

# Debug Adapter Protocol

GraalVM supports debugging of guest language applications, written in any of the supported languages (JavaScript/TypeScript, Python, R, or Ruby), and provides a built-in implementation of the [Debug Adapter Protocol (DAP)](https://microsoft.github.io/debug-adapter-protocol/).
By definition, Debug Adapter Protocol is to standardize the "communication" between the debugging component and a concrete debugger or runtime.
This allows you to attach compatible debuggers such as Visual Studio Code (VS Code) to GraalVM.

To open a debugger port serving Debug Adapter Protocol, you need to pass the `--dap` option to the command line launcher.
The usage of Debug Adapter Protocol is similar to the existing [Chrome DevTools Protocol implementation](chrome-debugger.md) in the GraalVM runtime:
* `--dap.Suspend=false`: disable the execution suspension at first source line, enabled by default.
* `--dap.WaitAttached`: do not execute any source code until debugger client is attached. The default is false.
* `--dap=<[[host:]port]>`: start the debugger on a different port than default (`<host>:4711`).

The DAP server supports successive debugger connections to the same polyglot engine, with one active session at a time.
Disconnecting an attached debugger leaves the application running and releases the session's breakpoints and debugger state.
Another debugger can attach without restarting the application or replacing its engine.
If a second debugger connects while one is attached, it receives an error response to its first request and is disconnected.
The attached session is not affected.
The `--dap.Suspend` and `--dap.WaitAttached` options apply to startup, not to subsequent sessions.

When you embed GraalVM and install a `MessageTransport` with `Engine.Builder.serverTransport` or `Context.Builder.serverTransport`, the DAP server first offers the transport the URI `ws://<host>:<port>/dap`, as the [Chrome DevTools Protocol implementation](chrome-debugger.md) does.
If the transport accepts the URI, each text message carries one DAP message body without the `Content-Length` header, and no socket is opened.
If the transport returns `null`, the DAP server listens on the socket as usual.
If the transport vetoes the URI, the DAP server reports an error and does not start.
The transport receives one endpoint at a time.
After a debugger disconnects and its session is cleaned up, the DAP server offers the transport a new endpoint at the same URI for the next debugger.
While a debugger is attached, the transport has no endpoint for a second debugger, so the transport decides whether to refuse or queue it.
Messages that arrive on an endpoint after it is closed are discarded and do not reach later sessions.

Then you need a DAP client to connect to the open DAP port. VS Code will be used as an example.

1&#46; Save this Node.js application in a file named _App.js_:
```javascript
const express = require('express')
const app = express()
const port = 3000

app.get('/', (req, res) => {
  res.send('Hello World!')
})

app.get('/neverCalled', (req, res) => {
  res.send('You should not be here')
})

app.get('/shutdown', (req, res) => {
  process.exit();
})
app.listen(port, () => console.log(`Example app listening on port ${port}!`))
```

2&#46; Install the `express` module dependency in the directory where you saved the file:
```shell
$JAVA_HOME/bin/npm install express
```

3&#46; Run the application with DAP enabled:
```shell
$JAVA_HOME/bin/node --dap App.js
[Graal DAP] Starting server and listening on localhost/127.0.0.1:4711
```

4&#46; Start VS Code, freshly installed without any extensions:
```shell
code .
```
5&#46; Open the App.js source in VS Code, and put a breakpoint, for example, at line 6 (`res.send('Hello World!')`).

6&#46; Navigate to View > Run to create a launch configuration (Ctrl+Shift+D):
![Create a Launch Configuration](img/create_launch_json.png)

7&#46; Then create the _launch.json_ file with the following content:
```json
{
    "version": "0.2.0",
    "configurations": [
        {
            "name": "Attach",
            "type": "node",
            "request": "attach",
            "debugServer": 4711
        }
    ]
}
```

8&#46; Start debugging (F5).
When debugging a guest language application from VS Code, a user can choose a protocol to use by setting the protocol attribute in the corresponding debug configuration to either `chromeDevTools` or `debugAdapter`.
To connect to the open DAP port in this scenario, the content of the _launch.json_ should be:

```json
{
    "version": "0.2.0",
    "configurations": [
        {
            "type": "graalvm",
            "request": "launch",
            "name": "Launch Node App",
            "outputCapture": "std",
            "protocol": "debugAdapter",
            "program": "${workspaceFolder}/App.js"
        }
    ]
}
```

The advantage of using Debug Adapter Protocol over Chrome Dev Tools is that (1) it is 'native' to Visual Studio Code (VS Code), meaning it does not require any intermediate translation, and (2) that it supports multithreading, which can be particularly useful to debug, for example, a Ruby application.

## Configure Source Path Mappings

Use source path mappings when the debugger client and the GraalVM runtime access the same sources through different paths.
You can configure mappings in either a `launch` or an `attach` configuration.

The `pathMappings` property accepts the debugpy array syntax.
Each entry maps a client-local `localRoot` to a `remoteRoot` used by the runtime:

```json
{
    "request": "launch",
    "pathMappings": [
        {
            "localRoot": "${workspaceFolder}/src",
            "remoteRoot": "/opt/application/src"
        }
    ]
}
```

The Xdebug object syntax maps each runtime root key to a client-local root value:

```json
{
    "request": "attach",
    "pathMappings": {
        "/opt/application/src": "${workspaceFolder}/src",
        "/opt/libraries": "${workspaceFolder}/libraries"
    }
}
```

For a single direct mapping, set `localRoot` and `remoteRoot` at the top level:

```json
{
    "request": "attach",
    "localRoot": "${workspaceFolder}",
    "remoteRoot": "/opt/application"
}
```

The server translates client-local paths to runtime paths for path-based breakpoint, breakpoint-location, and source requests.
It translates runtime paths to client-local paths in loaded-source events, loaded-source responses, and stack traces.
Trailing path separators do not affect matching.
Windows drive-letter roots (such as `C:\work`) and Universal Naming Convention (UNC) roots (such as `\\server\share` or `//server/share`) match without regard to case.
For these roots, `/` and `\` are interchangeable separators.
The server recognizes Windows syntax independently on each side of a mapping, regardless of its own operating system.
Other roots remain case-sensitive.
A root matches either the complete path or a whole directory prefix, so `/opt/app` does not match `/opt/application`.
When multiple roots match, the longest root takes precedence.
You can combine `pathMappings` with the top-level `localRoot` and `remoteRoot` pair.
If matching roots have the same length, the top-level pair takes precedence.
Paths that do not match a configured root remain unchanged.
When path mappings are configured, a source receives a `sourceReference` only if its runtime path does not match a mapped remote root.
A source that matches a mapping is returned with the mapped client path, even when the runtime cannot verify its readability.
This also applies to sources cached before the `launch` or `attach` request supplies mappings.

> Note: Paths for sources with a positive `sourceReference` remain unchanged.
> The client must retrieve these sources with a DAP `source` request that specifies the source reference.

## Replay a Development Session

Use the replay instrument and Debug Adapter Protocol (DAP) server to inspect a failing run of a deterministic, single-threaded guest.
A backward step reconstructs guest values in a fresh context on the same engine.
The debugger starts at the nearest usable checkpoint before the target or replays from entry.
The instrument and reverse commands are opt-in.

### Record a JavaScript or Python Script

Run the following commands from the checkout root with `JAVA_HOME` set to the development JDK.
Set `GUEST_CLASSPATH` to the matching GraalJS and GraalPy language JARs, Python resources, and their dependencies, including the regex engine, profiler, and shaded libraries.
Use regular JAR files in class path order.
The [release check](../../ci/elide/check-guest-release.sh) lists the Maven artifacts.

```shell
mx -p tools build --build-logs=silent --dependencies DAP,TRUFFLE_REPLAY,TRUFFLE_RUNTIME
export CLASSPATH="$(mx -p tools classpath DAP TRUFFLE_REPLAY TRUFFLE_RUNTIME):$GUEST_CLASSPATH"
printf '%s\n' 'let value = Number(readline())' 'value += 1' 'print(value)' > demo.js
printf '41\n' | ci/elide/replay-program.sh record demo.js demo.rpl
ci/elide/replay-program.sh replay demo.js demo.rpl
ci/elide/replay-program.sh debug demo.js demo.rpl 4711
```

The first command that runs the guest prints `42` and saves a capture.
The next run checks the result without reading live input or printing the guest output.
Attach a DAP client to `127.0.0.1:4711`, set a breakpoint on line 3, and send `configurationDone`.
Continue to the breakpoint, inspect `value`, and send `stepBack` to see `41` before the increment.
Send `next` to see `42` again.
Omit the port to have the launcher print an available loopback address.
For Python, use a `.py` file and `input()` in place of JavaScript's `readline()`.

Use a new capture path and a trusted script.
The capture includes standard input and output and may contain private data.
Keep the same canonical script path, contents, launcher, JDK version, and ordered JAR contents for playback.
The launcher limits the recording to 64 MiB and retains the most recent 65,536 statement positions while debugging.
A guest failure is a recordable outcome.
The launcher checks the failure location and message on playback and exits with status 1 for a reproduced failure, 0 for success, and 2 for a launcher or replay error.

The launcher supplies guest clocks, ordinary random seeds, and standard streams.
Python sleep advances virtual time.
The launcher runs from entry on each seek and does not enable guest file access, sockets, native extensions, or general host access.
System entropy, external schedulers, `asyncio` event loops, and concurrent guest threads are outside this mode.
Use an explicit host adapter for asynchronous work.

### Test the Debug Adapter

To try the SimpleLanguage example, run these commands from the _tools_ directory with the JDK configured for this checkout.

```shell
mx build --build-logs=silent --dependencies TRUFFLE_RUNTIME,DAP_TEST,TRUFFLE_REPLAY_TEST,NATIVEBRIDGE,TRUFFLE_ISOLATE
mx unittest DAPMessageTransportTest#stepBackAcrossLoopMutation
```

The test reads a line, prints it once, and pauses after each increment in a loop.
It uses `stepBack` to inspect the previous value, `next` to repeat the increment, and `reverseContinue` to return to the preceding debugger statement.
It also loads the serialized input log into a fresh context and checks that playback consumes the log without writing to the sink.

### Embed the Replay Controller

Include the `DAP` and `TRUFFLE_REPLAY` distributions alongside your guest language.
The Elide Maven coordinates are `org.graalvm.tools:dap-tool` and `org.graalvm.truffle:truffle-replay`.
Use the same version for the tools, runtime, and guest languages.
Create the replay execution before starting the DAP server so its statement probe runs first.
Use the programmatic launcher below on an engine with no existing DAP server.
The launcher uses the engine's message transport if one claims the endpoint, or listens on the specified socket.
Attach a DAP client to resume from the initial suspension.

```java
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.tools.dap.replay.ReplayController;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

class ReplayExample {
    static void debug(Source source, String revision) {
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 4096);
            ReplayController.Launcher launcher = engine.getInstruments().get("dap")
                    .lookup(ReplayController.Launcher.class);
            launcher.start("127.0.0.1:4711", new ReplayController() {
                public boolean prepareSeek(Command command, int threadId, SuspendedEvent event) {
                    return switch (command) {
                        case STEP_BACK -> execution.stepBack(event);
                        case REVERSE_CONTINUE -> execution.reverseContinue(event);
                    };
                }

                public boolean shouldStop(SuspendedEvent event) {
                    return execution.shouldStop(event);
                }
            });

            var identity = new Recording.Identity(source.getName(), revision, engine.getVersion());
            var writer = new Recording.Writer(identity, 16 * 1024 * 1024);
            HostEffects effects = HostEffects.record(writer);
            execution.runWithContextFactory(effects, shared ->
                    Context.newBuilder(source.getLanguage()).engine(shared)
                           .in(effects.inputStream(System.in))
                           .out(effects.outputStream((byte) 1, System.out))
                           .err(effects.outputStream((byte) 2, System.err))
                           .build(), context -> context.eval(source));
        }
    }
}
```

The example retains 4,096 recent statement positions for source and input checks.
`stepBack` selects the previous statement at the same or a shallower call depth.
`reverseContinue` selects the preceding observed breakpoint hit.
At the beginning of history the request fails and the current stop remains available.
After a successful seek, request a new stack trace and new variable references.
Replay sessions route guest output through the recorder and disable the adapter's separate console listener.
Keep the breakpoints and program fixed during replay.
Use a simple local or global variable name for a watch.
By default, replay sessions support unconditional source breakpoints and read-only watches.
The 16 MiB budget limits the serialized recording size.
A rewind reads the recorded prefix and resumes live recording at its end.

Only operations routed through `HostEffects` participate in recording.
The example wraps standard input, output, and error.
Route other inputs, external writes, and asynchronous completion delivery through explicit adapters.
Guest-native clocks, random values, and direct host calls can change the replay or repeat effects.
For offline playback, save `writer.finish().toByteArray()` after execution and use `Recording.read(bytes, identity).cursor()` with `HostEffects.replay(cursor)`.
Call `effects.verifyComplete()` on the playback adapter when using it outside the execution controller.

### Evaluate Expressions During Replay

To enable conditional breakpoints, function breakpoints, hit counts, logpoints, expressions, and variable edits, override `ReplayController.supportsEvaluation()` to return `true`.
Only enable this mode when your input adapters can isolate debugger effects.
Implement these controller methods on the guest thread.

* In `beginEvaluation()`, call `execution.beginEvaluation()` and switch your input adapters to live values outside the recording.
* In `endEvaluation()`, restore the previous adapters and call `execution.endEvaluation()` in a `finally` block.
  Balance nested calls even if guest evaluation fails.
* In `shouldStop(SuspendedEvent event, boolean breakpointHit)`, return `execution.shouldStop(event, breakpointHit)` so only matching breakpoints enter the history.
* In `isSideEffectFree(String expression)`, return `true` only for expressions your language guarantees cannot modify state.
  This includes expressions in conditions and logpoints.
  Variable edits and all other expressions disable reverse commands for the rest of the session, even if evaluation throws after a write.

The adapter checks conditions on the suspended frame, using the same guest evaluation rules as a watch.
Hit counts restart after a successful seek.
Use replay from entry for hit counts because a checkpoint can skip earlier hits.
Logpoints produce console output during live execution and remain silent while seeking.

### Replay Language Initialization

If an embedder supplies guest clocks or random seeds, the language can consume them while building the context.
Use `ReplayExecution.runWithContextFactory` with an active recording to rewind those inputs before each context is created.
The factory receives the shared engine and must return a fresh context using it.
The guest action can evaluate the source and drain scheduled callbacks on the guest thread.
Replay closes the context after each attempt and verifies that a return or guest exception consumed the recorded prefix.

For a virtual clock, record the initial epoch once with `effects.scalar(0, clock::epochNanos)`.
Start each attempt with the recorded epoch and a fresh elapsed-time counter.
Advance that counter on guest sleep and timer delivery.
For ordinary pseudorandom generators, record the initial seed and each implicit reseed with distinct operation IDs for each language.
Keep generator creation and callback delivery in the same order on every attempt.
Leave host deadlines and secure randomness independent.

The [GraalJS and GraalPy replay test](../../ci/elide/GuestReplay.java) uses both language initializers on one engine.
It checks local values across backward steps, reverse continue, and playback of a serialized recording.
Run it with the matching Truffle runtime, replay instrument, and Elide language builds on the class path.

### Record Asynchronous Effects

Route the embedder's clock, random seed, I/O, and task delivery through a single `HostEffects` instance per execution.
Use `read` and `write` with stable request bytes containing the operation and arguments.
Call `submit` for each asynchronous request and assign a unique ID while it is outstanding.
Call `completion` on the guest thread when the event loop delivers the result or error.
Playback returns the recorded IDs and delivers completions in the recorded order.
It checks requests before advancing and rejects duplicate IDs, unexpected completions, and unfinished requests.
The launcher leaves host I/O outside these adapters disabled.
A multithreaded implementation would also need stable thread identities, scheduling decisions, synchronization and wakeup order, and a model for shared-memory reads.

The [asynchronous fixture](../../ci/elide/AsyncReplay.java) submits requests 1 and 2, completes 2 before 1, and writes 45 once before throwing.
The [DAP client](../../ci/elide/check-async-replay.py) reopens the capture in a separate process with all live services disabled.
It checks that both references show 10 on line 7 and 30 on line 8.
Two visits to line 8 straddle the same `await` and have different next event indexes, 8 and 11.
The loop on line 11 shows 42, 43, and 44.
Reverse continue from the exception on line 14 returns to the write on line 13.
Forward execution reproduces the same failure without writing again.
Changing the write arguments fails at event 11.

### Accelerate Backward Steps Between Turns

For an event loop with explicit state, use `ReplayExecution.runWithCheckpoints` instead of `runWithContextFactory`.
The context factory initializes the same program on every attempt.
The guest action receives `null` at entry or a private copy of the saved bytes.
Restore every mutable value that can affect subsequent turns, including the scheduler queue and any guest random generator or clock state.
Offer a checkpoint only after a top-level guest call returns, with no active guest frames.
An arbitrary paused stack or live JavaScript or Python object graph cannot be saved with this interface.
Use replay from entry if you cannot reconstruct the state completely.

The [turn example](../../ci/elide/ReplaySeek.java) stores the next turn and the running total in eight bytes.
A supplier encodes the state only when the requested statement interval has elapsed and the cache can fit the metadata.
The cache copies the bytes, the depth index, the previous breakpoint position, the next unread input position, and outstanding request IDs.
It keeps no guest objects or contexts.
Before restoring the input position, the controller checks that initialization consumed the same inputs.
A checkpoint after statement 50 is eligible for a stop before statement 51 or later.

Choose an interval in statements and a maximum charge in bytes.
The cache skips oversized entries, evicts the oldest entries first, and falls back to entry when all retained snapshots are too new.
A zero budget disables capture.
Use `checkpointStats()` after the run to inspect captures, evictions, restores, entry seeks, skipped statements, and peak charge.
The charge includes a fixed allowance for entry metadata and excludes transient copies, the statement ring, and the recording.
Allow two integers and one source section reference per ring slot with host tracking, plus a long per allocated depth slot.
The per-depth index lets a reverse step cross a call longer than the ring.
Replaying a stop reconstructs the preceding breakpoint history.

### Measure Recording and Seek Costs

With the class path above and Python 3 installed, run the two fixtures separately.

```shell
REPLAY_CYCLES=12 REPLAY_WARMUP=5 REPLAY_SAMPLES=16 REPLAY_TURNS=10000 ci/elide/check-async-replay.sh
REPLAY_JS_BCI=true ci/elide/check-async-replay.sh js

classes="$(mktemp -d)"
"$JAVA_HOME/bin/javac" -proc:none -cp "$CLASSPATH" -d "$classes" ci/elide/ReplaySeek.java
for guest in js python; do
    for interval in 0 64 512; do
        "$JAVA_HOME/bin/java" -Xmx2g -XX:ActiveProcessorCount=6 --enable-native-access=ALL-UNNAMED \
            --sun-misc-unsafe-memory-access=allow -Dpolyglot.engine.WarnInterpreterOnly=false \
            -Dreplay.turns=4096 -Dreplay.warmup=8 -Dreplay.samples=32 \
            -cp "$classes:$CLASSPATH" ReplaySeek "$guest" "$interval"
    done
done
rm -r -- "$classes"
```

These local measurements used Linux AMD64, LabsJDK CE 25.7-b28, the development tools, the Elide 25.7.0-elide.8 runtime, and 25.7.0-elide.8.1 languages with the GraalJS AST interpreter.
Each asynchronous mode starts a separate JVM and creates a new context per run.
Plain runs omit the timeline lookup.
Disabled runs explicitly look up the timeline but leave indexing inactive.
Recording includes serialization, and indexed playback uses an existing immutable capture.
Allocation counts cover the calling thread, including context setup.
The per-statement figure divides the whole run by the number of statements.
The host figure measures allocations within six host calls, a subset of that total.

| Guest | Mode | Cold ms | Warm p50 / p95 ms | Bytes per run | Bytes per statement | Bytes per host call |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| GraalJS | Plain | 409 | 6.14 / 7.73 | 507,008 | 16.9 | 200 |
| GraalJS | Disabled | 411 | 6.21 / 7.46 | 823,712 | 27.4 | 200 |
| GraalJS | Recording | 437 | 6.47 / 9.29 | 889,368 | 29.6 | 1,779 |
| GraalJS | Indexed | 416 | 6.25 / 9.71 | 876,656 | 29.2 | 73 |
| GraalPy | Plain | 1,766 | 33.28 / 50.95 | 8,701,984 | 867.8 | 200 |
| GraalPy | Disabled | 1,861 | 30.97 / 54.29 | 8,702,104 | 867.8 | 200 |
| GraalPy | Recording | 1,832 | 37.44 / 46.94 | 8,771,616 | 874.7 | 1,779 |
| GraalPy | Indexed | 1,882 | 33.69 / 58.42 | 8,756,904 | 873.3 | 73 |

The 10,000-turn captures occupied 739 bytes for GraalJS and 875 bytes for GraalPy.
On the three-turn failure, 37 reverse requests over loopback DAP took 4.28 / 8.77 ms for GraalJS and 30.11 / 89.42 ms for GraalPy at p50 / p95.
The first request is included.
Shorter runs under load exceeded 100 ms for GraalPy.
These measurements depend on context initialization, guest code, and machine load.

The turn benchmark measures debugger callbacks directly, excluding DAP transport.
It runs 20,482 statements, records one scalar per turn, and uses 4,096 bytes of checkpoint budget when enabled.
The first reverse step is separate from eight warmup steps and 32 measured steps.
The benchmark then seeks back to the first breakpoint after eviction and checks the locals and total input count.
The recording occupies 36,896 bytes for GraalJS and 36,900 bytes for GraalPy.

| Guest | Interval | Cold seek ms | Warm seek p50 / p95 ms | Setup p50 ms | Capture p50 / p95 µs | Captures / evictions | Peak charge in bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| GraalJS | Entry | 35.66 | 4.91 / 9.26 | 1.26 | — | 0 / 0 | 0 |
| GraalJS | 64 | 19.06 | 1.24 / 1.96 | 1.21 | 5 / 12 | 315 / 305 | 3,760 |
| GraalJS | 512 | 18.45 | 2.00 / 2.69 | 1.59 | 9 / 54 | 39 / 29 | 3,760 |
| GraalPy | Entry | 117.50 | 26.79 / 40.01 | 21.22 | — | 0 / 0 | 0 |
| GraalPy | 64 | 69.65 | 19.71 / 27.31 | 19.63 | 4 / 9 | 315 / 305 | 3,760 |
| GraalPy | 512 | 71.82 | 22.32 / 27.31 | 22.00 | 8 / 38 | 39 / 29 | 3,760 |

With the shorter interval, most of the remaining GraalPy seek time went to replacing and initializing the context.
Measure your own turn state and restore costs before choosing the interval.

### Save a Replay Prefix

For a deterministic, single-threaded guest, call `HostEffects.checkpoint(id, file, input)` at an explicit boundary.
Choose a stable ID for each operation and include the source revision, runtime build, and host configuration in `Recording.Identity`.
The call saves the recording before requesting new input.
To restore it, call `HostEffects.restore(file, identity, maxBytes)` before creating the context, then run the same program from entry.
Earlier checkpoints return their recorded results and suppress earlier writes routed through the adapter.
At the final matching marker, the adapter asks for new input and resumes recording.
Call `verifyComplete()` after the guest finishes.

The file contains inputs and effects.
Restoring it costs one execution of the prefix.
The host must make effects after the saved marker safe to retry.
For example, use a stable request ID to deduplicate an external write.

### Resume a Suspended Guest in Native Image

For development with a matching Native Image executable, add `org.graalvm.nativeimage:truffle-checkpoint` and use `com.oracle.svm.truffle.checkpoint.GuestCheckpoint`.
This path saves the continuation and reachable runtime objects, including guest frames.
Restoring it continues at the suspended call without running the program from entry.
The [JavaScript and Python example](../../ci/elide/GuestCheckpointTest.java) demonstrates two successive checkpoints and independent restores of the same state.

1. Call `GuestCheckpoint.create` with a language, engine configuration, context factory, and program.
   Use the supplied builder and install your clock and seed providers when creating the context.
   The session uses a dedicated engine, synchronous compilation and a fresh realm.
   Changes to preinitialized objects in the primary image would be lost across processes.
2. Call `resume(0)` to start.
   From the guest thread, call the program's pause function with a marker at a cooperative boundary.
   The outer `resume` returns the marker, and `position()` counts completed suspensions.
3. While suspended, call `save(path, identity, maxBytes)` with a stable program and configuration identity.
   Close the original session when finished with it.
4. In a fresh process of the same executable, call `GuestCheckpoint.restore(path, identity, maxBytes)`.
   Check `marker()`, then call `resume(input)` to return the new value to the suspended call.
   When `isDone()` returns true, the return value is the final result.
   Close the session with try-with-resources.

| State | Supported use |
| --- | --- |
| Guest frames, aliases, cycles, mutable globals | Keep state reachable from the suspended program in a fresh context. |
| Clocks, seeds and timers | Store deterministic state in the captured graph. Quiesce callbacks and keep external timer queues out of the snapshot. |
| Host resources | Reconnect external services outside the suspended stack. Avoid open files, sockets, native frames, held locks, live threads and mutable build-time singletons. |
| External writes | The host owns retries after a restore. Multiple restores can repeat later writes. |

Only use trusted files in a directory you control.
Keep the checkpoint path stable throughout restore.
The store forces a temporary sibling file and requires atomic replacement.
The checksum detects accidental damage.
The store does not authenticate files or guarantee persistence of the directory entry after power loss.
A Native Image isolate can load one auxiliary image.
Use a new process for each independent restore.

The [native integration test](../../ci/elide/check-guest-checkpoint.sh) shows the required Native Image options and module exports.
It uses Serial GC on Linux AMD64, JavaScript with a seeded realm, and GraalPy with the Java POSIX backend, native access disabled, and asynchronous actions disabled.
For the complete release test, run `ci/elide/check-guest-release.sh <native-image-jdk> <maven-repository> <version>`.
