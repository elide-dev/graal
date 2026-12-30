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
package com.oracle.svm.core.code;

import com.oracle.svm.core.compress.CompressedBlob;
import java.util.List;
import java.util.function.Function;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CodePointer;

import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Publish the completed code tables in the isolated guest. The host keeps the original byte
 * tables for verification. All guest references are resolved before sealing the image heap.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestImageCodeInfo {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType type = guest.lookupType(ImageCodeInfo.class);
    private final JavaConstant target = guest.invokeStatic(guest.lookupMethod(guest.lookupType(CodeInfoTable.class), "getCurrentLayerImageCodeCache"));

    private GuestImageCodeInfo() {
    }

    public static void install(ResolvedJavaType[] classes, Function<JavaConstant, JavaConstant> guestObject) {
        new GuestImageCodeInfo().installTables(CodeInfoTable.getCurrentLayerImageCodeCache(), classes, guestObject);
    }

    private void installTables(ImageCodeInfo source, ResolvedJavaType[] classes, Function<JavaConstant, JavaConstant> guestObject) {
        var info = source.getHostedImageCodeInfo();
        var location = guest.lookupMethod(type, "setCodeLocation", CodePointer.class, long.class);
        guest.invoke(location, target, MethodRefSupport.asGuestReference((MethodRef) info.getCodeStart()), JavaConstant.forLong(info.getCodeSize().rawValue()));
        write("methodTableFirstId", JavaConstant.forInt(info.getMethodTableFirstId()));
        write("methodTableEntryCount", JavaConstant.forInt(info.getMethodCount()));
        write("codeInfoIndexEntriesPerBlock", JavaConstant.forInt(info.getCodeInfoIndexEntriesPerBlock()));
        writeBytes("codeInfoIndex", source.codeInfoIndex);
        writeBytes("codeInfoEncodings", source.codeInfoEncodings);
        writeBytes("codeInfoDefaultFrameInfoIndexes", source.codeInfoDefaultFrameInfoIndexes);
        writeBytes("referenceMapEncoding", source.referenceMapEncoding);
        writeBytes("frameInfoEncodings", source.frameInfoEncodings);
        if (source.frameInfoBlob != null) {
            source.guestFrameInfo = new CompressedBlob.GuestCopies();
            write("frameInfoBlob", source.guestFrameInfo.copy(source.frameInfoBlob));
        }
        if (source.frameSamples != null) {
            write("frameSamples", guest.getSnippetReflection().forObject(source.frameSamples));
        }
        write("frameInfoDeoptStart", JavaConstant.forInt(source.frameInfoDeoptStart));
        write("frameInfoMaxSliceBytes", JavaConstant.forInt(source.frameInfoMaxSliceBytes));
        writeBytes("methodTable", source.methodTable);
        write("memberNames", guest.asGuestStringArray(source.memberNames));
        write("otherStrings", guest.asGuestStringArray(source.otherStrings));

        JavaConstant[] mirrors = new JavaConstant[classes.length];
        for (int i = 0; i < classes.length; i++) {
            mirrors[i] = classes[i] == null ? JavaConstant.NULL_POINTER : guest.getProviders().getConstantReflection().asJavaClass(classes[i]);
        }
        write("classes", guest.asArrayConstant(guest.elements.java_lang_Class, mirrors));
        JavaConstant[] constants = new JavaConstant[source.objectConstants.length];
        for (int i = 0; i < constants.length; i++) {
            constants[i] = guestObject.apply((JavaConstant) source.objectConstants[i]);
        }
        write("objectConstants", guest.asArrayConstant(guest.elements.java_lang_Object, constants));
    }

    private void writeBytes(String field, byte[] bytes) {
        write(field, bytes == null ? JavaConstant.NULL_POINTER : guest.getSnippetReflection().forObject(bytes));
    }

    private void write(String field, JavaConstant value) {
        guest.writeField(JVMCIReflectionUtil.getUniqueDeclaredField(type, field), target, value);
    }

    static void registerAsImmutable(JVMCIFeatureAccess.AfterCompilationAccess access) {
        GuestImageCodeInfo info = new GuestImageCodeInfo();
        access.registerAsImmutable(info.target);
        ImageCodeInfo source = CodeInfoTable.getCurrentLayerImageCodeCache();
        if (source.frameInfoBlob != null) {
            source.frameInfoBlob.registerAsImmutable(value -> access.registerAsImmutable(source.guestFrameInfo.copy(value)));
        }
        for (String field : List.of("codeInfoIndex", "codeInfoEncodings", "codeInfoDefaultFrameInfoIndexes", "referenceMapEncoding", "frameInfoEncodings",
                        "objectConstants", "classes", "memberNames", "otherStrings", "methodTable")) {
            JavaConstant value = JVMCIReflectionUtil.readInstanceField(info.target, info.type, field);
            if (value.isNonNull()) {
                access.registerAsImmutable(value);
            }
        }
    }
}
