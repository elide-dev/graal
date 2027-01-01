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
package com.oracle.svm.graal.hosted.runtimecompilation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import org.graalvm.word.LocationIdentity;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.c.struct.CInterfaceLocationIdentity;
import com.oracle.svm.core.graal.meta.SubstrateReplacements;
import com.oracle.svm.core.graal.stackvalue.StackValueNode.StackSlotIdentity;
import com.oracle.svm.core.meta.CompressedNullConstant;
import com.oracle.svm.core.meta.SubstrateObjectConstant;
import com.oracle.svm.core.threadlocal.VMThreadLocalInfo;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.SubstrateGraalUtils;
import com.oracle.svm.graal.meta.GuestRuntimeGraphs;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.hosted.image.UnbackedObjectConstants;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.truffle.nodes.ObjectLocationIdentity;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.SpeculationLog;

/**
 * Transfer the indexed data of encoded graphs. A graph can reference the same value through
 * multiple tables. Keep identity across those references and reject any unknown builder object.
 */
final class GuestGraphObjects {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType factory = guest.lookupType(GuestRuntimeGraphs.class);
    private final Map<Object, JavaConstant> objects = new IdentityHashMap<>();
    private final GuestCompilerMetadata metadata;
    private final GuestCompilerForeignCalls calls;
    private final GuestCompilerValues values;

    GuestGraphObjects(GuestCompilerMetadata metadata, GuestCompilerForeignCalls calls) {
        this.metadata = metadata;
        this.calls = calls;
        values = new GuestCompilerValues(metadata);
    }

    void installSnippets(SubstrateReplacements source) {
        var methods = source.getSnippetMethods().toArray(ResolvedJavaMethod[]::new);
        int[] offsets = Arrays.stream(methods).mapToInt(source::getSnippetStartOffset).toArray();
        var targets = new ArrayList<JavaConstant>();
        var implementations = new ArrayList<JavaConstant>();
        for (ResolvedJavaMethod method : source.getDelayedInvocationPluginMethods()) {
            var plugin = source.getSnippetInvocationPlugins().lookupInvocation(method, HostedOptionValues.singleton().get());
            targets.add(metadata.method(method));
            implementations.add(guestClass(plugin.getClass()));
        }

        var install = guest.lookupMethod(factory, "installSnippets", byte[].class, Object[].class, NodeClassMap.class, ResolvedJavaMethod[].class, int[].class, ResolvedJavaMethod[].class, Class[].class);
        guest.invokeStatic(install, primitiveArray(source.getSnippetEncoding()), array(source.getSnippetObjects()), nodeClasses(source.getSnippetNodeClasses()),
                        array(methods), primitiveArray(offsets), guest.asArrayConstant(guest.lookupType(ResolvedJavaMethod.class), targets.toArray(JavaConstant[]::new)),
                        guest.asArrayConstant(guest.elements.java_lang_Class, implementations.toArray(JavaConstant[]::new)));
    }

    void installMethods(Set<AnalysisMethod> methods) {
        var data = guest.asArrayConstant(guest.lookupType(SubstrateMethod.class), methods.stream().map(metadata::method).toArray(JavaConstant[]::new));
        guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeCompilationSupport.class), "installGuestMethods", SubstrateMethod[].class), data);
        metadata.universe().getHeapScanner().rescanConstant(data, new OtherReason("runtime compiled methods"));
    }

    void setStartOffset(ResolvedJavaMethod method, long offset) {
        var update = guest.lookupMethod(guest.lookupType(SubstrateMethod.class), "setEncodedGraphStartOffset", long.class);
        guest.invoke(update, metadata.method(method), JavaConstant.forLong(offset));
    }

    void installEncoding(GraphEncoder encoder, boolean duringAnalysis) {
        var data = array(encoder.getObjects());
        var classes = nodeClasses(encoder.getNodeClasses());
        var install = guest.lookupMethod(guest.lookupType(RuntimeCompilationSupport.class), "installGuestEncoding", byte[].class, Object[].class, NodeClassMap.class);
        guest.invokeStatic(install, primitiveArray(encoder.getEncoding()), data, classes);
        if (duringAnalysis) {
            var scanner = metadata.universe().getHeapScanner();
            scanner.rescanConstant(data, new OtherReason("runtime graph objects"));
            scanner.rescanConstant(classes, new OtherReason("runtime graph node classes"));
        }
    }

    private JavaConstant nodeClasses(NodeClassMap classes) {
        JavaConstant[] types = new JavaConstant[classes.size()];
        for (int i = 0; i < types.length; i++) {
            types[i] = guestClass(classes.get(i).getClazz());
        }
        return guest.invokeStatic(guest.lookupMethod(factory, "nodeClasses", Class[].class), guest.asArrayConstant(guest.elements.java_lang_Class, types));
    }

    JavaConstant array(Object[] data) {
        return guest.asArrayConstant(guest.lookupType(data.getClass().getComponentType()), Arrays.stream(data).map(this::value).toArray(JavaConstant[]::new));
    }

    private JavaConstant primitiveArray(Object data) {
        return guest.getSnippetReflection().forObject(data);
    }

    private JavaConstant guestClass(Class<?> type) {
        return guest.getProviders().getConstantReflection().asJavaClass(guest.lookupType(type));
    }

    private JavaConstant staticField(Class<?> holder, String field) {
        var type = guest.lookupType(holder);
        type.initialize();
        return JVMCIReflectionUtil.readStaticField(type, field);
    }

    private JavaConstant value(Object original) {
        if (original == null) {
            return JavaConstant.NULL_POINTER;
        }
        JavaConstant existing = objects.get(original);
        if (existing != null) {
            return existing;
        }
        JavaConstant result = convert(original);
        VMError.guarantee(result != null, "Unsupported runtime compiler graph value %s (%s)", original, original.getClass().getName());
        objects.put(original, result);
        return result;
    }

    private JavaConstant convert(Object original) {
        return switch (original) {
            case ResolvedJavaType type -> metadata.type(type);
            case ResolvedJavaMethod method -> metadata.method(method);
            case ResolvedJavaField field -> metadata.field(field);
            case JavaConstant constant -> constant(constant);
            // Guard positions may survive as node data in preliminary graphs. The final encoder
            // removes them when runtime source tracking is disabled.
            case NodeSourcePosition _ when !SubstrateOptions.IncludeNodeSourcePositions.getValue() -> JavaConstant.NULL_POINTER;
            case String text -> guest.asGuestString(text);
            case Class<?> type -> guestClass(type);
            case Enum<?> entry -> staticField(entry.getDeclaringClass(), entry.name());
            case EnumSet<?> entries -> {
                var source = entries.isEmpty() ? EnumSet.complementOf(entries) : entries;
                Class<?> type = source.iterator().next().getDeclaringClass();
                yield guest.invokeStatic(guest.lookupMethod(factory, "enumSet", Class.class, Enum[].class), guestClass(type), array(entries.toArray(Enum<?>[]::new)));
            }
            case Object[] elements -> array(elements);
            case int[] data -> primitiveArray(data);
            case Register register -> guest.invokeStatic(guest.lookupMethod(factory, "register", int.class), JavaConstant.forInt(register.number));
            case ForeignCallDescriptor descriptor -> calls.descriptor(descriptor);
            case CInterfaceLocationIdentity id when id == CInterfaceLocationIdentity.DEFAULT_LOCATION_IDENTITY -> staticField(CInterfaceLocationIdentity.class, "DEFAULT_LOCATION_IDENTITY");
            case ObjectLocationIdentity id -> guest.invokeStatic(guest.lookupMethod(guest.lookupType(ObjectLocationIdentity.class), "create", JavaConstant.class), value(id.getObject()));
            case LocationIdentity id -> calls.location(id);
            case VMThreadLocalInfo info -> calls.threadLocalInfo(info);
            case StackSlotIdentity slot -> {
                var ctor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), StackSlotIdentity.class, String.class, boolean.class);
                yield guest.invoke(ctor, null, guest.asGuestString(slot.toString()), JavaConstant.forBoolean(slot.isShared()));
            }
            case SpeculationLog.Speculation speculation when speculation == SpeculationLog.NO_SPECULATION -> staticField(SpeculationLog.class, "NO_SPECULATION");
            default -> values.value(original);
        };
    }

    JavaConstant constant(JavaConstant constant) {
        if (constant.isNull()) {
            return SubstrateObjectConstant.isCompressed(constant) ? staticField(CompressedNullConstant.class, "COMPRESSED_NULL") : staticField(JavaConstant.class, "NULL_POINTER");
        }
        if (constant.getJavaKind().isPrimitive()) {
            var create = guest.lookupMethod(guest.lookupType(JavaConstant.class), "forBoxedPrimitive", Object.class);
            return guest.invokeStatic(create, guest.boxPrimitive(constant));
        }
        // Graph encoding uses a placeholder for guest heap constants. Recover the original
        // guest reference before wrapping it in a constant for use by the application compiler.
        var scanner = metadata.universe().getHeapScanner();
        var heap = (ImageHeapConstant) SubstrateGraalUtils.runtimeToHosted(constant, scanner);
        // Simulated initialization can produce an image object with no backing Java object.
        // Its temporary guest token is replaced by the heap scanner. Hash the original object.
        var object = heap.isBackedByHostedObject() ? heap.getHostedObject() : UnbackedObjectConstants.guestPlaceholderFor(heap);
        var wrap = guest.lookupMethod(guest.lookupType(SubstrateObjectConstant.class), "forObject", Object.class, boolean.class, int.class);
        return guest.invokeStatic(wrap, object, JavaConstant.forBoolean(SubstrateObjectConstant.isCompressed(constant)), JavaConstant.forInt(scanner.getConstantReflection().identityHashCode(heap)));
    }
}
