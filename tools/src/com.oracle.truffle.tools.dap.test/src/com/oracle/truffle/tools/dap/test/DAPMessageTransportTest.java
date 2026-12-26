/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.truffle.tools.dap.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.MessageEndpoint;
import org.graalvm.polyglot.io.MessageTransport;
import org.graalvm.shadowed.org.json.JSONArray;
import org.graalvm.shadowed.org.json.JSONObject;
import org.junit.Test;

import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.api.instrumentation.test.InstrumentationTestLanguage;
import com.oracle.truffle.tools.dap.replay.ReplayController;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

/**
 * Serving DAP sessions over an engine's {@link MessageTransport}.
 */
public class DAPMessageTransportTest {

    private static final String SOURCE_PATH = "/runtime/transport.itl";
    private static final Source SOURCE = Source.newBuilder(InstrumentationTestLanguage.ID, "ROOT(\nSTATEMENT(CONSTANT(42))\n)", "transport.itl").uri(URI.create(
                    "file:///runtime/transport.itl")).buildLiteral();

    @Test(timeout = 30000)
    public void stepBackAcrossLoopMutation() throws Exception {
        replayLoop(false, false);
    }

    @Test(timeout = 30000)
    public void reverseContinueAfterStepOntoBreakpoint() throws Exception {
        replayLoop(true, false);
    }

    @Test(timeout = 30000)
    public void replayFromCheckpointThenFromEntry() throws Exception {
        replayLoop(true, true);
    }

    private static void replayLoop(boolean clientBreakpoint, boolean checkpoint) throws Exception {
        Source source = Source.newBuilder("sl", checkpoint ? """
                        function main(i) {
                            if (i == 0) {
                                println(readln());
                            }
                            i = i + 1;
                            previous = i;
                            return i;
                        }
                        """ : """
                        function main() {
                            println(readln());
                            i = 0;
                            while (i < 2) {
                                i = i + 1;
                                %s
                            }
                            return i;
                        }
                        """.formatted(clientBreakpoint ? "previous = i;" : "debugger;"), "loop.sl").uri(URI.create("file:///runtime/loop.sl")).build();
        TestTransport transport = new TestTransport();
        try (Engine engine = Engine.newBuilder().serverTransport(transport).build()) {
            ReplayExecution execution = new ReplayExecution(engine, 64);
            ReplayController.Launcher launcher = engine.getInstruments().get("dap").lookup(ReplayController.Launcher.class);
            ReplayController controller = new ReplayController() {
                @Override
                public boolean prepareSeek(Command command, int threadId, SuspendedEvent event) {
                    return switch (command) {
                        case STEP_BACK -> execution.stepBack(event);
                        case REVERSE_CONTINUE -> execution.reverseContinue(event);
                    };
                }

                @Override
                public boolean shouldStop(SuspendedEvent event) {
                    return execution.shouldStop(event);
                }
            };
            launcher.start("127.0.0.1:4711", controller);
            Client client = transport.next();
            assertTrue(client.request("initialize", 1).getJSONObject("body").getBoolean("supportsStepBack"));
            assertThrows(IllegalStateException.class, () -> launcher.start("127.0.0.1:4711", controller));
            client.request("attach", 2);
            client.request("configurationDone", 3);
            Recording.Identity identity = new Recording.Identity(source.getName(), source.getCharacters().toString(), engine.getVersion());
            Recording.Writer writer = new Recording.Writer(identity, 4096);
            HostEffects effects = HostEffects.record(writer);
            ByteArrayInputStream input = new ByteArrayInputStream("once\n".getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
                if (checkpoint) {
                    execution.runWithCheckpoints(effects, shared -> Context.newBuilder("sl").engine(shared).in(effects.inputStream(input)).out(effects.outputStream((byte) 1, output)).build(),
                                    1, 512, (context, state) -> {
                                        var turn = context.parse(source);
                                        int i = state == null ? 0 : state[0];
                                        while (i < 2) {
                                            i = turn.execute(i).asInt();
                                            byte completed = (byte) i;
                                            execution.checkpoint(() -> new byte[]{completed});
                                        }
                                    });
                } else {
                    execution.run(source, builder -> {
                        effects.rewind(execution::position);
                        builder.in(effects.inputStream(input)).out(effects.outputStream((byte) 1, output));
                    });
                }
            });
            try {
                JSONObject entry = client.event("stopped").getJSONObject("body");
                if (clientBreakpoint) {
                    JSONObject result = client.request("setBreakpoints", 4, breakpointArguments("/runtime/loop.sl", 6));
                    assertTrue(result.getJSONObject("body").getJSONArray("breakpoints").getJSONObject(0).getBoolean("verified"));
                }
                client.request("continue", 5, new JSONObject().put("threadId", entry.getInt("threadId")));
                checkLocalAndResume(client, 6, 6, "1", "continue");
                checkLocalAndResume(client, 9, 6, "2", "stepBack");
                checkLocalAndResume(client, 12, 5, "1", "next");
                checkLocalAndResume(client, 15, 6, "2", "reverseContinue");
                checkLocalAndResume(client, 18, 6, "1", "continue");
                checkLocalAndResume(client, 21, 6, "2", "continue");
                run.get(5, TimeUnit.SECONDS);
                effects.verifyComplete();
                assertEquals("once" + System.lineSeparator(), output.toString(StandardCharsets.UTF_8));
                assertFalse("The adapter echoed guest output outside the recorder", client.guestOutput);
            } finally {
                client.request("disconnect", 24);
                client.assertClosed();
            }
            Recording.Cursor cursor = Recording.read(writer.finish().toByteArray(), identity).cursor();
            HostEffects playback = HostEffects.replay(cursor);
            ByteArrayOutputStream replayOutput = new ByteArrayOutputStream();
            try (Context context = Context.newBuilder("sl").in(playback.inputStream(input)).out(playback.outputStream((byte) 1, replayOutput)).build()) {
                if (checkpoint) {
                    assertEquals(1, execution.checkpointStats().restores());
                    assertEquals(1, execution.checkpointStats().entrySeeks());
                    var turn = context.parse(source);
                    assertEquals(2, turn.execute(turn.execute(0).asInt()).asInt());
                } else {
                    assertEquals(2, context.eval(source).asInt());
                }
                cursor.verifyComplete();
                assertEquals(0, replayOutput.size());
            }
        }
    }

    @Test(timeout = 30000)
    public void debuggerEvaluationDoesNotAdvanceReplay() throws Exception {
        Source source = Source.newBuilder("sl", """
                        function main() {
                            i = 0;
                            while (i < 3) {
                                i = i + 1;
                                previous = i;
                            }
                            return i;
                        }
                        """, "watch.sl").uri(URI.create("file:///runtime/watch.sl")).build();
        TestTransport transport = new TestTransport();
        try (Engine engine = Engine.newBuilder().serverTransport(transport).build()) {
            ReplayExecution execution = new ReplayExecution(engine, 64);
            class Controller implements ReplayController {
                int evaluations;
                int completed;

                @Override
                public boolean supportsEvaluation() {
                    return true;
                }

                @Override
                public boolean isSideEffectFree(String expression) {
                    return List.of("i", "function main() { return 1 == 1; }", "function main() { return 2 * 2; }", "missing()").contains(expression);
                }

                @Override
                public void beginEvaluation() {
                    execution.beginEvaluation();
                    evaluations++;
                }

                @Override
                public void endEvaluation() {
                    execution.endEvaluation();
                    completed++;
                }

                @Override
                public boolean prepareSeek(Command command, int threadId, SuspendedEvent event) {
                    return execution.stepBack(event);
                }

                @Override
                public boolean shouldStop(SuspendedEvent event, boolean breakpointHit) {
                    return execution.shouldStop(event, breakpointHit);
                }
            }
            Controller controller = new Controller();
            engine.getInstruments().get("dap").lookup(ReplayController.Launcher.class).start("127.0.0.1:4711", controller);
            Client client = transport.next();
            JSONObject capabilities = client.request("initialize", 1).getJSONObject("body");
            for (String feature : List.of("ConditionalBreakpoints", "FunctionBreakpoints", "HitConditionalBreakpoints", "LogPoints", "SetVariable")) {
                assertTrue(feature, capabilities.getBoolean("supports" + feature));
            }
            client.request("attach", 2);
            client.request("configurationDone", 3);
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> execution.run(source));
            try {
                JSONObject entry = client.event("stopped").getJSONObject("body");
                JSONObject args = breakpointArguments("/runtime/watch.sl", 5);
                args.getJSONArray("breakpoints").getJSONObject(0).put("condition", "function main() { return 1 == 1; }").put("hitCondition", "2");
                args.getJSONArray("breakpoints").put(new JSONObject().put("line", 4).put("logMessage", "i = {i}"));
                client.request("setBreakpoints", 4, args);
                client.request("setFunctionBreakpoints", 5, new JSONObject().append("breakpoints", new JSONObject().put("name", "unmatched")));
                client.request("continue", 6, new JSONObject().put("threadId", entry.getInt("threadId")));
                JSONObject thread = new JSONObject().put("threadId", client.event("stopped").getJSONObject("body").getInt("threadId"));
                JSONObject frame = client.request("stackTrace", 7, thread).getJSONObject("body").getJSONArray("stackFrames").getJSONObject(0);
                assertEquals(5, frame.getInt("line"));
                long stop = execution.position();
                JSONObject watch = new JSONObject().put("frameId", frame.getInt("id")).put("expression", "function main() { return 2 * 2; }");
                assertEquals("4", client.request("evaluate", 8, watch).getJSONObject("body").getString("result"));
                assertFalse(client.response("evaluate", 9, watch.put("expression", "missing()")).getBoolean("success"));
                assertEquals(stop, execution.position());
                client.request("stepBack", 10, thread);
                checkLocalAndResume(client, 11, 4, "1", "continue");

                // Hit 2 matches again after the replay counted the first iteration while seeking.
                thread = new JSONObject().put("threadId", client.event("stopped").getJSONObject("body").getInt("threadId"));
                frame = client.request("stackTrace", 14, thread).getJSONObject("body").getJSONArray("stackFrames").getJSONObject(0);
                assertEquals(stop, execution.position());
                JSONObject scopes = client.request("scopes", 15, new JSONObject().put("frameId", frame.getInt("id"))).getJSONObject("body");
                int scope = scopes.getJSONArray("scopes").getJSONObject(0).getInt("variablesReference");
                JSONObject write = new JSONObject().put("variablesReference", scope).put("name", "i").put("value", "9");
                assertEquals("9", client.request("setVariable", 16, write).getJSONObject("body").getString("value"));
                assertFalse(client.response("stepBack", 17, thread).getBoolean("success"));
                client.request("continue", 18, thread);
                run.get(5, TimeUnit.SECONDS);
                assertEquals(List.of("i = 0", "i = 1"), client.logpoints);
                assertTrue(controller.evaluations > 4);
                assertEquals(controller.evaluations, controller.completed);
            } finally {
                client.request("disconnect", 19);
                client.assertClosed();
            }
        }
    }

    private static void checkLocalAndResume(Client client, int sequence, int line, String value, String command) throws Exception {
        int threadId = client.event("stopped").getJSONObject("body").getInt("threadId");
        JSONObject thread = new JSONObject().put("threadId", threadId);
        JSONObject frame = client.request("stackTrace", sequence, thread).getJSONObject("body").getJSONArray("stackFrames").getJSONObject(0);
        assertEquals(line, frame.getInt("line"));
        JSONObject args = new JSONObject().put("frameId", frame.getInt("id")).put("expression", "i");
        assertEquals(value, client.request("evaluate", sequence + 1, args).getJSONObject("body").getString("result"));
        client.request(command, sequence + 2, thread);
    }

    @Test
    public void testReattachAfterDisconnect() throws Exception {
        int port = freePort();
        TestTransport transport = new TestTransport();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Engine engine = Engine.newBuilder().serverTransport(transport).option("dap", "127.0.0.1:" + port).option("dap.Suspend", "false").out(out).err(out).build();
        Context context = Context.newBuilder(InstrumentationTestLanguage.ID).engine(engine).build();
        try {
            URI uri = URI.create("ws://127.0.0.1:" + port + "/dap");
            Client first = transport.next();
            assertEquals(List.of(uri), transport.uris());
            String output = out.toString(StandardCharsets.UTF_8);
            assertTrue(output, output.contains("[Graal DAP] Starting server on message transport " + uri));
            assertTrue("A socket was bound although a transport claimed the URI: " + output, !output.contains("listening on"));
            // No socket is bound for the transport's URI.
            new ServerSocket(port, 1, InetAddress.getLoopbackAddress()).close();

            JSONObject initialized = first.request("initialize", 1);
            assertTrue(initialized.toString(), initialized.getJSONObject("body").getBoolean("supportsConfigurationDoneRequest"));
            first.request("attach", 2);
            first.request("configurationDone", 3);
            // While a client is attached, the transport is not offered a second endpoint.
            assertNull("A second endpoint was offered while a client is attached.", transport.clients.poll(200, TimeUnit.MILLISECONDS));
            first.request("setBreakpoints", 4, breakpointArguments(SOURCE_PATH, 2));
            CompletableFuture<?> evaluation = evaluate(context);
            int threadId = first.event("stopped").getJSONObject("body").getInt("threadId");
            first.request("continue", 5, new JSONObject().put("threadId", threadId));
            evaluation.get(5, TimeUnit.SECONDS);
            first.request("disconnect", 6);
            first.assertClosed();

            // After the client leaves, the transport is offered a fresh endpoint at the same URI.
            Client second = transport.next();
            assertEquals(List.of(uri, uri), transport.uris());
            // The first client's endpoint is spent: nothing it sends reaches the new session.
            first.send("disconnect", 99, new JSONObject());
            first.server.sendClose();
            assertNull(first.received.poll(200, TimeUnit.MILLISECONDS));

            second.request("initialize", 1);
            second.request("attach", 2);
            second.request("configurationDone", 3);
            // The previous session's breakpoint is gone.
            evaluate(context).get(5, TimeUnit.SECONDS);
            second.request("setBreakpoints", 4, breakpointArguments(SOURCE_PATH, 2));
            evaluation = evaluate(context);
            threadId = second.event("stopped").getJSONObject("body").getInt("threadId");
            JSONObject trace = second.request("stackTrace", 5, new JSONObject().put("threadId", threadId));
            assertEquals(2, trace.getJSONObject("body").getJSONArray("stackFrames").getJSONObject(0).getInt("line"));
            second.request("continue", 6, new JSONObject().put("threadId", threadId));
            evaluation.get(5, TimeUnit.SECONDS);
            second.request("disconnect", 7);
            second.assertClosed();

            Client third = transport.next();
            // Engine close ends the offered endpoint and joins the transport thread.
            CompletableFuture.runAsync(() -> {
                context.close();
                engine.close();
            }).get(5, TimeUnit.SECONDS);
            third.awaitClose();
            assertEquals(3, transport.uris().size());
        } finally {
            context.close(true);
            engine.close();
        }
    }

    @Test
    public void testStartupSuspendIsNotRearmed() throws Exception {
        TestTransport transport = new TestTransport();
        try (Engine engine = Engine.newBuilder().serverTransport(transport).option("dap", "127.0.0.1:" + freePort()).build();
                        Context context = Context.newBuilder(InstrumentationTestLanguage.ID).engine(engine).build()) {
            Client first = transport.next();
            CompletableFuture<?> evaluation = evaluate(context);
            first.request("initialize", 1);
            first.request("attach", 2);
            first.request("configurationDone", 3);
            assertEquals("debugger_statement", first.event("stopped").getJSONObject("body").getString("reason"));
            first.request("disconnect", 4);
            first.assertClosed();
            evaluation.get(5, TimeUnit.SECONDS);
            Client second = transport.next();
            second.request("initialize", 1);
            second.request("attach", 2);
            second.request("configurationDone", 3);
            evaluate(context).get(5, TimeUnit.SECONDS);
            second.request("disconnect", 4);
            second.assertClosed();
        }
    }

    @Test
    public void testWaitAttachedOverContextTransport() throws Exception {
        TestTransport transport = new TestTransport();
        try (Context context = Context.newBuilder(InstrumentationTestLanguage.ID).serverTransport(transport).option("dap", "127.0.0.1:" + freePort()).option("dap.Suspend", "false").option(
                        "dap.WaitAttached", "true").build()) {
            Client first = transport.next();
            CompletableFuture<?> evaluation = evaluate(context);
            first.request("initialize", 1);
            first.request("attach", 2);
            assertThrows(TimeoutException.class, () -> evaluation.get(100, TimeUnit.MILLISECONDS));
            first.request("configurationDone", 3);
            evaluation.get(5, TimeUnit.SECONDS);
            first.request("disconnect", 4);
            first.assertClosed();
            // The startup wait is not rearmed for the next client.
            evaluate(context).get(5, TimeUnit.SECONDS);
            Client second = transport.next();
            second.request("initialize", 1);
            second.request("attach", 2);
            second.request("configurationDone", 3);
            second.request("disconnect", 4);
            second.assertClosed();
        }
    }

    @Test
    public void testVetoFailsStart() throws Exception {
        int port = freePort();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        MessageTransport veto = (uri, peer) -> {
            throw new MessageTransport.VetoException("Server vetoed.");
        };
        // dap.Suspend defaults to true: a failed start must not leave the guest suspended.
        try (Context context = Context.newBuilder(InstrumentationTestLanguage.ID).serverTransport(veto).option("dap", "127.0.0.1:" + port).out(out).err(err).build()) {
            String error = err.toString(StandardCharsets.UTF_8);
            assertTrue(error, error.contains("[Graal DAP] Starting server on 127.0.0.1:" + port + " failed: Server vetoed."));
            String output = out.toString(StandardCharsets.UTF_8);
            assertTrue(output, !output.contains("[Graal DAP] Starting server"));
            // A veto does not fall back to a socket.
            new ServerSocket(port, 1, InetAddress.getLoopbackAddress()).close();
            evaluate(context).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testNoTransportFallsBackToSocket() throws Exception {
        int port = freePort();
        List<URI> offered = Collections.synchronizedList(new ArrayList<>());
        MessageTransport decline = (uri, peer) -> {
            offered.add(uri);
            return null;
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(InstrumentationTestLanguage.ID).serverTransport(decline).option("dap", "127.0.0.1:" + port).option("dap.Suspend", "false").out(out).build()) {
            assertEquals(List.of(URI.create("ws://127.0.0.1:" + port + "/dap")), offered);
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                socket.setSoTimeout(5000);
                assertEquals("initialize", socketRequest(socket, "initialize", 1, new JSONObject().put("adapterID", "graalvm")).getString("command"));
                // The accept thread reports the socket before it serves the first client.
                String output = out.toString(StandardCharsets.UTF_8);
                assertTrue(output, output.contains("[Graal DAP] Starting server and listening on /127.0.0.1:" + port));
                socketRequest(socket, "disconnect", 2, new JSONObject().put("restart", false));
                while (DAPTester.readMessageBytes(socket.getInputStream()) != null) {
                    // Events sent before the disconnect.
                }
            }
            assertEquals(1, offered.size());
            evaluate(context).get(5, TimeUnit.SECONDS);
        }
    }

    private static JSONObject socketRequest(Socket socket, String command, int sequence, JSONObject arguments) throws IOException {
        byte[] request = new JSONObject().put("seq", sequence).put("type", "request").put("command", command).put("arguments", arguments).toString().getBytes(StandardCharsets.UTF_8);
        OutputStream stream = socket.getOutputStream();
        stream.write(("Content-Length: " + request.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        stream.write(request);
        stream.flush();
        while (true) {
            byte[] bytes = DAPTester.readMessageBytes(socket.getInputStream());
            assertNotNull("Connection closed before responding to " + command, bytes);
            JSONObject message = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if ("response".equals(message.getString("type"))) {
                assertEquals(message.toString(), sequence, message.getInt("request_seq"));
                assertTrue(message.toString(), message.getBoolean("success"));
                return message;
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static CompletableFuture<?> evaluate(Context context) {
        return CompletableFuture.runAsync(() -> context.eval(SOURCE));
    }

    private static JSONObject breakpointArguments(String path, int line) {
        return new JSONObject().put("source", new JSONObject().put("path", path)).put("breakpoints", new JSONArray().put(new JSONObject().put("line", line)));
    }

    /** Hands out one {@link Client} per endpoint the DAP instrument opens. */
    private static final class TestTransport implements MessageTransport {

        final BlockingQueue<Client> clients = new LinkedBlockingQueue<>();
        private final List<URI> uris = Collections.synchronizedList(new ArrayList<>());

        @Override
        public MessageEndpoint open(URI uri, MessageEndpoint peerEndpoint) {
            uris.add(uri);
            Client client = new Client(peerEndpoint);
            clients.add(client);
            return client;
        }

        Client next() throws InterruptedException {
            Client client = clients.poll(5, TimeUnit.SECONDS);
            assertNotNull("The DAP instrument offered no endpoint.", client);
            return client;
        }

        List<URI> uris() {
            synchronized (uris) {
                return new ArrayList<>(uris);
            }
        }
    }

    /** A debugger client on the far side of the transport: one text message per DAP body. */
    private static final class Client implements MessageEndpoint {

        private static final JSONObject CLOSED = new JSONObject();

        final MessageEndpoint server;
        final BlockingQueue<JSONObject> received = new LinkedBlockingQueue<>();
        private final Deque<JSONObject> skipped = new ArrayDeque<>();

        private final List<String> logpoints = new ArrayList<>();
        private volatile boolean guestOutput;

        Client(MessageEndpoint server) {
            this.server = server;
        }

        @Override
        public void sendText(String text) {
            JSONObject message = new JSONObject(text);
            if ("output".equals(message.optString("event"))) {
                String category = message.getJSONObject("body").optString("category");
                if ("console".equals(category)) {
                    logpoints.add(message.getJSONObject("body").getString("output").strip());
                }
                if (("stdout".equals(category) || "stderr".equals(category)) && !"Debugger attached.".equals(message.getJSONObject("body").optString("output"))) {
                    guestOutput = true;
                }
            }
            received.add(message);
        }

        @Override
        public void sendBinary(ByteBuffer data) {
            received.add(new JSONObject().put("type", "unexpected binary message"));
        }

        @Override
        public void sendPing(ByteBuffer data) throws IOException {
            server.sendPong(data);
        }

        @Override
        public void sendPong(ByteBuffer data) {
        }

        @Override
        public void sendClose() {
            received.add(CLOSED);
        }

        void send(String command, int sequence, JSONObject arguments) throws IOException {
            server.sendText(new JSONObject().put("seq", sequence).put("type", "request").put("command", command).put("arguments", arguments).toString());
        }

        /** The next message, or {@code null} once the server closed this endpoint. */
        JSONObject receive() throws InterruptedException {
            JSONObject message = received.poll(5, TimeUnit.SECONDS);
            assertNotNull("No message from the DAP server.", message);
            return message == CLOSED ? null : message;
        }

        JSONObject request(String command, int sequence) throws IOException, InterruptedException {
            JSONObject arguments = new JSONObject();
            if ("initialize".equals(command)) {
                arguments.put("adapterID", "graalvm");
            } else if ("disconnect".equals(command)) {
                arguments.put("restart", false);
            }
            return request(command, sequence, arguments);
        }

        JSONObject request(String command, int sequence, JSONObject arguments) throws IOException, InterruptedException {
            JSONObject result = response(command, sequence, arguments);
            assertTrue(result.toString(), result.getBoolean("success"));
            return result;
        }

        JSONObject response(String command, int sequence, JSONObject arguments) throws IOException, InterruptedException {
            send(command, sequence, arguments);
            while (true) {
                JSONObject message = receive();
                assertNotNull("Endpoint closed before responding to " + command, message);
                if ("event".equals(message.getString("type"))) {
                    skipped.add(message);
                } else {
                    assertEquals(message.toString(), "response", message.getString("type"));
                    assertEquals(message.toString(), sequence, message.getInt("request_seq"));
                    assertEquals(command, message.getString("command"));
                    return message;
                }
            }
        }

        JSONObject event(String name) throws InterruptedException {
            for (Iterator<JSONObject> iterator = skipped.iterator(); iterator.hasNext();) {
                JSONObject message = iterator.next();
                if (name.equals(message.getString("event"))) {
                    iterator.remove();
                    return message;
                }
            }
            while (true) {
                JSONObject message = receive();
                assertNotNull("Endpoint closed before event " + name, message);
                if ("event".equals(message.getString("type")) && name.equals(message.getString("event"))) {
                    return message;
                }
            }
        }

        /** After a client's disconnect: only events precede the close, and no termination. */
        void assertClosed() throws InterruptedException {
            while (true) {
                JSONObject message = receive();
                if (message == null) {
                    return;
                }
                assertEquals(message.toString(), "event", message.getString("type"));
                assertTrue("Unexpected termination event after disconnect.", !"terminated".equals(message.getString("event")));
            }
        }

        /** Waits for the server to close this endpoint, skipping events such as termination. */
        void awaitClose() throws InterruptedException {
            while (true) {
                JSONObject message = receive();
                if (message == null) {
                    return;
                }
                assertEquals(message.toString(), "event", message.getString("type"));
            }
        }
    }
}
