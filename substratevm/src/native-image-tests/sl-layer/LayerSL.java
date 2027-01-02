/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Value;

import example.Arithmetic;

public final class LayerSL {
    @HostAccess.Optimized
    @FunctionalInterface
    public interface Twice {
        int apply(int input);
    }

    public static void main(String[] args) {
        int input = Integer.parseInt(args[0]);
        try (Context context = Context.newBuilder("sl").allowExperimentalOptions(true).build()) {
            var languages = context.getEngine().getLanguages().keySet();
            if (!languages.equals(Set.of("sl"))) {
                throw new AssertionError(languages);
            }
            context.eval("sl", "function twice(x) { return x * 2; }");
            context.eval("sl", "function capture() { return stacktrace(); }");
            String trace = context.getBindings("sl").getMember("capture").execute().asString();
            if (!trace.contains("Frame: root capture")) {
                throw new AssertionError(trace);
            }
            System.out.println("Guest stack walk passed");
            Value twice = context.getBindings("sl").getMember("twice");
            Twice proxy = twice.as(Twice.class);
            Class<?> type = proxy.getClass();
            ClassLoader loader = type.getClassLoader();
            if (loader == null || loader == Twice.class.getClassLoader() || !type.getName().startsWith("com.oracle.truffle.polyglot.generated.$GeneratedProxy$") ||
                            loader.getDefinedPackage(type.getPackageName()) != type.getPackage() || proxy.apply(input) != input * 2) {
                throw new AssertionError(type);
            }
            int answer = 0;
            for (int i = 0; i < 20000; i++) {
                answer = twice.execute(Arithmetic.increment(input + (i & 1))).asInt();
                if (answer != (input + (i & 1) + 1) * 2) {
                    throw new AssertionError(answer);
                }
            }
            System.out.println(context.getEngine().getImplementationName() + " " + answer);
        }
    }
}
