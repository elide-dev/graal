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

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CodePointer;

import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.options.OptionValues;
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

    /** The decoder constants are folded when compiling the native builder. */
    public static boolean matchesEncoding(OptionValues options) {
        return CodeInfoDecoder.indexGranularity() == CodeInfoDecoder.Options.CodeInfoIndexGranularity.getValue(options) &&
                        FrameInfoDecoder.includeCompressedFrameBci() == CodeInfoEncoder.Options.IncludeFrameByteCodeIndex.getValue(options) &&
                        !CodeInfoEncoder.shouldEncodeMethodSignatureAndModifiers();
    }

    public static void install(ResolvedJavaType[] classes, Function<JavaConstant, JavaConstant> guestObject) {
        new GuestImageCodeInfo().installTables(CodeInfoTable.getCurrentLayerImageCodeCache(), classes, guestObject);
    }

    /** Publish uncompressed code tables without materializing a builder-side word adapter. */
    public static void install(CodeInfoEncoder.EncodedCodeInfo tables, ResolvedJavaType[] classes, JavaConstant firstMethod, long codeSize, int deoptStart,
                    Function<JavaConstant, JavaConstant> guestObject) {
        GuestImageCodeInfo info = new GuestImageCodeInfo();
        info.setLocation(firstMethod, codeSize);
        info.write("methodTableFirstId", JavaConstant.forInt(tables.methodTableFirstId()));
        info.write("methodTableEntryCount", JavaConstant.forInt(tables.methodTableEntryCount()));
        info.write("codeInfoIndexEntriesPerBlock", JavaConstant.forInt(tables.codeInfoIndexEntriesPerBlock()));
        info.writeBytes("codeInfoIndex", tables.codeInfoIndex());
        info.writeBytes("codeInfoEncodings", tables.codeInfoEncodings());
        info.writeBytes("codeInfoDefaultFrameInfoIndexes", tables.codeInfoDefaultFrameInfoIndexes());
        info.writeBytes("referenceMapEncoding", tables.stackReferenceMapEncoding());
        info.writeBytes("frameInfoEncodings", tables.frameInfoEncodings());
        info.write("frameInfoDeoptStart", JavaConstant.forInt(deoptStart));
        info.writeBytes("methodTable", tables.methodTable());
        info.writeReferences(classes, tables.encodings().memberNamesArray(), tables.encodings().otherStringsArray(), tables.encodings().objectConstantsArray(), guestObject);
    }

    private void setLocation(JavaConstant firstMethod, long codeSize) {
        var location = guest.lookupMethod(type, "setCodeLocation", CodePointer.class, long.class);
        guest.invoke(location, target, firstMethod, JavaConstant.forLong(codeSize));
    }

    private void installTables(ImageCodeInfo source, ResolvedJavaType[] classes, Function<JavaConstant, JavaConstant> guestObject) {
        var info = source.getHostedImageCodeInfo();
        setLocation(MethodRefSupport.asGuestReference((MethodRef) info.getCodeStart()), info.getCodeSize().rawValue());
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
        writeReferences(classes, source.memberNames, source.otherStrings, source.objectConstants, guestObject);
    }

    private void writeReferences(ResolvedJavaType[] classes, String[] memberNames, String[] otherStrings, Object[] objectConstants, Function<JavaConstant, JavaConstant> guestObject) {
        write("memberNames", guest.asGuestStringArray(memberNames));
        write("otherStrings", guest.asGuestStringArray(otherStrings));

        JavaConstant[] mirrors = new JavaConstant[classes.length];
        for (int i = 0; i < classes.length; i++) {
            mirrors[i] = classes[i] == null ? JavaConstant.NULL_POINTER : guest.getProviders().getConstantReflection().asJavaClass(classes[i]);
        }
        write("classes", guest.asArrayConstant(guest.elements.java_lang_Class, mirrors));
        JavaConstant[] constants = new JavaConstant[objectConstants.length];
        for (int i = 0; i < constants.length; i++) {
            constants[i] = guestObject.apply((JavaConstant) objectConstants[i]);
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
        if (!ImageInfo.inImageRuntimeCode()) {
            ImageCodeInfo source = CodeInfoTable.getCurrentLayerImageCodeCache();
            if (source.frameInfoBlob != null) {
                source.frameInfoBlob.registerAsImmutable(value -> access.registerAsImmutable(source.guestFrameInfo.copy(value)));
            }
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
