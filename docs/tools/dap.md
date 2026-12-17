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

For a development build of this fork, you can use `TRUFFLE_REPLAY` with the DAP server to step backward through a deterministic, single-threaded guest program.
The debugger reconstructs earlier local values by running the same source from entry in a fresh polyglot context on the same engine.
The time to reach a stop depends on how much code runs before it.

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
            execution.run(source, builder -> {
                effects.rewind(execution::position);
                builder.in(effects.inputStream(System.in))
                       .out(effects.outputStream((byte) 1, System.out))
                       .err(effects.outputStream((byte) 2, System.err));
            });
            effects.verifyComplete();
        }
    }
}
```

The example retains 4,096 recent statement positions and up to 4,096 breakpoint hits.
A reverse step can fail when the previous eligible statement falls outside the retained window.
Keep the breakpoints and program fixed during replay.
Use simple variable names for inspection.
Use unconditional source breakpoints for reverse navigation.
Replay sessions reject variable edits, arbitrary guest expressions, function breakpoints, breakpoint conditions (including hit counts), and logpoints.
The 16 MiB budget limits the serialized recording size.
A rewind reads the recorded prefix and resumes live recording at its end.

Only operations routed through `HostEffects` participate in recording.
The example wraps standard input, output, and error.
Route other inputs, external writes, and asynchronous completion delivery through explicit adapters.
Guest-native clocks, random values, and direct host calls can change the replay or repeat effects.
For offline playback, save `writer.finish().toByteArray()` after execution and use `Recording.read(bytes, identity).cursor()` with `HostEffects.replay(cursor)`.
Call `cursor.verifyComplete()` when playback finishes.

### Replay Language Initialization

If an embedder supplies guest clocks or random seeds, the language can consume them while building the context.
Use `ReplayExecution.runWithContextFactory` with an active recording to rewind those inputs before each context is created.
The factory receives the shared engine and must return a fresh context using it.
The guest action can evaluate the source and drain scheduled callbacks on the guest thread.
Replay closes the context after each attempt and verifies that successful execution consumed the recorded prefix.

For a virtual clock, record the initial epoch once with `effects.scalar(0, clock::epochNanos)`.
Start each attempt with the recorded epoch and a fresh elapsed-time counter.
Advance that counter on guest sleep and timer delivery.
For ordinary pseudorandom generators, record the initial seed and each implicit reseed with distinct operation IDs for each language.
Keep generator creation and callback delivery in the same order on every attempt.
Leave host deadlines and secure randomness independent.

The [GraalJS and GraalPy replay test](../../ci/elide/GuestReplay.java) uses both language initializers on one engine.
It checks local values across backward steps, reverse continue, and playback of a serialized recording.
Run it with the matching Truffle runtime, replay instrument, and Elide language builds on the class path.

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
