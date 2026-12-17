/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.tools.replay;

import com.oracle.truffle.api.ContextLocal;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.EventContext;
import com.oracle.truffle.api.instrumentation.ExecutionEventNode;
import com.oracle.truffle.api.instrumentation.SourceSectionFilter;
import com.oracle.truffle.api.instrumentation.StandardTags.RootTag;
import com.oracle.truffle.api.instrumentation.StandardTags.StatementTag;
import com.oracle.truffle.api.instrumentation.TruffleInstrument;

/**
 * Look up this service before opening a debugger session so that the timeline advances before
 * debugger callbacks. Each context opts in independently on its guest execution thread.
 */
@TruffleInstrument.Registration(id = TimelineInstrument.ID, name = "Replay Timeline", services = TimelineInstrument.class)
public final class TimelineInstrument extends TruffleInstrument {

    public static final String ID = "replay-timeline";

    private final ContextLocal<Timeline> timelines = locals.createContextLocal(context -> new Timeline());

    @Override
    protected void onCreate(Env env) {
        SourceSectionFilter filter = SourceSectionFilter.newBuilder().tagIs(RootTag.class, StatementTag.class).includeInternal(false).sourceSectionAvailableOnly(true).build();
        env.getInstrumenter().attachExecutionEventFactory(filter, TimelineNode::new);
        env.registerService(this);
    }

    public Timeline current() {
        return timelines.get();
    }

    private final class TimelineNode extends ExecutionEventNode {

        private final EventContext context;
        private final boolean root;
        private final boolean statement;

        TimelineNode(EventContext context) {
            this.context = context;
            this.root = context.hasTag(RootTag.class);
            this.statement = context.hasTag(StatementTag.class);
        }

        @Override
        protected void onEnter(VirtualFrame frame) {
            Timeline timeline = current();
            if (root) {
                timeline.enterRoot();
            }
            if (statement) {
                timeline.enterStatement(context);
            }
        }

        // ExecutionEventNode routes yield and resume through return and enter respectively.
        @Override
        protected void onReturnValue(VirtualFrame frame, Object result) {
            if (root) {
                current().leaveRoot();
            }
        }

        @Override
        protected void onReturnExceptional(VirtualFrame frame, Throwable exception) {
            if (root) {
                current().leaveRoot();
            }
        }
    }
}
