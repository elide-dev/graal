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
package jdk.graal.compiler.truffle.test;

import static org.junit.Assert.assertEquals;

import org.graalvm.polyglot.Context;
import org.junit.Test;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.api.strings.TruffleString.Encoding;
import com.oracle.truffle.runtime.OptimizedCallTarget;

public class StringLoopCountTest {

    private static final int POLL_INTERVAL = 1 << 20;

    private static final class SearchRoot extends RootNode {
        @Child private TruffleString.IndexOfCodePointNode forward = TruffleString.IndexOfCodePointNode.create();
        @Child private TruffleString.LastIndexOfCodePointNode backward = TruffleString.LastIndexOfCodePointNode.create();
        @Child private TruffleString.LastIndexOfStringNode backwardString = TruffleString.LastIndexOfStringNode.create();

        SearchRoot() {
            super(null);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            Object[] args = frame.getArguments();
            TruffleString text = (TruffleString) args[0];
            int from = (int) args[1];
            int to = (int) args[2];
            if (args.length == 4) {
                return backwardString.execute(text, (TruffleString) args[3], from, to, Encoding.UTF_8);
            }
            if (from > to) {
                return backward.execute(text, '.', from, to, Encoding.UTF_8);
            }
            return forward.execute(text, '.', from, to, Encoding.UTF_8);
        }
    }

    private static void check(TruffleString text, int from, int to) {
        OptimizedCallTarget target = (OptimizedCallTarget) new SearchRoot().getCallTarget();
        assertEquals(-1, target.call(text, from, to));
        int chunks = Math.abs(from - to) / POLL_INTERVAL;
        assertEquals("search from " + from + " to " + to, 1 + chunks * POLL_INTERVAL, target.getCallAndLoopCount());
    }

    @Test
    public void testSearchProgress() {
        try (Context context = Context.newBuilder().allowExperimentalOptions(true).option("engine.Compilation", "false").build()) {
            context.enter();
            try {
                check(TruffleString.fromJavaStringUncached("abcdefg", Encoding.UTF_8), 7, 0);
                // A variable-width string takes the iterator path and backtracks past index zero.
                OptimizedCallTarget target = (OptimizedCallTarget) new SearchRoot().getCallTarget();
                TruffleString haystack = TruffleString.fromJavaStringUncached("a\u00e9", Encoding.UTF_8);
                TruffleString needle = TruffleString.fromJavaStringUncached("b\u00e9", Encoding.UTF_8);
                assertEquals(-1, target.call(haystack, 2, 0, needle));
                assertEquals(1, target.getCallAndLoopCount());

                TruffleString text = TruffleString.fromJavaStringUncached("a".repeat(2 * POLL_INTERVAL + 8), Encoding.UTF_8);
                check(text, POLL_INTERVAL - 1, POLL_INTERVAL + 1);
                check(text, POLL_INTERVAL + 1, POLL_INTERVAL - 1);
                for (int length : new int[]{POLL_INTERVAL - 1, POLL_INTERVAL, POLL_INTERVAL + 1, 2 * POLL_INTERVAL}) {
                    check(text, 7, 7 + length);
                    check(text, 7 + length, 7);
                }
            } finally {
                context.leave();
            }
        }
    }
}
