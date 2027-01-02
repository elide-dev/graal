/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.jdk.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.management.PlatformManagedObject;
import java.util.List;

import javax.management.ObjectName;

import org.junit.Test;

public class MXBeansTest {
    private interface Parent extends PlatformManagedObject {
    }

    private interface Child extends Parent {
    }

    private record Bean(int id) implements VMManagementBean, Child {
        @Override
        public ObjectName getObjectName() {
            return null;
        }
    }

    @Test
    public void singletonAndParentUseIdentity() {
        ManagementSupport.MXBeans registry = new ManagementSupport.MXBeans();
        Bean bean = new Bean(1);
        registry.addSingleton(Child.class, bean);
        assertSame(bean, registry.get(Child.class));
        assertSame(bean, registry.get(Parent.class));
        assertTrue(registry.contains(bean));
        assertFalse(registry.contains(new Bean(1)));
        assertNull(registry.get(PlatformManagedObject.class));
    }

    @Test
    public void listRegistrationPreservesOrder() {
        ManagementSupport.MXBeans registry = new ManagementSupport.MXBeans();
        registry.addList(Child.class, List.of());
        assertEquals(List.of(), registry.get(Parent.class));
        Bean first = new Bean(2);
        Bean second = new Bean(1);
        registry.addList(Child.class, List.of(first));
        registry.addList(Child.class, List.of(second));
        assertEquals(List.of(first, second), registry.get(Child.class));
        assertEquals(List.of(first, second), registry.get(Parent.class));
        assertTrue(registry.contains(second));
    }
}
