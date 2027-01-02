/*
 * Copyright (c) 2020, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.substitute;

import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.infrastructure.GraphProvider;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.HostedProviders;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.invoke.MethodHandleUtils;
import com.oracle.svm.core.nodes.SubstrateIndirectCallTargetNode;
import com.oracle.svm.hosted.phases.HostedGraphKit;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.AnnotatedWrapper;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.CallTargetNode;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.InvokeWithExceptionNode;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.StateSplit;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.IntegerEqualsNode;
import jdk.graal.compiler.nodes.extended.BranchProbabilityNode;
import jdk.graal.compiler.nodes.java.NewArrayNode;
import jdk.vm.ci.meta.Constant;
import jdk.vm.ci.meta.ConstantPool;
import jdk.vm.ci.meta.ExceptionHandler;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.LineNumberTable;
import jdk.vm.ci.meta.LocalVariableTable;
import jdk.vm.ci.meta.ProfilingInfo;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.Signature;
import jdk.vm.ci.meta.SpeculationLog;
import jdk.vm.ci.meta.annotation.Annotated;
import jdk.vm.ci.meta.annotation.AnnotationsInfo;

/**
 * Creates a wrapper around a {@link java.lang.invoke.MethodHandle}.PolymorphicSignature method that
 * assembles the arguments into an array, performing necessary boxing operations. The wrapper then
 * transfers execution to the underlying varargs method.
 */
public class PolymorphicSignatureWrapperMethod implements ResolvedJavaMethod, GraphProvider, AnnotatedWrapper, OriginalMethodProvider {

    private final SubstitutionMethod substitutionBaseMethod;
    private final ResolvedJavaMethod originalMethod;
    private final ConstantPool constantPool;

    private StackTraceElement stackTraceElement;
    private static final LineNumberTable lineNumberTable = new LineNumberTable(new int[]{1}, new int[]{0});

    PolymorphicSignatureWrapperMethod(SubstitutionMethod substitutionBaseMethod, ResolvedJavaMethod originalMethod) {
        this.substitutionBaseMethod = substitutionBaseMethod;
        this.originalMethod = originalMethod;
        this.constantPool = substitutionBaseMethod.getDeclaringClass().getDeclaredConstructors(false)[0].getConstantPool();
    }

    @Override
    public ResolvedJavaMethod unwrapTowardsOriginalMethod() {
        return originalMethod;
    }

    @Override
    public StructuredGraph buildGraph(DebugContext debug, AnalysisMethod method, HostedProviders providers, Purpose purpose) {
        HostedGraphKit kit = new HostedGraphKit(debug, providers, method);

        List<ValueNode> args = new ArrayList<>(kit.getInitialArguments());
        ValueNode receiver = null;
        if (!substitutionBaseMethod.isStatic()) {
            receiver = args.removeFirst();
        }

        if (RuntimeClassLoading.isSupported()) {
            emitDirectCallFastPath(kit, method, receiver, args);
        }

        ValueNode parameterArray = kit.append(new NewArrayNode(kit.getMetaAccess().lookupJavaType(Object.class), kit.createInt(args.size()), true));

        for (int i = 0; i < args.size(); ++i) {
            ValueNode arg = args.get(i);
            if (arg.getStackKind().isPrimitive()) {
                arg = kit.createBoxing(arg, arg.getStackKind(), kit.getMetaAccess().lookupJavaType(arg.getStackKind().toBoxedJavaClass()));
            }
            StateSplit storeIndexedNode = (StateSplit) kit.createStoreIndexed(parameterArray, i, JavaKind.Object, arg);
            storeIndexedNode.setStateAfter(kit.getFrameState().create(kit.bci(), storeIndexedNode));
        }

        AnalysisMethod invokeTarget = kit.getMetaAccess().getUniverse().lookup(substitutionBaseMethod.getOriginal());
        InvokeWithExceptionNode invoke;
        if (substitutionBaseMethod.isStatic()) {
            invoke = kit.createInvokeWithExceptionAndUnwind(invokeTarget, CallTargetNode.InvokeKind.Static, kit.getFrameState(), kit.bci(), parameterArray);
        } else {
            invoke = kit.createInvokeWithExceptionAndUnwind(invokeTarget, CallTargetNode.InvokeKind.Virtual, kit.getFrameState(), kit.bci(), receiver, parameterArray);
        }

        JavaKind returnKind = getSignature().getReturnKind();
        ValueNode retVal = invoke;
        if (returnKind.isPrimitive() && returnKind != JavaKind.Void) {
            switch (returnKind) {
                /*
                 * It is possible to have a discrepancy between the return type of an invoked method
                 * handle and the bytecode type of the invocation itself (for compatible primitive
                 * types only). For example, int value = mh.invokeBasic(...) where
                 * mh.type().returnType() == short.class.
                 *
                 * This doesn't cause trouble in HotSpot since these values can be silently cast to
                 * the expected type. However, since Native Image handles the return value as a
                 * boxed object, it needs to explicitly cast it to the required type to avoid tricky
                 * bugs to occur.
                 *
                 * In the example case above, we have a Short value being interpreted as an Integer.
                 * This happens to almost work because they have similar layouts, but the high 16
                 * bits of the Integer are not guaranteed to be zero.
                 *
                 * The only return types worth considering are Short, Int and Long. A Long return
                 * type will always be wide enough to accomodate the full original value. In the
                 * case of a Byte return type, there is no need to worry about this since the result
                 * can only be truncated. In the Char case, the method handle invocation will return
                 * a WrongMethodTypeException when trying to call a method handle with a boolean or
                 * byte return type, so there's no need for special handling here.
                 */
                case Short:
                case Int:
                case Long:
                    ValueNode methodHandleOrMemberName;
                    AnalysisMethod unboxMethod;
                    switch (substitutionBaseMethod.getName()) {
                        case "invokeBasic":
                        case "invokeExact":
                        case "invoke":
                            /*
                             * Crema returns a type based on the form's vmentry. See
                             * CremaSupportImpl.invokeBasic*
                             */
                            boolean crema = RuntimeClassLoading.isSupported();
                            methodHandleOrMemberName = receiver;
                            unboxMethod = lookupUnboxMethod(method, returnKind + (crema ? "UnboxCrema" : "Unbox"), GuestAccess.get().lookupType(MethodHandle.class));
                            break;
                        case "linkToVirtual":
                        case "linkToStatic":
                        case "linkToInterface":
                        case "linkToSpecial":
                            if (RuntimeClassLoading.isSupported()) {
                                /*
                                 * Crema already applies the conversion. See
                                 * CremaSupportImpl.linkTo*
                                 */
                                unboxMethod = null;
                                methodHandleOrMemberName = null;
                            } else {
                                methodHandleOrMemberName = args.getLast();
                                // The compiled builder has already substituted a MemberName class literal.
                                // Resolve the original parameter from the guest bytecode instead.
                                var memberName = GuestAccess.get().lookupType("com.oracle.svm.core.invoke.Target_java_lang_invoke_MemberName");
                                unboxMethod = lookupUnboxMethod(method, returnKind + "Unbox", memberName);
                            }
                            break;
                        case "linkToNative": {
                            methodHandleOrMemberName = args.getLast();
                            unboxMethod = lookupUnboxMethod(method, returnKind + "UnboxForeign", GuestAccess.get().elements.java_lang_Object);
                            break;
                        }
                        default:
                            throw shouldNotReachHereUnexpectedInput(substitutionBaseMethod.getName()); // ExcludeFromJacocoGeneratedReport
                    }
                    if (unboxMethod != null) {
                        assert methodHandleOrMemberName != null;
                        retVal = kit.createInvokeWithExceptionAndUnwind(unboxMethod, CallTargetNode.InvokeKind.Static, kit.getFrameState(), kit.bci(), retVal, methodHandleOrMemberName);
                    } else {
                        retVal = kit.createUnboxing(invoke, returnKind);
                    }
                    break;
                default:
                    retVal = kit.createUnboxing(invoke, returnKind);
            }
        }
        kit.createReturn(retVal, returnKind);

        return kit.finalizeGraph();
    }

    private static AnalysisMethod lookupUnboxMethod(AnalysisMethod caller, String name, ResolvedJavaType parameterType) {
        GuestAccess guest = GuestAccess.get();
        return caller.getUniverse().lookup(JVMCIReflectionUtil.getUniqueDeclaredMethod(guest.lookupType(MethodHandleUtils.class), name, guest.elements.java_lang_Object, parameterType));
    }

    /**
     * With runtime class loading, {@code invokeBasic} and the {@code linkTo*} intrinsics (except
     * {@code linkToNative}) go to {@code CremaSupport}, which boxes the arguments, resolves the
     * target from the member name (and the receiver, for {@code linkToVirtual} and
     * {@code linkToInterface}) and dispatches through the interpreter, even when the target has
     * compiled code. When the target has a direct call entry (see {@code MethodHandleLinkage}), call
     * it with the arguments instead (elide-dev/graal#112): the callee ignores the trailing member
     * name of a {@code linkTo*} call, and the arguments have the basic types of the target's
     * lambda form, as the caller of these intrinsics guarantees. The boxing path follows.
     */
    private void emitDirectCallFastPath(HostedGraphKit kit, AnalysisMethod method, ValueNode receiver, List<ValueNode> args) {
        Method reader = ImageSingletons.lookup(CremaSupport.class).getDirectCallEntryReader(substitutionBaseMethod.getName());
        if (reader == null || (receiver == null && args.isEmpty())) {
            return;
        }
        ValueNode[] readerArgs = switch (substitutionBaseMethod.getName()) {
            case "linkToStatic" -> new ValueNode[]{args.getLast()};
            case "linkToSpecial", "linkToVirtual", "linkToInterface" -> new ValueNode[]{args.getFirst(), args.getLast()};
            default -> new ValueNode[]{receiver};
        };
        InvokeWithExceptionNode entry = kit.createInvokeWithExceptionAndUnwind(kit.getMetaAccess().lookupJavaMethod(reader), CallTargetNode.InvokeKind.Static, kit.getFrameState(), kit.bci(),
                        readerArgs);

        kit.startIf(IntegerEqualsNode.create(entry, ConstantNode.forIntegerKind(kit.getWordTypes().getWordKind(), 0, kit.getGraph()), NodeView.DEFAULT), BranchProbabilityNode.SLOW_PATH_PROFILE);
        kit.elsePart();
        List<ValueNode> callArgs = new ArrayList<>();
        if (receiver != null) {
            callArgs.add(receiver);
        }
        callArgs.addAll(args);
        Signature signature = method.getSignature();
        JavaType[] parameterTypes = signature.toParameterTypes(receiver != null ? method.getDeclaringClass() : null);
        StampPair returnStamp = StampFactory.forDeclaredType(kit.getAssumptions(), signature.getReturnType(null), false);
        CallTargetNode callTarget = new SubstrateIndirectCallTargetNode(entry, callArgs.toArray(ValueNode.EMPTY_ARRAY), returnStamp, parameterTypes, null,
                        SubstrateCallingConventionKind.Java.toType(true), CallTargetNode.InvokeKind.Static);
        InvokeWithExceptionNode invoke = kit.startInvokeWithException(callTarget, kit.getFrameState(), kit.bci());
        kit.exceptionPart();
        kit.append(new UnwindNode(kit.exceptionObject()));
        kit.endInvokeWithException();
        JavaKind returnKind = signature.getReturnKind();
        kit.createReturn(returnKind == JavaKind.Void ? null : invoke, returnKind);
        kit.endIf();
    }

    @Override
    public String getName() {
        return substitutionBaseMethod.getName();
    }

    @Override
    public ResolvedJavaType getDeclaringClass() {
        return substitutionBaseMethod.getDeclaringClass();
    }

    @Override
    public Signature getSignature() {
        return originalMethod.getSignature();
    }

    @Override
    public boolean allowRuntimeCompilation() {
        return false;
    }

    @Override
    public byte[] getCode() {
        return null;
    }

    @Override
    public int getCodeSize() {
        return 0;
    }

    @Override
    public int getMaxLocals() {
        return 2 * getSignature().getParameterCount(true);
    }

    @Override
    public int getMaxStackSize() {
        return 2;
    }

    @Override
    public boolean isSynthetic() {
        return true;
    }

    @Override
    public boolean isVarArgs() {
        return false;
    }

    @Override
    public boolean isBridge() {
        return false;
    }

    @Override
    public boolean isDefault() {
        return false;
    }

    @Override
    public boolean isDeclared() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public boolean isClassInitializer() {
        return false;
    }

    @Override
    public boolean isConstructor() {
        return false;
    }

    @Override
    public boolean canBeStaticallyBound() {
        return true;
    }

    @Override
    public ExceptionHandler[] getExceptionHandlers() {
        return new ExceptionHandler[0];
    }

    @Override
    public StackTraceElement asStackTraceElement(int bci) {
        if (stackTraceElement == null) {
            stackTraceElement = new StackTraceElement(getDeclaringClass().toJavaName(true), getName(), "generated", 0);
        }
        return stackTraceElement;
    }

    @Override
    public ProfilingInfo getProfilingInfo(boolean includeNormal, boolean includeOSR) {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public void reprofile() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public ConstantPool getConstantPool() {
        return constantPool;
    }

    @Override
    public Type[] getGenericParameterTypes() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public boolean canBeInlined() {
        return true;
    }

    @Override
    public boolean hasNeverInlineDirective() {
        return false;
    }

    @Override
    public boolean shouldBeInlined() {
        return true;
    }

    @Override
    public LineNumberTable getLineNumberTable() {
        return lineNumberTable;
    }

    @Override
    public LocalVariableTable getLocalVariableTable() {
        return null;
    }

    @Override
    public Constant getEncoding() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public boolean isInVirtualMethodTable(ResolvedJavaType resolved) {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public SpeculationLog getSpeculationLog() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public Annotated getWrappedAnnotated() {
        return substitutionBaseMethod;
    }

    @Override
    public int getModifiers() {
        return substitutionBaseMethod.getModifiers();
    }

    @Override
    public AnnotationsInfo getParameterAnnotationInfo() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }

    @Override
    public AnnotationsInfo getAnnotationDefaultInfo() {
        throw VMError.intentionallyUnimplemented(); // ExcludeFromJacocoGeneratedReport
    }
}
