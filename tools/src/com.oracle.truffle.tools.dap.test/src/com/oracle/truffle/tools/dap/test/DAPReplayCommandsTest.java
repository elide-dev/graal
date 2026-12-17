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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.polyglot.Source;
import org.graalvm.shadowed.org.json.JSONObject;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.truffle.api.instrumentation.test.InstrumentationTestLanguage;
import com.oracle.truffle.tools.dap.replay.ReplayController.Command;

public class DAPReplayCommandsTest {
    private DAPTester tester;
    private int sequence;

    @Test(timeout = 30000)
    public void ordinarySession() throws IOException {
        tester = DAPTester.start(false);
        JSONObject capabilities = initialize();
        Assert.assertFalse(capabilities.has("supportsStepBack"));
        Assert.assertTrue(capabilities.getBoolean("supportsSetVariable"));
        Assert.assertTrue(capabilities.getBoolean("supportsFunctionBreakpoints"));
        Assert.assertTrue(capabilities.getBoolean("supportsHitConditionalBreakpoints"));
        Assert.assertEquals("Replay unavailable", request("stepBack", thread(1), false).getString("message"));
        request("disconnect", new JSONObject(), true);
    }

    @Test(timeout = 30000)
    public void reverseCommands() throws IOException {
        List<Command> commands = new ArrayList<>();
        tester = DAPTester.startReplay(true, (command, threadId, event) -> {
            commands.add(command);
            if (commands.size() == 1) {
                return false;
            }
            // Stand in for a successful seek by requesting another real suspension.
            event.prepareStepInto(1);
            return true;
        });
        JSONObject capabilities = initialize();
        Assert.assertTrue(capabilities.getBoolean("supportsStepBack"));
        Assert.assertFalse(capabilities.getBoolean("supportsSetVariable"));
        Assert.assertFalse(capabilities.getBoolean("supportsConditionalBreakpoints"));
        Assert.assertFalse(capabilities.getBoolean("supportsLogPoints"));
        Assert.assertFalse(capabilities.getBoolean("supportsFunctionBreakpoints"));
        Assert.assertFalse(capabilities.getBoolean("supportsHitConditionalBreakpoints"));
        request("attach", new JSONObject(), true);
        request("configurationDone", new JSONObject(), true);
        tester.eval(Source.newBuilder(InstrumentationTestLanguage.ID, "ROOT(STATEMENT(), STATEMENT(), STATEMENT())", "replay.itl").build());
        JSONObject thread = awaitStop();
        int frame = topFrame(thread).getInt("id");
        JSONObject frameArgs = new JSONObject().put("frameId", frame);
        Assert.assertEquals("No earlier stop", request("stepBack", thread, false).getString("message"));
        request("scopes", frameArgs, true);
        JSONObject mutation = new JSONObject().put("variablesReference", 1).put("name", "i").put("value", "9");
        Assert.assertEquals("Setting value not supported", request("setVariable", mutation, false).getString("message"));
        JSONObject eval = new JSONObject().put("frameId", frame).put("expression", "i = 9");
        Assert.assertEquals("Replay supports read-only variable inspection", request("evaluate", eval, false).getString("message"));
        String unsupported = "Replay requires unconditional source breakpoints";
        for (String field : List.of("condition", "hitCondition", "logMessage")) {
            JSONObject conditional = new JSONObject().put("source", new JSONObject().put("sourceReference", 1));
            conditional.append("breakpoints", new JSONObject().put("line", 1).put(field, "=2"));
            Assert.assertEquals(unsupported, request("setBreakpoints", conditional, false).getString("message"));
        }
        JSONObject functions = new JSONObject().append("breakpoints", new JSONObject().put("name", "main"));
        Assert.assertEquals(unsupported, request("setFunctionBreakpoints", functions, false).getString("message"));
        request("stepBack", thread, true);
        Assert.assertEquals("continued", receive().getString("event"));
        JSONObject stopped = receive();
        Assert.assertEquals("stopped", stopped.getString("event"));
        Assert.assertEquals("step", stopped.getJSONObject("body").getString("reason"));
        Assert.assertNotEquals(frame, topFrame(thread).getInt("id"));
        request("scopes", frameArgs, false);
        request("reverseContinue", thread, true);
        Assert.assertEquals("continued", receive().getString("event"));
        Assert.assertEquals("stopped", receive().getString("event"));
        Assert.assertEquals(List.of(Command.STEP_BACK, Command.STEP_BACK, Command.REVERSE_CONTINUE), commands);
        request("continue", thread, true);
        Assert.assertEquals("continued", receive().getString("event"));
        tester.finish();
        request("disconnect", new JSONObject(), true);
    }

    private JSONObject awaitStop() throws IOException {
        JSONObject stop = receive();
        while ("loadedSource".equals(stop.optString("event")) || "thread".equals(stop.optString("event"))) {
            stop = receive();
        }
        Assert.assertEquals(stop.toString(), "stopped", stop.getString("event"));
        return thread(stop.getJSONObject("body").getInt("threadId"));
    }

    private static JSONObject thread(int id) {
        return new JSONObject().put("threadId", id);
    }

    private JSONObject topFrame(JSONObject thread) throws IOException {
        return request("stackTrace", thread, true).getJSONObject("body").getJSONArray("stackFrames").getJSONObject(0);
    }

    private JSONObject initialize() throws IOException {
        return request("initialize", new JSONObject().put("adapterID", "graalvm"), true).getJSONObject("body");
    }

    private JSONObject request(String command, JSONObject arguments, boolean success) throws IOException {
        tester.sendMessage(new JSONObject().put("type", "request").put("seq", ++sequence).put("command", command).put("arguments", arguments).toString());
        JSONObject response = receive();
        // Only startup events may race their corresponding response.
        if ("initialize".equals(command) || "attach".equals(command)) {
            JSONObject other = receive();
            JSONObject event = response.has("event") ? response : other;
            Assert.assertEquals("initialize".equals(command) ? "initialized" : "output", event.getString("event"));
            if (response == event) {
                response = other;
            }
        }
        Assert.assertEquals(response.toString(), command, response.getString("command"));
        Assert.assertEquals(sequence, response.getInt("request_seq"));
        Assert.assertEquals(response.toString(), success, response.getBoolean("success"));
        return response;
    }

    private JSONObject receive() throws IOException {
        return new JSONObject(tester.getMessage());
    }
}
