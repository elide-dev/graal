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
package com.oracle.svm.hosted;

import java.lang.reflect.Modifier;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleClass;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleField;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleMethodDescriptor;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;

public class JNIAccessibleMetadataTest {
    static class Example {
        Example(int index, String[][] values) {
        }
    }

    @Test
    public void hostedDescriptorsMatchRuntimeLookups() throws NoSuchMethodException {
        String signature = "(I[[Ljava/lang/String;)V";
        var descriptor = JNIAccessibleMethodDescriptor.ofHosted("<init>", signature);
        var reflected = JNIAccessibleMethodDescriptor.of(Example.class.getDeclaredConstructor(int.class, String[][].class));
        Assert.assertEquals(reflected, descriptor);
        Assert.assertEquals(reflected.hashCode(), descriptor.hashCode());
        Assert.assertTrue(descriptor.isConstructor());
        Assert.assertFalse(descriptor.isClassInitializer());

        var owner = new JNIAccessibleClass(Example.class, true);
        var constructor = owner.addOrUpdateMethod(descriptor.getName(), descriptor.getSignature(), Modifier.PUBLIC, true, false);
        Assert.assertTrue(constructor.isPreserved());
        var lookup = new JNIAccessibleMethodDescriptor("<init>", signature);
        Assert.assertSame(constructor, owner.getMethod(lookup));
        Assert.assertTrue(constructor.isConstructor());
        Assert.assertNull(owner.addOrUpdateMethod(reflected.getName(), reflected.getSignature(), Modifier.PUBLIC, false, false));
        Assert.assertFalse(constructor.isPreserved());
        Assert.assertEquals(Modifier.PUBLIC, constructor.getModifiers());
    }

    @Test
    public void negativeLookupIgnoresOnlyTheReturnType() {
        var owner = new JNIAccessibleClass(Example.class, false);
        var negative = owner.addOrUpdateMethod("missing", "(I)", 0, false, true);
        Assert.assertTrue(negative.isNegative());
        Assert.assertSame(negative, owner.getMethod(new JNIAccessibleMethodDescriptor("missing", "(I)V")));
        Assert.assertSame(negative, owner.getMethod(new JNIAccessibleMethodDescriptor("missing", "(I)Ljava/lang/Object;")));
        Assert.assertNull(owner.getMethod(new JNIAccessibleMethodDescriptor("missing", "(J)V")));
        Assert.assertNull(owner.getMethod(new JNIAccessibleMethodDescriptor("missing", "invalid")));
        Assert.assertNull(owner.getMethod(new JNIAccessibleMethodDescriptor("other", "(I)V")));
    }

    @Test
    public void fieldIdPreservesOffsetAndStaticBitAcrossRegistrationUpdates() {
        var owner = new JNIAccessibleClass(Example.class, true);
        var field = owner.addOrUpdateField("value", Modifier.STATIC, true, false);
        Assert.assertNull(owner.addOrUpdateField("value", Modifier.STATIC, false, false));
        Assert.assertSame(field, owner.getField("value"));
        field.finishBeforeCompilation(48, MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER, null);
        Assert.assertTrue(field.isStatic());
        Assert.assertFalse(field.isNegative());
        Assert.assertFalse(field.isPreserved());
        Assert.assertEquals(48, JNIAccessibleField.getOffsetFromId(field.getId()).rawValue());
        Assert.assertEquals(MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER, JNIAccessibleField.getLayerNumberFromId(field.getId()));
    }
}
