/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.TagTreeNode;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.EventContext;
import com.oracle.truffle.api.instrumentation.ExecutionEventListener;
import com.oracle.truffle.api.instrumentation.Instrumenter;
import com.oracle.truffle.api.instrumentation.SourceSectionFilter;
import com.oracle.truffle.api.instrumentation.StandardTags.StatementTag;
import com.oracle.truffle.runtime.OptimizedCallTarget;

import jdk.graal.compiler.truffle.test.PartialEvaluationTest;

public class LinkedBytecodePreparationTest extends PartialEvaluationTest {
    @Before
    public void setupLanguage() {
        setupContext(Context.newBuilder().allowExperimentalOptions(true).option("engine.BackgroundCompilation", "false"));
        getContext().initialize(AOTTestLanguage.ID);
    }

    @Test
    public void mixedSuspensionSelection() {
        var caller = LinkedBytecode.entry().getCallTarget();
        var loop = LinkedBytecode.callee().getCallTarget();
        var sibling = LinkedBytecode.suspending();
        var original = sibling.getBytecodeNode();
        var pause = original.getInstructionsAsList().stream().filter(i -> i.getName().contains("Pause")).findFirst().orElseThrow();
        var failure = assertThrows(IllegalStateException.class, () -> Truffle.getRuntime().compileAOT(caller, loop, sibling.getCallTarget()));
        assertTrue(failure.getMessage(), failure.getMessage().contains(sibling.getName() + " at bci " + pause.getBytecodeIndex() + " (" + pause.getName() + ")"));
        assertTrue(original == sibling.getBytecodeNode());
        assertFalse(((OptimizedCallTarget) caller).isValid());
        assertFalse(((OptimizedCallTarget) loop).isValid());
        assertTrue(Truffle.getRuntime().compileAOT(caller, loop));
        LinkedBytecode.INTERPRETED.set(0);
        Assert.assertEquals(10, caller.call(5));
        Assert.assertEquals(0, LinkedBytecode.INTERPRETED.get());
        for (boolean exceptional : new boolean[]{false, true}) {
            var first = (LinkedBytecode.Suspension) sibling.getCallTarget().call();
            Assert.assertEquals(7, first.local());
            var second = (LinkedBytecode.Suspension) first.resume(11);
            Assert.assertEquals(11, second.local());
            if (exceptional) {
                var error = new IllegalArgumentException("resume");
                Assert.assertEquals(error, assertThrows(IllegalArgumentException.class, () -> second.resume(error)));
            } else {
                Assert.assertEquals(13, second.resume(13));
            }
        }
        Assert.assertEquals(3, caller.call(3));
    }

    @Test
    public void shadowDependsOnLiveTags() {
        LinkedBytecode.entry();
        var loop = LinkedBytecode.callee();
        var target = (OptimizedCallTarget) loop.getCallTarget();
        var shadow = target.createAOTShadow();
        assertNotNull(shadow);
        shadow.compile(true);
        assertTrue(shadow.isValid());
        loop.getRootNodes().update(BytecodeConfig.COMPLETE);
        assertNotNull(loop.getBytecodeNode().getTagTree());
        assertFalse(shadow.isValid());
        assertNull(target.createAOTShadow());
        Assert.assertEquals(10, target.call(5));
    }

    @Test
    public void tagUpdateDuringPlanning() {
        LinkedBytecode.entry();
        var loop = LinkedBytecode.callee();
        loop.onPlan = () -> loop.getRootNodes().update(BytecodeConfig.COMPLETE);
        assertThrows(IllegalStateException.class, () -> Truffle.getRuntime().compileAOT(loop.getCallTarget()));
        assertNotNull(loop.getBytecodeNode().getTagTree());
        Assert.assertEquals(10, loop.getCallTarget().call(5));
    }

    @Test
    public void linkedInstrumentation() {
        List<String> reference = runWithProbe(false, false);
        Assert.assertEquals(List.of("sum", "return", "sum", "return", "sum", "return", "sum", "throw"), reference);
        Assert.assertEquals(reference, runWithProbe(true, false));
        Assert.assertEquals(reference, runWithProbe(true, true));
    }

    private List<String> runWithProbe(boolean prepare, boolean execute) {
        var caller = LinkedBytecode.entry().getCallTarget();
        var loop = LinkedBytecode.callee();
        var target = (OptimizedCallTarget) loop.getCallTarget();
        assertNull(loop.getBytecodeNode().getTagTree());
        if (prepare) {
            LinkedBytecode.INTERPRETED.set(0);
            assertTrue(Truffle.getRuntime().compileAOT(caller, target));
            if (execute) {
                Assert.assertEquals(10, caller.call(5));
                Assert.assertEquals(0, LinkedBytecode.INTERPRETED.get());
                assertTrue(target.isValid());
            }
        }
        List<String> events = new ArrayList<>();
        var instrumenter = getContext().getEngine().getInstruments().get(AOTTestInstrument.ID).lookup(Instrumenter.class);
        var binding = instrumenter.attachExecutionEventListener(SourceSectionFilter.newBuilder().tagIs(StatementTag.class).build(), new ExecutionEventListener() {
            @Override
            public void onEnter(EventContext context, VirtualFrame frame) {
                if (events.isEmpty() || events.size() == 6) {
                    TagTreeNode tag = (TagTreeNode) context.getInstrumentedNode();
                    tag.getBytecodeNode().setLocalValue(tag.getEnterBytecodeIndex(), frame, 1, events.isEmpty() ? 100 : Integer.MIN_VALUE);
                }
                events.add(context.getInstrumentedSourceSection().getCharacters().toString());
            }

            @Override
            public void onReturnValue(EventContext context, VirtualFrame frame, Object result) {
                events.add("return");
            }

            @Override
            public void onReturnExceptional(EventContext context, VirtualFrame frame, Throwable exception) {
                events.add("throw");
            }
        });
        try {
            if (!prepare) {
                loop.getRootNodes().update(BytecodeConfig.COMPLETE);
                assertFalse(Truffle.getRuntime().compileAOT(target));
            }
            Assert.assertEquals(103, caller.call(3));
            assertThrows(AOTTestLanguage.AOTTestException.class, () -> caller.call(1));
            assertNotNull(loop.getBytecodeNode().getTagTree());
            assertFalse(target.isValid());
        } finally {
            binding.dispose();
        }
        Assert.assertEquals(3, caller.call(3));
        return events;
    }
}
