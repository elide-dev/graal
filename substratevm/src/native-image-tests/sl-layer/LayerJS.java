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

import middle.Middle;

public final class LayerJS {
    public static void main(String[] args) {
        try (Context context = Context.create("js")) {
            var languages = context.getEngine().getLanguages().keySet();
            if (!languages.equals(Set.of("js"))) {
                throw new AssertionError(languages);
            }
            var twice = context.eval("js", "(x) => /^-?[0-9]+$/.test(String(x)) ? x * 2 : NaN");
            int result = twice.execute(Middle.twiceIncrement(Integer.parseInt(args[0]))).asInt();
            System.out.println(result);
        }
    }
}
