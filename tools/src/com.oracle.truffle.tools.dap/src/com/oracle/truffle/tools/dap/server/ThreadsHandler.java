/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.tools.dap.server;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.debug.Breakpoint;
import com.oracle.truffle.api.debug.DebugException;
import com.oracle.truffle.api.debug.DebugStackFrame;
import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.api.instrumentation.ThreadsListener;
import com.oracle.truffle.tools.dap.replay.ReplayController;
import com.oracle.truffle.tools.dap.types.ContinuedEvent;
import com.oracle.truffle.tools.dap.types.DebugProtocolClient;
import com.oracle.truffle.tools.dap.types.OutputEvent;
import com.oracle.truffle.tools.dap.types.StoppedEvent;
import com.oracle.truffle.tools.dap.types.ThreadEvent;
import com.oracle.truffle.tools.dap.types.Variable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ThreadsHandler implements ThreadsListener {

    private static final Pattern LOGMESSAGE_VARIABLE_REGEXP = Pattern.compile("\\{(.*?)\\}");

    private final ExecutionContext context;
    private final DebuggerSession debuggerSession;
    private final Map<Thread, Integer> thread2Ids = new LinkedHashMap<>();
    private final Map<Integer, Thread> id2threads = new HashMap<>();
    private final Map<Integer, SuspendedThreadInfo> suspendedThreads = new HashMap<>();

    private int lastThreadId = 0;
    private int lastRefId = 0;
    private boolean disposed;
    // A seek can replace the guest context and its thread ID before the next stop.
    private volatile ReplayController.Command pendingSeek;

    public ThreadsHandler(ExecutionContext context, DebuggerSession debuggerSession) {
        this.context = context;
        this.debuggerSession = debuggerSession;
    }

    @Override
    public void onThreadInitialized(TruffleContext ctx, Thread thread) {
        Integer id;
        synchronized (thread2Ids) {
            id = ++lastThreadId;
            thread2Ids.put(thread, id);
            id2threads.put(id, thread);
        }
        DebugProtocolClient client = context.getClient();
        if (client != null) {
            client.thread(ThreadEvent.EventBody.create("started", id));
        }
    }

    @Override
    public void onThreadDisposed(TruffleContext ctx, Thread thread) {
        Integer id;
        synchronized (thread2Ids) {
            id = thread2Ids.remove(thread);
            id2threads.remove(id);
        }
        if (id != null) {
            DebugProtocolClient client = context.getClient();
            if (client != null) {
                client.thread(ThreadEvent.EventBody.create("exited", id));
            }
        }
    }

    public List<com.oracle.truffle.tools.dap.types.Thread> getThreads() {
        synchronized (thread2Ids) {
            final List<com.oracle.truffle.tools.dap.types.Thread> ret = new ArrayList<>(thread2Ids.size());
            for (Map.Entry<Thread, Integer> entry : thread2Ids.entrySet()) {
                ret.add(com.oracle.truffle.tools.dap.types.Thread.create(entry.getValue(), entry.getKey().getName()));
            }
            return ret;
        }
    }

    List<Breakpoint> replayBreakpoints(SuspendedEvent event) {
        List<Breakpoint> hits = new ArrayList<>();
        BreakpointsHandler handler = context.getBreakpointsHandler();
        for (Breakpoint bp : event.getBreakpoints()) {
            if (handler.checkConditions(bp, event.getTopStackFrame())) {
                String message = handler.getLogMessage(bp);
                if (message == null) {
                    hits.add(bp);
                } else if (pendingSeek == null) {
                    // The recorder suppresses program output. Send only live debugger logpoints.
                    DebugProtocolClient client = context.getClient();
                    if (client != null) {
                        client.output(OutputEvent.EventBody.create(formatLog(event, message) + System.lineSeparator()).setCategory("console"));
                    }
                }
            }
        }
        return hits;
    }

    private String formatLog(SuspendedEvent event, String message) {
        Matcher matcher = LOGMESSAGE_VARIABLE_REGEXP.matcher(message);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String expression = matcher.group(1);
            String value;
            try {
                value = context.evaluate(expression, () -> VariablesHandler.getDebugValue(event.getTopStackFrame(), expression).toDisplayString());
            } catch (DebugException ex) {
                value = "Error: " + ex.getLocalizedMessage();
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        return matcher.appendTail(result).toString();
    }

    void threadSuspended(Thread thread, SuspendedEvent event, List<Breakpoint> breakpoints) {
        SuspendedThreadInfo info = null;
        synchronized (thread2Ids) {
            if (disposed) {
                return;
            }
            Integer id = thread2Ids.get(thread);
            if (id != null) {
                info = new SuspendedThreadInfo(id, event);
                suspendedThreads.put(id, info);
            }
        }
        if (info != null) {
            String reason = null;
            String description = null;
            List<String> logMessages = new ArrayList<>();
            boolean stop = true;
            for (Breakpoint bp : breakpoints) {
                String logMessage = context.getBreakpointsHandler().getLogMessage(bp);
                if (logMessage != null) {
                    logMessages.add(logMessage);
                }
                stop &= info.isReplay() || context.getBreakpointsHandler().checkConditions(bp, event.getTopStackFrame());
                switch (bp.getKind()) {
                    case EXCEPTION:
                        reason = "exception";
                        description = "Paused on exception";
                        break;
                    case HALT_INSTRUCTION:
                        reason = "debugger_statement";
                        description = "Paused on debugger statement";
                        break;
                    case SOURCE_LOCATION:
                        reason = "breakpoint";
                        description = "Paused on breakpoint";
                }
            }
            if (stop) {
                if (logMessages.isEmpty()) {
                    DebugException exception = event.getException();
                    if (exception != null) {
                        boolean uncaught = exception.getCatchLocation() == null;
                        description = uncaught ? "Paused on uncaught exception" : "Paused on caught exception";
                    }
                    if (reason == null && info.isReplay()) {
                        if (pendingSeek == ReplayController.Command.STEP_BACK || event.isStep()) {
                            reason = "step";
                            description = "Paused after step";
                        } else {
                            reason = "pause";
                            description = "Paused";
                        }
                    } else if (reason == null) {
                        reason = "debugger_statement";
                        description = "Paused on debugger statement";
                    }
                    pendingSeek = null;
                    DebugProtocolClient client = context.getClient();
                    if (client != null) {
                        client.stopped(StoppedEvent.EventBody.create(reason).setThreadId(info.getThreadId()).setDescription(description));
                    }
                } else {
                    info.executables.add(i -> {
                        for (String logMessage : logMessages) {
                            context.getInfo().println(formatLog(event, logMessage));
                        }
                        return true;
                    });
                }
                info.runExecutables();
            }
        }
    }

    public void executeInSuspendedThread(int id, Function<SuspendedThreadInfo, Boolean> task) {
        synchronized (thread2Ids) {
            SuspendedThreadInfo info = suspendedThreads.get(id);
            if (info == null) {
                for (SuspendedThreadInfo sti : suspendedThreads.values()) {
                    if (sti.id2Refs.containsKey(id)) {
                        info = sti;
                        break;
                    }
                }
            }
            if (info != null) {
                info.executables.add(task);
                return;
            }
        }
        task.apply(null);
    }

    public void threadResumed(int threadId) {
        synchronized (thread2Ids) {
            suspendedThreads.remove(threadId);
            // Replay may replace the context on the same thread. Never recycle a stale handle.
            if (suspendedThreads.isEmpty() && context.getReplayController() == null) {
                lastRefId = 0;
            }
        }
        DebugProtocolClient client = context.getClient();
        if (client != null) {
            client.continued(ContinuedEvent.EventBody.create(threadId).setAllThreadsContinued(false));
        }
    }

    public boolean pause(int threadId) {
        Thread t;
        synchronized (thread2Ids) {
            t = id2threads.get(threadId);
        }
        if (t != null) {
            debuggerSession.suspend(t);
            return true;
        }
        return false;
    }

    void dispose() {
        synchronized (thread2Ids) {
            disposed = true;
            // We need to resume all suspended threads
            for (SuspendedThreadInfo info : suspendedThreads.values()) {
                info.resume();
            }
        }
    }

    public final class SuspendedThreadInfo {

        private final int threadId;
        private final SuspendedEvent event;
        private final Map<Object, Integer> ref2Ids = new HashMap<>(100);
        private final Map<Integer, Object> id2Refs = new HashMap<>(100);
        private final BlockingQueue<Function<SuspendedThreadInfo, Boolean>> executables = new LinkedBlockingQueue<>();

        private SuspendedThreadInfo(int threadId, SuspendedEvent event) {
            this.threadId = threadId;
            this.event = event;
        }

        boolean isReplay() {
            return context.getReplayController() != null;
        }

        Variable evaluate(DebugStackFrame frame, String expression) {
            return context.evaluate(expression, () -> VariablesHandler.createVariable(this, frame.eval(expression), ""));
        }

        boolean prepareSeek(ReplayController controller, ReplayController.Command command) {
            if (!controller.prepareSeek(command, threadId, event)) {
                return false;
            }
            context.getBreakpointsHandler().resetReplayHits();
            pendingSeek = command;
            return true;
        }

        public int getThreadId() {
            return threadId;
        }

        public SuspendedEvent getSuspendedEvent() {
            return event;
        }

        public int getId(Object ref) {
            Integer id;
            synchronized (thread2Ids) {
                id = ref2Ids.get(ref);
                if (id == null) {
                    id = ++lastRefId;
                    ref2Ids.put(ref, id);
                    id2Refs.put(id, ref);
                }
            }
            return id;
        }

        public <T> T getById(Class<T> cls, int id) {
            Object ref;
            synchronized (thread2Ids) {
                ref = id2Refs.get(id);
            }
            return cls.isInstance(ref) ? cls.cast(ref) : null;
        }

        private void resume() {
            // Provide an executable that returns true to resume
            executables.add(info -> true);
        }

        private void runExecutables() {
            boolean resume = false;
            while (!resume) {
                try {
                    Function<SuspendedThreadInfo, Boolean> task = executables.take();
                    resume = task.apply(this);
                } catch (InterruptedException ex) {
                    // Interrupted, resume...
                    break;
                }
            }
            threadResumed(threadId);
            Function<SuspendedThreadInfo, Boolean> task;
            while ((task = executables.poll()) != null) {
                task.apply(null);
            }
        }
    }
}
