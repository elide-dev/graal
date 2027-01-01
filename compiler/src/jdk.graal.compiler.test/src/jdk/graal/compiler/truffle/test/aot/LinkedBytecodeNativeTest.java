/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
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
package jdk.graal.compiler.truffle.test.aot;

import static jdk.graal.compiler.truffle.test.aot.AOTTierNativeTestSupport.enters;
import static jdk.graal.compiler.truffle.test.aot.AOTTierNativeTestSupport.fixture;
import static jdk.graal.compiler.truffle.test.aot.AOTTierNativeTestSupport.text;
import static jdk.graal.compiler.truffle.test.aot.AOTTierNativeTestSupport.unlinks;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayOutputStream;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.junit.Test;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.EventContext;
import com.oracle.truffle.api.instrumentation.ExecutionEventListener;
import com.oracle.truffle.api.instrumentation.Instrumenter;
import com.oracle.truffle.api.instrumentation.SourceSectionFilter;
import com.oracle.truffle.api.instrumentation.StandardTags.StatementTag;
import com.oracle.truffle.tck.tests.TruffleTestAssumptions;

/** Each case needs the first engine of a fresh process. */
public class LinkedBytecodeNativeTest {

    @Test
    public void firstCall() {
        run(0, true, false);
    }

    private static void checkLateProbe(Engine engine, Value entry) {
        var instrumenter = engine.getInstruments().get(AOTTestInstrument.ID).lookup(Instrumenter.class);
        int[] events = new int[2];
        var binding = instrumenter.attachExecutionEventListener(SourceSectionFilter.newBuilder().tagIs(StatementTag.class).build(), new ExecutionEventListener() {
            @Override
            public void onEnter(EventContext context, VirtualFrame frame) {
                events[0]++;
            }

            @Override
            public void onReturnValue(EventContext context, VirtualFrame frame, Object result) {
                events[1]++;
            }

            @Override
            public void onReturnExceptional(EventContext context, VirtualFrame frame, Throwable exception) {
                throw new AssertionError(exception);
            }
        });
        try {
            assertEquals(10, entry.execute(5).asInt());
            assertEquals(5, events[0]);
            assertEquals(5, events[1]);
        } finally {
            binding.dispose();
        }
        assertEquals(10, entry.execute(5).asInt());
        assertEquals(5, events[0]);
    }

    private static String forceCachedLoop(Value entry) {
        for (int i = 0; i < 20; i++) {
            assertEquals(10, entry.execute(5).asInt());
        }
        return LinkedBytecode.callee().getBytecodeNode().getClass().getSimpleName();
    }

    static void run(int first, boolean enabled, boolean handoff) {
        TruffleTestAssumptions.assumeAOT();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        try (Engine engine = AOTTierNativeTestSupport.traceEngine(log, "engine.Compilation", "false", "engine.AOTTierThreshold", handoff ? "1" : "100");
                        Context context = Context.newBuilder().engine(engine).build()) {
            Value entry = context.parse(fixture("linked", "linked"));
            assertEquals(0, LinkedBytecode.INTERPRETED.get());
            assertEquals(0, LinkedBytecode.COMPILED_ENTRIES.get());
            assertEquals(0, LinkedBytecode.COMPILED_CONDITIONS.get());
            if (first < 0) {
                assertEquals("negative input", assertThrows(PolyglotException.class, () -> entry.execute(first)).getMessage());
                assertEquals(text(log), 1, enters(text(log), "linked"));
                assertEquals(1, LinkedBytecode.COMPILED_ENTRIES.get());
                assertEquals(0, LinkedBytecode.INTERPRETED.get());
                assertEquals(10, entry.execute(5).asInt());
                checkLateProbe(engine, entry);
                return;
            }
            assertEquals(first == 0 ? 42 : 10, entry.execute(first).asInt());
            String trace = text(log);
            System.out.println("first=" + first + " compiled=" + LinkedBytecode.COMPILED_ENTRIES + " loop=" + LinkedBytecode.COMPILED_CONDITIONS + " interpreted=" + LinkedBytecode.INTERPRETED);
            System.out.print(trace);
            assertEquals(trace, enabled ? 1 : 0, enters(trace, "linked"));
            assertEquals(trace, enabled ? 1 : 0, LinkedBytecode.COMPILED_ENTRIES.get());
            assertEquals(trace, enabled && first != 0 ? 6 : 0, LinkedBytecode.COMPILED_CONDITIONS.get());
            assertEquals(trace, enabled && first != 0 ? 1 : 0, enters(trace, "linkedLoop"));
            assertEquals(trace, enabled ? 0 : 7, LinkedBytecode.INTERPRETED.get());
            assertEquals("UncachedBytecodeNodeTailCall", LinkedBytecode.callee().getBytecodeNode().getClass().getSimpleName());
            assertEquals(first == 0 ? 10 : 42, entry.execute(5 - first).asInt());
            if (handoff) {
                assertEquals(text(log), 1, unlinks(text(log), "linked", "AOT tier threshold reached"));
                assertEquals(1, LinkedBytecode.COMPILED_ENTRIES.get());
            } else if (enabled) {
                assertEquals(2, LinkedBytecode.COMPILED_ENTRIES.get());
                assertEquals(6, LinkedBytecode.COMPILED_CONDITIONS.get());
                assertEquals(0, LinkedBytecode.INTERPRETED.get());
                assertEquals(0, unlinks(text(log), "linked"));
            }
            LinkedBytecode.callee().types.invalidate();
            assertEquals(10, entry.execute(5).asInt());
            assertEquals("CachedBytecodeNodeTailCall", forceCachedLoop(entry));
            context.enter();
            try {
                LinkedBytecode.replaceCallee();
            } finally {
                context.leave();
            }
            assertEquals(11, entry.execute(5).asInt());
            assertEquals(text(log), enabled ? 1 : 0, unlinks(text(log), "linked"));
            assertEquals("negative input", assertThrows(PolyglotException.class, () -> entry.execute(-1)).getMessage());
        }
    }
}
