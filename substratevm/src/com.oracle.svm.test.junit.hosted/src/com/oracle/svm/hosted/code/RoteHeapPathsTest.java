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
package com.oracle.svm.hosted.code;

import java.lang.reflect.Modifier;
import java.util.HashMap;

import org.junit.Assert;
import org.junit.Test;

public class RoteHeapPathsTest {
    @Test
    public void sdkRootsRequireTheExpectedOwnerFieldAndType() {
        String node = "Ljdk/graal/compiler/nodes/ReturnNode;";
        String type = "Ljdk/graal/compiler/graph/NodeClass;";
        Assert.assertEquals(type, RoteHeapPaths.constantType(node, "TYPE", type));
        Assert.assertNull(RoteHeapPaths.constantType(node, "OTHER", type));
        Assert.assertNull(RoteHeapPaths.constantType("Lapp/MyNode;", "TYPE", type));
        String register = "Ljdk/vm/ci/code/Register;";
        Assert.assertEquals(register, RoteHeapPaths.constantType("Ljdk/vm/ci/aarch64/AArch64;", "r5", register));
        Assert.assertNull(RoteHeapPaths.constantType(node, "TYPE", register));
        String optional = "Ljava/util/Optional;";
        Assert.assertEquals(optional, RoteHeapPaths.constantType(optional, "EMPTY", optional));
        Assert.assertNull(RoteHeapPaths.constantType(optional, "OTHER", optional));
        Assert.assertFalse(RoteHeapPaths.sdkConstant("Ljava/lang/ThreadLocal;"));
    }

    @Test
    public void onlyMatchPrivateFinalFactoryFields() {
        int member = Modifier.PRIVATE | Modifier.FINAL;
        int root = member | Modifier.STATIC;
        Assert.assertTrue(RoteHeapPaths.candidate("INSTANCE", root));
        Assert.assertTrue(RoteHeapPaths.candidate("IS_NULL_0", root));
        Assert.assertTrue(RoteHeapPaths.candidate("theUnsafe", root));
        Assert.assertFalse(RoteHeapPaths.candidate("IS_NULL_0", member));
        Assert.assertFalse(RoteHeapPaths.candidate("theUnsafe", member));
        Assert.assertFalse(RoteHeapPaths.candidate("INSTANCE", member));
        Assert.assertFalse(RoteHeapPaths.candidate("INSTANCE", Modifier.PRIVATE | Modifier.STATIC));
        Assert.assertFalse(RoteHeapPaths.candidate("INSTANCE", Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL));
        Assert.assertFalse(RoteHeapPaths.candidate("LIBRARIES", root));
        Assert.assertFalse(RoteHeapPaths.candidate("CACHE", member));
        Assert.assertFalse(RoteHeapPaths.candidate("uncachedDispatch", member));
        for (var name : new String[]{"uncachedCache", "cachedCache", "exportCache", "dispatchLibrary"}) {
            Assert.assertTrue(RoteHeapPaths.candidate(name, member));
            Assert.assertFalse(RoteHeapPaths.candidate(name, root));
            Assert.assertFalse(RoteHeapPaths.candidate(name, Modifier.PRIVATE));
        }
    }

    @Test
    public void bindGeneratedMessageAndUnsafeSingletonsByExactType() {
        String owner = "Lcom/oracle/truffle/api/interop/InteropLibraryGen;";
        String message = "Lcom/oracle/truffle/api/library/Message;";
        String impl = "Lcom/oracle/truffle/api/interop/InteropLibraryGen$MessageImpl;";
        String unsafe = "Lsun/misc/Unsafe;";
        Assert.assertEquals(impl, RoteHeapPaths.constantType(owner, "IS_NULL_0", message));
        Assert.assertEquals(impl, RoteHeapPaths.constantType(owner, "READ_MEMBER_101", message));
        Assert.assertNull(RoteHeapPaths.constantType(owner, "IS_NULL_", message));
        Assert.assertNull(RoteHeapPaths.constantType(owner, "IS_NULL_0X", message));
        Assert.assertNull(RoteHeapPaths.constantType(owner, "IS_NULL_0", impl));
        Assert.assertNull(RoteHeapPaths.constantType(impl, "IS_NULL_0", message));
        Assert.assertEquals(unsafe, RoteHeapPaths.constantType(unsafe, "theUnsafe", unsafe));
        Assert.assertNull(RoteHeapPaths.constantType(unsafe, "unsafe", unsafe));
        Assert.assertNull(RoteHeapPaths.constantType(owner, "theUnsafe", unsafe));
    }

    @Test
    public void rejectMultipleOwnersEvenAfterAnotherMatch() {
        var roots = new HashMap<String, Object>();
        var owner = new Object();
        RoteHeapPaths.addUnique(roots, "Factory", owner);
        Assert.assertSame(owner, roots.get("Factory"));
        RoteHeapPaths.addUnique(roots, new String("Factory"), new Object());
        Assert.assertNull(roots.get("Factory"));
        RoteHeapPaths.addUnique(roots, "Factory", owner);
        Assert.assertNull(roots.get("Factory"));
    }

    @Test
    public void rejectAliasesWithoutLosingIndependentPaths() {
        var paths = new HashMap<Object, String>();
        var cache = new Object();
        var other = new Object();
        RoteHeapPaths.addUnique(paths, cache, "First.INSTANCE.uncachedCache");
        RoteHeapPaths.addUnique(paths, other, "Second.INSTANCE.uncachedCache");
        RoteHeapPaths.addUnique(paths, cache, "First.INSTANCE.cachedCache");
        Assert.assertNull(paths.get(cache));
        Assert.assertEquals("Second.INSTANCE.uncachedCache", paths.get(other));
        Assert.assertNull(paths.get(new Object()));
    }
}
