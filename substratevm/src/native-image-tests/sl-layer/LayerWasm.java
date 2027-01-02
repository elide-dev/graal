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
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.ByteSequence;

import middle.Middle;

public final class LayerWasm {
    // (module (func (export "twice") (param i32) (result i32) local.get 0 i32.const 2 i32.mul))
    private static final byte[] MODULE = {
                    0, 97, 115, 109, 1, 0, 0, 0,
                    1, 6, 1, 96, 1, 127, 1, 127,
                    3, 2, 1, 0,
                    7, 9, 1, 5, 116, 119, 105, 99, 101, 0, 0,
                    10, 9, 1, 7, 0, 32, 0, 65, 2, 108, 11
    };

    public static void main(String[] args) throws Exception {
        try (Context context = Context.create("wasm")) {
            var languages = context.getEngine().getLanguages().keySet();
            if (!languages.equals(Set.of("wasm"))) {
                throw new AssertionError(languages);
            }
            var module = context.eval(Source.newBuilder("wasm", ByteSequence.create(MODULE), "twice.wasm").build());
            int result = module.newInstance().getMember("exports").getMember("twice").execute(Middle.twiceIncrement(Integer.parseInt(args[0]))).asInt();
            System.out.println(result);
        }
    }
}
