/*
 * Copyright (c) 2013, 2017, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.svm.shared.util.VMError.shouldNotReachHere;

import java.util.function.Function;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.RelocatedPointer;
import org.graalvm.nativeimage.impl.CEntryPointLiteralCodePointer;
import org.graalvm.word.ComparableWord;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.heap.HostedValuesProvider;
import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.CompilationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.PatchedWordConstant;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;

@AutomaticallyRegisteredFeature
public class CEntryPointLiteralFeature implements InternalFeature {

    /**
     * A literal can be read before the heap scanner knows that it is reachable. Preserve its guest
     * identity until the replacer registers the entry point. Only the compiled stub has an address.
     */
    public record GuestLiteral(JavaConstant pointer) implements RelocatedPointer {
        @Override
        public long rawValue() {
            throw shouldNotReachHere("Cannot read an unresolved entry point address");
        }

        @Override
        public boolean equal(ComparableWord other) {
            throw shouldNotReachHere("Cannot compare unresolved entry point addresses");
        }

        @Override
        public boolean notEqual(ComparableWord other) {
            throw shouldNotReachHere("Cannot compare unresolved entry point addresses");
        }
    }

    class CEntryPointLiteralObjectReplacer implements Function<JavaConstant, JavaConstant> {
        private final AnalysisUniverse universe;
        private final HostedValuesProvider hostedValuesProvider;

        CEntryPointLiteralObjectReplacer(AnalysisUniverse universe) {
            this.universe = universe;
            this.hostedValuesProvider = universe.getHostedValuesProvider();
        }

        @Override
        public JavaConstant apply(JavaConstant source) {
            if (!(source instanceof PatchedWordConstant patchedWord)) {
                return source;
            }
            GuestAccess guest = GuestAccess.get();
            JavaConstant literal;
            if (patchedWord.getRelocation() instanceof PatchedWordConstant.EntryPoint entryPoint) {
                literal = entryPoint.literal();
            } else if (ImageInfo.inImageRuntimeCode()) {
                return source;
            } else if (patchedWord.getRelocation() instanceof GuestLiteral original) {
                literal = original.pointer();
            } else if (patchedWord.getRelocation() instanceof CEntryPointLiteralCodePointer original) {
                literal = guest.getSnippetReflection().forObject(original);
            } else {
                return source;
            }

            var pointerType = guest.lookupType(CEntryPointLiteralCodePointer.class);
            JavaConstant declaringClass = JVMCIReflectionUtil.readInstanceField(literal, pointerType, "definingClass");
            JavaConstant name = JVMCIReflectionUtil.readInstanceField(literal, pointerType, "methodName");
            JavaConstant parameters = JVMCIReflectionUtil.readInstanceField(literal, pointerType, "parameterTypes");
            ResolvedJavaMethod target = JVMCIReflectionUtil.getUniqueDeclaredMethod(guest.getProviders().getConstantReflection().asJavaType(declaringClass),
                            guest.asHostString(name), guest.asResolvedJavaTypes(parameters));
            AnalysisMethod method = universe.lookup(target);
            if (metaAccess.getUniverse() == universe) {
                UserError.guarantee(GuestAnnotationAccess.isAnnotationPresent(method, CEntryPoint.class), "Method referenced by %s must be annotated with @%s: %s",
                                CEntryPointLiteral.class.getSimpleName(), CEntryPoint.class.getSimpleName(), method);
                CEntryPointCallStubSupport.singleton().registerStubForMethod(method, () -> CEntryPointData.create(method));
                return source;
            }

            // Only during compilation and native image writing do we have the actual stub.
            AnalysisMethod stub = CEntryPointCallStubSupport.singleton().getStubForMethod(method);
            HostedMethod hStub = (HostedMethod) metaAccess.getUniverse().lookup(stub);
            assert hStub.wrapped.isNativeEntryPoint();
            assert hStub.isCompiled() || hStub.wrapped.isInSharedLayer();
            if (ImageInfo.inImageRuntimeCode()) {
                return new PatchedWordConstant(new PatchedWordConstant.MethodAddress(hStub), patchedWord.getType());
            }
            return hostedValuesProvider.forObject(MethodRefSupport.createMethodPointer(hStub));
        }
    }

    protected UniverseMetaAccess metaAccess;
    protected BigBang bb;

    @Override
    public void duringSetup(DuringSetupAccess a) {
        DuringSetupAccessImpl config = (DuringSetupAccessImpl) a;

        metaAccess = config.getMetaAccess();
        bb = config.getBigBang();
        config.registerJVMCIObjectReplacer(new CEntryPointLiteralObjectReplacer(bb.getUniverse()));
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        CompilationAccessImpl config = (CompilationAccessImpl) a;

        metaAccess = config.getMetaAccess();
        bb = null;
    }
}
